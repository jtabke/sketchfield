package org.sketchfield.prototype.editor

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent.TOOL_TYPE_ERASER as ERASER
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.view.ViewTreeObserver
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK
import android.widget.TextView
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.checkpoint.EditorSession.Status
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Test APK only. Run the real session, worker and file code without touching the manual sketch. */
class UiCheckApplication : EditorApplication() {
    override var editDispatchTrial: EditorSession? = null

    // Selected once before starting the Activity. Cost runs cannot replace the small UI-check sheet.
    internal var workloadSize: Int? = null
    internal var backupTrial = false
    internal var zoomTrial = false
    internal var overviewTrial = false
    internal var sqliteBackupRoot: File? = null
    // Hold the worker before its first read, only while capturing the Opening frame.
    @Volatile
    internal var openingGate: CountDownLatch? = null
    override fun getNoBackupFilesDir(): File {
        check(openingGate?.await(10, TimeUnit.SECONDS) != false) { "Timed out gating the initial read" }
        sqliteBackupRoot?.let { return it } // A fresh root also isolates the real recovered Activity.
        return File(super.getNoBackupFilesDir(), when {
            backupTrial -> "instrumentation-backup"
            zoomTrial -> "instrumentation-zoom"
            overviewTrial -> "instrumentation-overview"
            else -> workloadSize?.let { "instrumentation-cost-$it" } ?: "instrumentation"
        })
    }
}

/** Record every status label, including a transient false acknowledgement. Wait off the UI thread. */
internal class StatusChanges(private val runner: Instrumentation, activity: Activity) : TextWatcher, AutoCloseable {
    private lateinit var view: TextView
    private val changes = LinkedBlockingQueue<String>()

    init {
        runner.runOnMainSync {
            view = activity.findViewById(R.id.status)
            view.addTextChangedListener(this)
            changes.add(view.text.toString())
        }
    }

    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
    override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) { changes.add(s.toString()) }
    override fun afterTextChanged(s: Editable?) {}
    override fun close() = runner.runOnMainSync { view.removeTextChangedListener(this) }

    fun await(label: Int): List<String> {
        val expected = runner.targetContext.getString(label)
        val seen = ArrayList<String>()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            val next = changes.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                ?: error("Expected '$expected'; saw $seen")
            seen.add(next)
        } while (next != expected)
        return seen
    }

    fun expectQuiet() = check(changes.isEmpty()) { "Unexpected status changes: $changes" }
}

internal fun RedrawCheck.editAndSave(activity: Activity, change: () -> Unit) = StatusChanges(this, activity).use {
    change(); it.await(R.string.unsaved); it.await(R.string.saved)
}

private data class ChromeItem(
    val box: Rect, val name: String?, val clipped: Boolean, val role: String,
    val enabled: Boolean, val visibleToUser: Boolean, val click: Boolean, val focusable: Boolean,
)

