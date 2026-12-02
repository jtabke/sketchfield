package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.Instrumentation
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
    // Selected once before starting the Activity. Cost runs cannot replace the small UI-check sheet.
    internal var workloadSize: Int? = null
    internal var backupTrial = false
    internal var zoomTrial = false
    internal var overviewTrial = false
    // Hold the worker before its first read, only while capturing the Opening frame.
    @Volatile
    internal var openingGate: CountDownLatch? = null
    override fun getNoBackupFilesDir(): File {
        check(openingGate?.await(10, TimeUnit.SECONDS) != false) { "Timed out gating the initial read" }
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
    val box: Rect?, val visibility: Int, val text: String?, val description: String?, val clipped: Boolean,
    val enabled: Boolean, val visibleToUser: Boolean, val click: Boolean,
) {
    val name get() = description ?: text
}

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
    val items = FutureTask {
        val status = activity.findViewById<TextView>(R.id.status)
        check(status.text.toString() == activity.getString(state) &&
            status.accessibilityLiveRegion == View.ACCESSIBILITY_LIVE_REGION_POLITE) {
            "Expected polite ${activity.getText(state)}; found ${status.text}"
        }
        listOf(R.id.toolbar, R.id.sheet, R.id.sheet_title, R.id.status, R.id.retry, R.id.undo,
            R.id.redo, R.id.overview, R.id.more).associateWith { id ->
            val view = activity.findViewById<View>(id)
            val box = if (view.visibility == View.GONE) null else {
                val (x, y) = IntArray(2).also(view::getLocationOnScreen)
                Rect(x, y, x + view.width, y + view.height).apply {
                    if (id == R.id.sheet) set(left + view.paddingLeft, top + view.paddingTop,
                        right - view.paddingRight, bottom - view.paddingBottom)
                }
            }
            val label = view as? TextView
            val layout = label?.layout
            val clipped = view.visibility == View.VISIBLE && layout != null && (layout.lineCount == 0 ||
                layout.height + label.compoundPaddingTop + label.compoundPaddingBottom > label.height ||
                layout.getLineEnd(layout.lineCount - 1) != layout.text.length ||
                (0 until layout.lineCount).any { layout.getEllipsisCount(it) != 0 || layout.getLineMax(it) > layout.width + 1 })
            val node = view.createAccessibilityNodeInfo()
            ChromeItem(box, view.visibility, node.text?.toString(), node.contentDescription?.toString(), clipped,
                node.isEnabled, node.isVisibleToUser, ACTION_CLICK in node.actionList)
        }
    }.also(::runOnMainSync).get()
    sendStatus(0, Bundle().apply {
        putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\n${activity.getText(state)} " +
            "(font=${activity.resources.configuration.fontScale}): " + items.entries.joinToString { (id, item) ->
                "${activity.resources.getResourceEntryName(id)}=${item.box?.flattenToString() ?: "gone"}" +
                    (item.name?.let { " '$it'" } ?: "") + (if (item.clipped) " clipped" else "") +
                    (if (item.description != null) " described" else "") +
                    (if (item.visibility == View.INVISIBLE) " invisible" else "") +
                    (if (!item.enabled) " disabled" else "") + (if (item.click) " click" else "")
            } + "\n")
    })
    val retry = items.getValue(R.id.retry)
    val failed = state == R.string.save_failed || state == R.string.open_failed
    val blocked = state == R.string.open_failed || state == R.string.opening
    val overview = items.getValue(R.id.overview)
    val more = items.getValue(R.id.more)
    val status = items.getValue(R.id.status)
    check(!status.clipped && status.visibleToUser && status.name == activity.getString(state)) {
        "Status was clipped, hidden or mislabeled: $status"
    }
    check(items.getValue(R.id.redo).box == null || items.getValue(R.id.undo).box != null) { "Undo overflowed before Redo" }
    check(retry.name == activity.getString(R.string.retry) && !retry.clipped &&
        retry.visibility == (if (failed) View.VISIBLE else View.INVISIBLE) &&
        retry.visibleToUser == failed && retry.enabled == failed && retry.click == failed) { "Invalid Retry: $retry" }
    check(overview.name.equals(activity.getString(R.string.overview), ignoreCase = true) &&
        !overview.clipped && overview.visibleToUser && overview.enabled == !blocked && overview.click == !blocked)
    check(more.name == activity.getString(R.string.more_actions) && more.visibleToUser && more.enabled && more.click)
    val bar = checkNotNull(items.getValue(R.id.toolbar).box)
    check(bar.bottom <= checkNotNull(items.getValue(R.id.sheet).box).top)
    val minimum = (activity.resources.displayMetrics.density * 48).roundToInt()
    val targets = listOf(R.id.retry, R.id.undo, R.id.redo, R.id.overview, R.id.more).mapNotNull { items.getValue(it).box }
    check(targets.all { bar.contains(it) && it.width() >= minimum && it.height() >= minimum } &&
        targets.zipWithNext().all { (a, b) -> a.right <= b.left }) { "Unusable row: $targets in $bar" }
    if (baseline != null) check(items.mapValues { it.value.box } == baseline.mapValues { it.value.box }) {
        "Chrome or writable sheet moved in ${activity.getText(state)}"
    }
    return items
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
            check(!activity.findViewById<View>(R.id.undo).isEnabled && !activity.findViewById<View>(R.id.redo).isEnabled) {
                "A cold open must not reuse the prior edit session"
            }
        }
        val at = grid(activity)
        val line = at(3, 4)
        val dot = at(7, 7)
        val latest = at(5, 8)
        when (phase) {
            "checkpoint-draw" -> {
                val ready = chrome(activity, R.string.new_sheet, checkNotNull(opening))
                val title = ready.getValue(R.id.sheet_title)
                check(!title.clipped && title.name == activity.getString(R.string.temporary_sketch))
                expect("new sheet", emptyList(), listOf(line, dot))
                contact(NIB, at(2, 4), at(4, 4), via = line, beforeLift = status::expectQuiet)
                status.await(R.string.saved)
                contact(NIB, dot)
                status.await(R.string.saved)
                chrome(activity, R.string.saved, ready)
                expect("acknowledged line and dot", listOf(line, dot), emptyList())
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
                    tap(checkNotNull(failed.getValue(R.id.retry).box)) // Never go through More.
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
                EditorUi(this).toolbarAction(activity, R.id.undo, R.string.undo)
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
    val (copy, opening) = startOpeningSheet(recovered = true)
    StatusChanges(this, copy).use { status ->
        status.await(R.string.open_failed)
        val failed = chrome(copy, R.string.open_failed, opening)
        val title = failed.getValue(R.id.sheet_title)
        check(!title.clipped && title.name == copy.getString(R.string.recovered_title))
        val at = grid(copy)
        val attempted = at(3, 4)
        contact(NIB, attempted)
        expect("failed open blocks nib edits", emptyList(), listOf(attempted))
        status.expectQuiet()
        tap(checkNotNull(failed.getValue(R.id.retry).box))
        status.await(R.string.opening)
        status.await(R.string.open_failed)
        check(Files.readAllBytes(copyFile).contentEquals(broken)) { "Retry wrote over an unreadable copy" }

        val saved = Files.readAllBytes(original.resolve(PrototypeCheckpoint.NAME))
        Files.write(copyFile, saved)
        fun focus() = FutureTask { copy.currentFocus?.id }.also(::runOnMainSync).get()
        repeat(5) { if (focus() != R.id.retry) sendKeyDownUpSync(KeyEvent.KEYCODE_TAB) }
        check(focus() == R.id.retry) { "Keyboard cannot reach Retry" }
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
