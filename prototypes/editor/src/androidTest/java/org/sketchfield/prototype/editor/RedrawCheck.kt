package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.MotionEvent.BUTTON_STYLUS_PRIMARY as SWITCH
import android.view.MotionEvent.TOOL_TYPE_ERASER as ERASER
import android.view.MotionEvent.TOOL_TYPE_FINGER as FINGER
import android.view.MotionEvent.TOOL_TYPE_MOUSE as MOUSE
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.nio.file.Files
import java.util.concurrent.FutureTask
import kotlin.math.min

/** Test APK only. Drive the displayed Activity, then sample the composed screen (not model counts). */
open class RedrawCheck : Instrumentation() {
    private var mode = "redraw"
    private var size = 0
    private var backend: String? = null
    private var recoveryFence: String? = null
    private var recoveryFixture = "erase-v1"
    private var killedPid: String? = null

    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application =
        if (className == EditorApplication::class.java.name) newApplication(UiCheckApplication::class.java, context)
        else super.newApplication(cl, className, context)

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        mode = arguments?.getString("check") ?: "redraw"
        size = arguments?.getString("size")?.toIntOrNull() ?: 0
        backend = arguments?.getString("backend")
        recoveryFence = arguments?.getString("fence")
        recoveryFixture = arguments?.getString("fixture") ?: "erase-v1"
        killedPid = arguments?.getString("killedPid")
        start()
    }

    override fun onStart() {
        try {
            val pass = when (mode) {
                "replay", "replay-overview" -> {
                    val task = FutureTask {
                        val report: (String) -> Unit = { sendStatus(0, message(it)) }
                        if (mode == "replay") {
                            checkReplay(targetContext, report)
                            "finalized replay after pan and return"
                        } else {
                            checkReplayOverview(targetContext, report)
                            "Overview fit and all-visible finalized replay"
                        }
                    }
                    runOnMainSync(task)
                    task.get() // Bring UI-thread check failures back to the instrumentation result.
                }
                "redraw" -> {
                    Files.deleteIfExists(scratch().resolve(PrototypeCheckpoint.NAME))
                    val first = freshSheet()
                    StatusChanges(this, first).use { it.await(R.string.new_sheet) }
                    checkEditing(first)
                    // A second Activity now shares the session. Undo to blank before routing checks.
                    runOnMainSync {
                        val undo = first.findViewById<View>(R.id.undo)
                        var remaining = 32 // More than the completed edits in checkEditing.
                        while (undo.isEnabled) {
                            check(remaining-- > 0) { "Could not undo the test marks" }
                            undo.performClick()
                        }
                    }
                    checkPointerRouting(freshSheet())
                    "pen erase, undo/redo, pan and return to nib"
                }
                "zoom" -> checkZoom()
                "overview" -> checkOverview()
                "backup-roundtrip", "backup-reopen" -> checkBackup(coldReopen = mode == "backup-reopen")
                "checkpoint-draw", "checkpoint-edit", "checkpoint-reopen" -> checkCheckpoint(mode, scratch())
                "checkpoint-open" -> checkOpenFailure(scratch())
                "cost-seed", "cost-save", "cost-save-label", "cost-save-settled", "cost-cold", "cost-writer" ->
                    checkCheckpointCost(mode, size) { sendStatus(0, message(it)) }
                "storage-write" -> checkStorageWrites(targetContext) { sendStatus(0, message(it)) }
                "sqlite-dispatch" -> checkSqliteDispatch { sendStatus(0, message(it)) }
                "sqlite-history" -> checkSqliteHistory { sendStatus(0, message(it)) }
                "sqlite-backup" -> checkSqliteBackup { sendStatus(0, message(it)) }
                "sqlite-open-failure-prepare", "sqlite-open-failure-reject" ->
                    checkSqliteOpenFailure(prepare = mode == "sqlite-open-failure-prepare") { sendStatus(0, message(it)) }
                "sqlite-quota" -> checkSqliteQuota { sendStatus(0, message(it)) }
                "sqlite-maintenance" -> checkSqliteMaintenance { sendStatus(0, message(it)) }
                "sqlite-activity-cost" -> checkSqliteActivityCost(size, checkNotNull(backend)) { sendStatus(0, message(it)) }
                "sqlite-recovery-cut", "sqlite-recovery-open" ->
                    checkSqliteRecovery(mode == "sqlite-recovery-cut", checkNotNull(recoveryFence), killedPid?.toInt(),
                        recoveryFixture) {
                        sendStatus(0, message(it))
                    }
                else -> error("Unknown editor check")
            }
            finish(Activity.RESULT_OK, message("PASS: $pass"))
        } catch (e: Exception) {
            finish(Activity.RESULT_CANCELED, message("FAIL: ${(e.cause ?: e).stackTraceToString()}"))
        }
    }

    // Fail closed if instrumentation did not substitute its test-only storage root.
    private fun scratch() = (targetContext.applicationContext as UiCheckApplication).sketchDirectory()

    internal fun freshSheet(type: Class<out Activity> = EditorActivity::class.java): Activity = startActivitySync(Intent(targetContext, type).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    }).also { waitForIdleSync() }

    private fun checkEditing(activity: Activity) {
        val at = grid(activity)
        val a = at(3, 3)
        val b = at(7, 3)
        val dot = at(5, 3)
        // At full pressure the ink radius is 3 px. This dot sits just outside the 8 + 3 px reach.
        fun neighbor(p: Point) = Point(p.x, p.y + 15)
        val undo = bounds(activity, R.id.undo)
        val ui = EditorUi(this)
        expect("empty", emptyList(), listOf(a, b))
        contact(NIB, at(2, 3), at(4, 3), via = a)
        contact(NIB, at(7, 2), at(7, 4), via = b)
        expect("draw two", listOf(a, b), emptyList())
        tap(undo)
        expect("undo ink", listOf(a), listOf(b))
        ui.redo(activity)
        expect("redo ink", listOf(a, b), emptyList())
        contact(NIB, dot)
        contact(NIB, neighbor(dot))
        movePair(at(3, 8), at(6, 8), at(4, 10), at(7, 10))

        val hits = listOf(at(4, 5), at(6, 5), at(8, 5), at(8, 4), at(8, 6)) // Includes both caps of B.
        val keep = neighbor(at(6, 5))
        val all = hits + keep
        val old = listOf(a, b, dot, neighbor(dot))
        expect("pan four strokes", all, old + listOf(at(3, 8), at(7, 10)))
        val start = at(1, 5)
        val end = at(10, 5)
        val noTrail = listOf(start, at(7, 5), end)
        contact(ERASER, start, end) // Only DOWN and UP, both in blank space.
        expect("sparse eraser removes two whole lines and a dot", listOf(keep), hits + noTrail)
        tap(undo)
        expect("one undo restores all three", all, noTrail)

        val down = SystemClock.uptimeMillis()
        send(down, MotionEvent.ACTION_DOWN, ERASER, start)
        send(down, MotionEvent.ACTION_MOVE, ERASER, end)
        expect("erase preview", listOf(keep), hits + noTrail)
        send(down, MotionEvent.ACTION_CANCEL, ERASER, end)
        expect("cancel restores preview", all, noTrail)
        contact(ERASER, at(1, 3), at(10, 3)) // Same sweep at the pre-pan position: must miss.
        expect("old location misses", all, old)
        ui.checkRedo(activity, enabled = true)
        ui.redo(activity)
        expect("redo survived cancel and miss", listOf(keep), hits + noTrail)

        val ink = listOf(at(2, 9), at(5, 9), at(9, 9))
        contact(NIB, ink.first(), ink.last(), via = ink[1], afterButtons = SWITCH)
        expect("nib draws even with a late switch press", ink + keep, hits)
        contact(ERASER, at(5, 8), at(5, 10))
        expect("flipped tip removes new line", listOf(keep), ink)
        contact(NIB, ink[1])
        expect("flip straight back to nib without the toolbar", listOf(keep, ink[1]), listOf(ink.first(), ink.last()))
        contact(NIB, at(5, 8), at(5, 10), downButtons = SWITCH, afterButtons = 0)
        expect("switch held at down erases despite release at lift", listOf(keep), ink + at(5, 8))
        contact(NIB, at(3, 8))
        expect("ordinary nib immediately draws again", listOf(keep, at(3, 8)), ink + hits)
    }

    private fun checkPointerRouting(activity: Activity) {
        val at = grid(activity)
        val hit = at(3, 4)
        val safe = at(8, 7)
        contact(NIB, hit)
        contact(NIB, safe)
        contact(FINGER, safe, at(9, 7), downButtons = SWITCH)
        contact(MOUSE, hit, at(4, 4), downButtons = SWITCH)
        val hover = SystemClock.uptimeMillis()
        send(hover, MotionEvent.ACTION_HOVER_ENTER, ERASER, safe)
        send(hover, MotionEvent.ACTION_HOVER_MOVE, ERASER, hit)
        send(hover, MotionEvent.ACTION_HOVER_EXIT, ERASER, hit)
        expect("finger, mouse and hover do not edit", listOf(hit, safe), listOf(at(9, 7), at(4, 4)))

        // Supply one exact Android batch directly to the displayed sheet: system injection can split or
        // resample MOVE events. Reorder the pointer array after down, and hit only at the historical bend.
        val sheet = activity.findViewById<View>(R.id.sheet)
        val events = SheetEvents(activity)
        fun eraser(p: Point) = Pointer(11, ERASER, p)
        val palm = Pointer(5, FINGER, safe)
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        events.send(MotionEvent.ACTION_DOWN, palm)
        events.send(MotionEvent.ACTION_POINTER_DOWN or second, palm, eraser(at(2, 2)))
        events.send(MotionEvent.ACTION_MOVE, eraser(hit), palm, batchEnd = arrayOf(eraser(at(4, 2)), palm))
        events.send(MotionEvent.ACTION_POINTER_UP, eraser(at(4, 2)), palm)
        val finger = Pointer(9, FINGER, at(5, 7))
        val movedPalm = palm.copy(p = at(9, 8))
        val movedFinger = finger.copy(p = at(6, 8))
        events.send(MotionEvent.ACTION_POINTER_DOWN or second, palm, finger)
        events.send(MotionEvent.ACTION_MOVE, movedPalm, movedFinger)
        events.send(MotionEvent.ACTION_POINTER_UP or second, movedPalm, movedFinger)
        events.send(MotionEvent.ACTION_UP, movedPalm)
        expect("eraser follows ID and history; resting fingers do not pan", listOf(safe), listOf(hit, movedPalm.p))

        events.send(MotionEvent.ACTION_DOWN, eraser(safe))
        events.send(MotionEvent.ACTION_MOVE, Pointer(11, NIB, at(4, 8))) // Tool type changed without lifting.
        events.send(MotionEvent.ACTION_UP, Pointer(11, NIB, at(4, 8)))
        expect("tool change discards contact instead of switching edits", listOf(safe), listOf(at(4, 8)))
        fun interrupted(label: String, interrupt: () -> Unit) {
            events.send(MotionEvent.ACTION_DOWN, eraser(safe))
            expect("$label preview", emptyList(), listOf(safe))
            runOnMainSync(interrupt)
            events.send(MotionEvent.ACTION_UP, eraser(safe))
            expect("$label discards erasure", listOf(safe), listOf(hit))
        }
        interrupted("focus loss") { sheet.onWindowFocusChanged(false); sheet.onWindowFocusChanged(true) }
        interrupted("pause") { callActivityOnPause(activity); callActivityOnResume(activity) }
    }

    internal fun bounds(activity: Activity, id: Int): Rect {
        val bounds = Rect()
        runOnMainSync {
            val view = activity.findViewById<View>(id)
            val xy = IntArray(2)
            view.getLocationOnScreen(xy)
            bounds.set(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
        }
        return bounds
    }

    internal fun grid(activity: Activity): (Int, Int) -> Point {
        val sheet = bounds(activity, R.id.sheet)
        val unit = min(sheet.width(), sheet.height()) / 12
        check(unit > 16) { "Sheet too small for the test marks" }
        return { x, y -> Point(sheet.left + unit * x, sheet.top + unit * y) }
    }

    /** Return the offered DOWN/UP event times so callers can check the exact saved samples. */
    internal fun contact(tool: Int, from: Point, to: Point = from, via: Point? = null,
                        downButtons: Int = 0, afterButtons: Int = downButtons,
                        beforeInjectUp: () -> Unit = {}, beforeLift: () -> Unit = {}): Pair<Long, Long> {
        val down = SystemClock.uptimeMillis()
        val start = send(down, MotionEvent.ACTION_DOWN, tool, from, buttons = downButtons)
        if (via != null) send(down, MotionEvent.ACTION_MOVE, tool, via, buttons = afterButtons)
        beforeLift()
        val end = send(down, MotionEvent.ACTION_UP, tool, to, buttons = afterButtons, beforeInject = beforeInjectUp)
        return start to end
    }

    internal fun tap(button: Rect) { contact(FINGER, Point(button.centerX(), button.centerY())) }

    internal fun movePair(a: Point, b: Point, nextA: Point, nextB: Point) {
        val down = SystemClock.uptimeMillis()
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(down, MotionEvent.ACTION_DOWN, FINGER, a)
        send(down, MotionEvent.ACTION_POINTER_DOWN or second, FINGER, a, b)
        send(down, MotionEvent.ACTION_MOVE, FINGER, nextA, nextB)
        send(down, MotionEvent.ACTION_POINTER_UP or second, FINGER, nextA, nextB)
        send(down, MotionEvent.ACTION_UP, FINGER, nextA)
    }

    private fun send(down: Long, action: Int, tool: Int, vararg points: Point, buttons: Int = 0,
                     beforeInject: () -> Unit = {}): Long {
        val event = motion(down, action, Array(points.size) { Pointer(it + 3, tool, points[it]) }, buttons)
        try {
            val time = event.eventTime
            beforeInject()
            sendPointerSync(event)
            return time
        } finally {
            event.recycle()
        }
    }

    internal data class Pointer(val id: Int, val tool: Int, val p: Point, val pressure: Float = 1f)

    /** Give the displayed sheet exact pointer IDs, order and history without platform resampling. */
    internal inner class SheetEvents(activity: Activity) {
        private val sheet = activity.findViewById<View>(R.id.sheet)
        private val origin = bounds(activity, R.id.sheet)
        private var down = 0L

        fun send(action: Int, vararg pointers: Pointer, batchEnd: Array<Pointer>? = null): Long {
            if (action == MotionEvent.ACTION_DOWN) down = SystemClock.uptimeMillis()
            val event = motion(down, action, pointers)
            try {
                if (batchEnd != null) event.addBatch(SystemClock.uptimeMillis(), coords(batchEnd), 0)
                event.offsetLocation(-origin.left.toFloat(), -origin.top.toFloat())
                runOnMainSync { sheet.dispatchTouchEvent(event) }
                return event.eventTime
            } finally {
                event.recycle()
            }
        }
    }

    private fun coords(points: Array<out Pointer>) = Array(points.size) { i ->
        MotionEvent.PointerCoords().apply {
            x = points[i].p.x.toFloat()
            y = points[i].p.y.toFloat()
            pressure = points[i].pressure
            size = 1f
        }
    }

    private fun motion(down: Long, action: Int, points: Array<out Pointer>, buttons: Int = 0): MotionEvent {
        val props = Array(points.size) { i ->
            MotionEvent.PointerProperties().apply { id = points[i].id; toolType = points[i].tool }
        }
        val source = when {
            points.any { it.tool == NIB || it.tool == ERASER } -> InputDevice.SOURCE_STYLUS
            points.any { it.tool == MOUSE } -> InputDevice.SOURCE_MOUSE
            else -> InputDevice.SOURCE_TOUCHSCREEN
        }
        return MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, points.size, props, coords(points),
            0, buttons, 1f, 1f, 0, 0, source, 0)
    }

    internal fun expect(step: String, ink: List<Point>, paper: List<Point>) {
        waitForIdleSync() // Idle need not mean the new frame has reached the compositor.
        val deadline = SystemClock.uptimeMillis() + 3_000
        do {
            val pixels = checkNotNull(uiAutomation.takeScreenshot()) { "Cannot read the emulator screen" }
            val matches = try {
                ink.all { Color.red(pixels.getPixel(it.x, it.y)) < 32 } &&
                    paper.all { Color.red(pixels.getPixel(it.x, it.y)) > 224 }
            } finally {
                pixels.recycle()
            }
            if (matches) {
                sendStatus(0, message("$step: ${ink.size} ink and ${paper.size} paper positions matched"))
                return
            }
            SystemClock.sleep(40)
        } while (SystemClock.uptimeMillis() < deadline)
        error("$step: expected ink at $ink and paper at $paper")
    }

    private fun message(text: String) = Bundle().apply { putString(REPORT_KEY_STREAMRESULT, "\n$text\n") }
}