private fun RedrawCheck.chrome(activity: Activity, state: Int, baseline: Map<Int, ChromeItem>? = null): Map<Int, ChromeItem> {
    // A status notification alone does not guarantee its layout has reached a frame.
    val frame = CountDownLatch(1)
    runOnMainSync {
        val toolbar = activity.findViewById<View>(R.id.toolbar)
        toolbar.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                toolbar.viewTreeObserver.removeOnPreDrawListener(this)
                frame.countDown()
                return true
            }
        })
        toolbar.postInvalidateOnAnimation()
    }
    check(frame.await(5, TimeUnit.SECONDS)) { "No toolbar frame" }
    val strokeLimit = state == R.string.stroke_limit
    val (label, items) = FutureTask {
        val status = activity.findViewById<TextView>(R.id.status)
        val label = status.text.toString()
        check((label == activity.getString(state) ||
            (strokeLimit && label == activity.getString(R.string.stroke_limit_compact))) &&
            status.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE) {
            "Expected polite ${activity.getText(state)}; found $label"
        }
        check(activity.findViewById<View>(R.id.overview).tooltipText == activity.getText(R.string.overview))
        label to listOf(R.id.toolbar, R.id.sheet, R.id.sheet_title, R.id.undo, R.id.overview, R.id.more, R.id.status).associateWith { id ->
            val view = activity.findViewById<View>(id)
            val (x, y) = IntArray(2).also(view::getLocationOnScreen)
            val box = Rect(x, y, x + view.width, y + view.height).apply {
                if (id == R.id.sheet) set(left + view.paddingLeft, top + view.paddingTop,
                    right - view.paddingRight, bottom - view.paddingBottom)
            }
            val visible = Rect()
            val cutOff = !view.getGlobalVisibleRect(visible) || visible.width() != view.width || visible.height() != view.height
            val label = view as? TextView
            val layout = label?.layout
            val textClipped = label != null && (layout == null || layout.lineCount == 0 ||
                layout.height + label.compoundPaddingTop + label.compoundPaddingBottom > label.height ||
                layout.getLineEnd(layout.lineCount - 1) != layout.text.length ||
                (0 until layout.lineCount).any { layout.getEllipsisCount(it) != 0 || layout.getLineMax(it) > layout.width + 1 })
            val node = view.createAccessibilityNodeInfo()
            ChromeItem(box, (node.contentDescription ?: node.text)?.toString(), cutOff || textClipped,
                node.className.toString(), node.isEnabled, node.isVisibleToUser, ACTION_CLICK in node.actionList, node.isFocusable)
        }
    }.also(::runOnMainSync).get()
    sendStatus(0, Bundle().apply {
        putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n${label.replace('\n', '/')} " +
            "(font=${activity.resources.configuration.fontScale}, density=${activity.resources.displayMetrics.density}): " +
            items.entries.joinToString { (id, item) ->
                "${activity.resources.getResourceEntryName(id)}=${item.box.flattenToString()}" +
                    (item.name?.let { " '${it.replace('\n', '/')}'" } ?: "") + (if (item.clipped) " clipped" else "") +
                    (if (!item.enabled) " disabled" else "") + (if (item.click) " click" else "")
            } + "\n")
    })
    val failed = state == R.string.save_failed || state == R.string.open_failed || strokeLimit
    val blocked = state == R.string.open_failed || state == R.string.opening
    val status = items.getValue(R.id.status)
    val expectedName = activity.getString(if (strokeLimit) R.string.stroke_limit_accessibility else state)
    check(!status.clipped && status.visibleToUser && status.name == expectedName &&
        status.click == failed && status.focusable == failed &&
        status.role == (if (failed) "android.widget.Button" else "android.widget.TextView")) { "Invalid receipt: $status" }
    val icons = listOf(R.id.undo to R.string.undo, R.id.overview to R.string.overview, R.id.more to R.string.more_actions)
    for ((id, label) in icons) with(items.getValue(id)) {
        check(!clipped && visibleToUser && name == activity.getString(label) && role == "android.widget.ImageButton" && focusable)
        check(click == enabled && (id != R.id.overview || enabled == !blocked) && (id != R.id.more || enabled))
    }
    val bar = items.getValue(R.id.toolbar).box
    val title = items.getValue(R.id.sheet_title)
    check(bar.bottom == items.getValue(R.id.sheet).box.top && bar.contains(title.box) && !title.clipped && title.visibleToUser)
    val minimum = (activity.resources.displayMetrics.density * 48).roundToInt()
    val iconBoxes = icons.map { (id, _) -> items.getValue(id).box }
    val targets = iconBoxes + status.box
    check(targets.all { bar.contains(it) && it.width() >= minimum && it.height() >= minimum } &&
        targets.sortedBy { it.left }.zipWithNext().all { (a, b) -> a.right <= b.left } &&
        iconBoxes.all { it.top == iconBoxes.first().top && it.bottom == iconBoxes.first().bottom } &&
        targets.none { Rect.intersects(it, title.box) }) { "Unusable row: $targets in $bar" }
    if (baseline != null) check(items.mapValues { it.value.box } == baseline.mapValues { it.value.box }) {
        "Chrome or writable sheet moved in ${activity.getText(state)}"
    }
    return items
}

private fun ChromeItem.checkTitle(activity: Activity, title: Int) {
    val base = activity.getString(title)
    val labels = activity.resources.getTextArray(R.array.editor_pen_labels).map {
        activity.getString(R.string.editor_pen_title, base, it)
    }
    check(!clipped && (name == base || name in labels)) { "Invalid sheet identity: $this" }
}

private fun RedrawCheck.startOpeningSheet(recovered: Boolean = false): Pair<Activity, Map<Int, ChromeItem>> {
    val app = targetContext.applicationContext as UiCheckApplication
    val gate = CountDownLatch(1)
    app.openingGate = gate
    try {
        val activity = freshSheet(if (recovered) RecoveredActivity::class.java else EditorActivity::class.java)
        return activity to chrome(activity, R.string.opening)
    } finally {
        gate.countDown()
        app.openingGate = null
    }
}

private fun RedrawCheck.checkMoreDismissal(
    activity: Activity, ui: EditorUi, status: StatusChanges, file: Path, baseline: Map<Int, ChromeItem>, marks: List<Point>,
) {
    uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
        flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
    }
    val restore = activity.getString(R.string.restore_copy)
    val more = activity.getString(R.string.more_actions)
    fun popup() = Rect().also { box ->
        val item = ui.await("focused More popup") {
            it.text?.toString() == restore && it.isVisibleToUser && it.window?.isFocused == true
        }
        checkNotNull(item.window).getBoundsInScreen(box)
    }
    fun focus() = FutureTask { activity.currentFocus?.id }.also(::runOnMainSync).get()
    val saved = Files.readAllBytes(file)
    repeat(5) { if (focus() != R.id.more) sendKeyDownUpSync(KeyEvent.KEYCODE_TAB) }
    check(focus() == R.id.more) { "Keyboard cannot reach More" }
    sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
    popup()
    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    ui.awaitEditor(activity, R.id.more)
    ui.await("keyboard focus returned to More") { it.contentDescription?.toString() == more && it.isVisibleToUser && it.isFocused }

    ui.more(activity)
    val menu = popup()
    val sheet = bounds(activity, R.id.sheet)
    val outside = Point(sheet.centerX(), (maxOf(sheet.top, menu.bottom) + sheet.bottom) / 2)
    check(sheet.contains(outside.x, outside.y) && !menu.contains(outside.x, outside.y)) {
        "Not an outside contact: $outside, sheet=$sheet, More=$menu"
    }
    contact(NIB, outside) // Dismiss the actual popup, not a menu item or an app-level callback.
    ui.await("editor after stylus dismissal") { it.contentDescription?.toString() == more && it.isVisibleToUser }
    ui.awaitEditor(activity)
    expect("Back and outside nib dismiss More without ink", marks, listOf(outside))
    status.expectQuiet()
    check(saved.contentEquals(Files.readAllBytes(file))) { "More dismissal changed the checkpoint" }
    chrome(activity, R.string.saved, baseline)
}

/** Show a synthetic limit receipt in the real toolbar. The host test covers the real writer. */
private fun RedrawCheck.checkStrokeLimitReceipt(activity: Activity, baseline: Map<Int, ChromeItem>) {
    val toolbar = activity.findViewById<EditorToolbar>(R.id.toolbar)
    var retries = 0
    val retry = FutureTask {
        toolbar.onRetry.also {
            toolbar.onRetry = { retries++; toolbar.display(Status.UNSAVED) }
            toolbar.display(Status.STROKE_LIMIT)
        }
    }.also(::runOnMainSync).get()
    try {
        val limited = chrome(activity, R.string.stroke_limit, baseline)
        check(limited.getValue(R.id.undo).enabled) { "The limit receipt must leave Undo available" }
        tap(limited.getValue(R.id.status).box)
        chrome(activity, R.string.unsaved, baseline)
        check(FutureTask { retries }.also(::runOnMainSync).get() == 1) { "Expected one direct Retry" }
    } finally {
        runOnMainSync {
            toolbar.onRetry = retry
            toolbar.display(Status.SAVED)
        }
    }
}

/** Each phase runs in a new target process. Check the toolbar and composed pixels, not a cache. */
internal fun RedrawCheck.checkCheckpoint(phase: String, directory: Path): String {
    val file = directory.resolve(PrototypeCheckpoint.NAME)
    val (activity, opening) = if (phase == "checkpoint-draw") {
        Files.deleteIfExists(file) // Only the test application's private sheet.
        startOpeningSheet()
    } else freshSheet() to null
    StatusChanges(this, activity).use { status ->
        status.await(if (phase == "checkpoint-draw") R.string.new_sheet else R.string.saved)
        runOnMainSync {
            check(!activity.findViewById<View>(R.id.undo).isEnabled) { "A cold open must not reuse the prior edit session" }
        }
        val ui = EditorUi(this)
        ui.checkRedo(activity, enabled = false)
        val at = grid(activity)
        val line = at(3, 4)
        val dot = at(7, 7)
        val latest = at(5, 8)
        when (phase) {
            "checkpoint-draw" -> {
                val ready = chrome(activity, R.string.new_sheet, checkNotNull(opening))
                ready.getValue(R.id.sheet_title).checkTitle(activity, R.string.temporary_sketch)
                expect("new sheet", emptyList(), listOf(line, dot))
                contact(NIB, at(2, 4), at(4, 4), via = line, beforeLift = status::expectQuiet)
                status.await(R.string.saved)
                contact(NIB, dot)
                status.await(R.string.saved)
                chrome(activity, R.string.saved, ready)
                expect("acknowledged line and dot", listOf(line, dot), emptyList())
                checkMoreDismissal(activity, ui, status, file, ready, listOf(line, dot))
                checkStrokeLimitReceipt(activity, ready)
            }
            "checkpoint-edit" -> {
                expect("cold restored both marks", listOf(line, dot), emptyList())
                val prior = Files.readAllBytes(file)
                val priorRevision = checkNotNull(PrototypeCheckpoint.recover(directory)).revision
                val saved = chrome(activity, R.string.saved)
                val failed = FileChannel.open(directory.resolve(PrototypeCheckpoint.LOCK_NAME), WRITE).use { channel ->
                    channel.lock().use {
                        val pending = synchronized(PrototypeCheckpoint) {
                            // Hold entry to the real writer until the pending UI reaches a frame.
                            contact(ERASER, line)
                            status.await(R.string.unsaved).also { chrome(activity, R.string.unsaved, saved) }
                        }
                        val labels = pending + status.await(R.string.save_failed)
                        check(targetContext.getString(R.string.unsaved) in labels && targetContext.getString(R.string.saved) !in labels)
                        expect("failed save keeps the live erasure", listOf(dot), listOf(line))
                        contact(NIB, latest)
                        expect("failed save still accepts ink", listOf(dot, latest), listOf(line))
                        status.expectQuiet()
                        check(prior.contentEquals(Files.readAllBytes(file))) { "Failed save replaced the prior file" }
                        chrome(activity, R.string.save_failed, saved)
                    }
                }
                synchronized(PrototypeCheckpoint) {
                    tap(failed.getValue(R.id.status).box) // Message and Retry share the direct target.
                    check(activity.getString(R.string.saved) !in status.await(R.string.unsaved))
                    chrome(activity, R.string.unsaved, saved)
                    check(prior.contentEquals(Files.readAllBytes(file)))
                }
                status.await(R.string.saved)
                chrome(activity, R.string.saved, saved)
                val retried = checkNotNull(PrototypeCheckpoint.recover(directory)).snapshot()
                check(retried.revision == priorRevision + 2 && retried.strokes.map { it.id } == listOf(2L, 3L)) {
                    "Retry did not publish both edits over the prior acknowledgement"
                }
                expect("Retry acknowledges the latest edits", listOf(dot, latest), listOf(line))
                contact(ERASER, dot)
                status.await(R.string.saved)
                expect("erased both original marks", listOf(latest), listOf(line, dot))
                ui.undo(activity)
                status.await(R.string.saved)
                expect("saved undo of second erasure", listOf(dot, latest), listOf(line))
            }
            "checkpoint-reopen" -> expect("cold restored Retry and Undo", listOf(dot, latest), listOf(line))
            else -> error("Unknown checkpoint phase")
        }
    }
    runOnMainSync { activity.finish() }
    waitForIdleSync()
    return phase
}

internal fun RedrawCheck.checkOpenFailure(original: Path): String {
    val app = targetContext.applicationContext as UiCheckApplication
    val copyFile = Files.createDirectories(app.sketchDirectory(Sheet.RECOVERED)).resolve(PrototypeCheckpoint.NAME)
    val broken = byteArrayOf(0)
    Files.write(copyFile, broken)
    val savedOriginal = freshSheet().let { activity ->
        StatusChanges(this, activity).use { it.await(R.string.saved) }
        chrome(activity, R.string.saved).also { it.getValue(R.id.sheet_title).checkTitle(activity, R.string.temporary_sketch) }
    }
    val (copy, opening) = startOpeningSheet(recovered = true)
    StatusChanges(this, copy).use { status ->
        status.await(R.string.open_failed)
        val failed = chrome(copy, R.string.open_failed, opening)
        check(failed.mapValues { it.value.box } == savedOriginal.mapValues { it.value.box }) { "Recovered sheet moved the chrome" }
        failed.getValue(R.id.sheet_title).checkTitle(copy, R.string.recovered_title)
        val at = grid(copy)
        val attempted = at(3, 4)
        contact(NIB, attempted)
        expect("failed open blocks nib edits", emptyList(), listOf(attempted))
        status.expectQuiet()
        tap(failed.getValue(R.id.status).box)
        status.await(R.string.opening)
        status.await(R.string.open_failed)
        chrome(copy, R.string.open_failed, opening)
        check(Files.readAllBytes(copyFile).contentEquals(broken)) { "Retry wrote over an unreadable copy" }

        val saved = Files.readAllBytes(original.resolve(PrototypeCheckpoint.NAME))
        Files.write(copyFile, saved)
        fun focus() = FutureTask { copy.currentFocus?.id }.also(::runOnMainSync).get()
        repeat(5) { if (focus() != R.id.status) sendKeyDownUpSync(KeyEvent.KEYCODE_TAB) }
        check(focus() == R.id.status) { "Keyboard cannot reach Retry" }
        sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        status.await(R.string.opening)
        status.await(R.string.saved)
        check(focus() == R.id.more) { "Keyboard focus did not return to More after Open Retry" }
        chrome(copy, R.string.saved, opening)
        expect("Retry reread existing copy without making the blocked edit", listOf(at(7, 7), at(5, 8)), listOf(attempted))
        check(Files.readAllBytes(copyFile).contentEquals(saved)) { "Open Retry changed the copy" }
    }
    return "failed open blocks edits, and direct Retry rereads the copy"
}
