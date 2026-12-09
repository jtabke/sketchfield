package org.sketchfield.probe.test

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.MotionEvent.*
import android.view.View
import org.sketchfield.probe.ProbeActivity
import org.sketchfield.probe.R
import java.util.concurrent.FutureTask

/** Test APK only. Dispatch view-local events to the real sheet; inspect its next software redraw. */
class InputIntegrityCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) = start()

    override fun onStart() {
        val failure = runCatching {
            val activity = startActivitySync(Intent(targetContext, ProbeActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            waitForIdleSync()
            val checks = FutureTask {
                val sheets = ArrayList<View>()
                activity.window.decorView.findViewsWithText(sheets, activity.getString(R.string.sheet),
                    View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
                Sheet(sheets.single()).apply {
                    penFirst()
                    fingersFirst()
                    interruptAndRecover {
                        callActivityOnPause(activity)
                        callActivityOnResume(activity)
                    }
                }
            }
            runOnMainSync(checks)
            checks.get() // Report assertion failures to the host, not as a crash on the UI thread.
        }.exceptionOrNull()
        finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("input_integrity", failure?.stackTraceToString() ?: "PASS") })
    }
}

private data class Contact(val id: Int, val tool: Int, val x: Int, val y: Int) {
    fun properties() = PointerProperties().also { it.id = id; it.toolType = tool }
    fun coords() = PointerCoords().also { it.x = x.toFloat(); it.y = y.toFloat(); it.pressure = 1f }
}

private fun pen(x: Int, y: Int) = Contact(11, TOOL_TYPE_STYLUS, x, y)
private fun finger(id: Int, x: Int, y: Int) = Contact(id, TOOL_TYPE_FINGER, x, y)

private class Sheet(private val view: View) {
    private var time = SystemClock.uptimeMillis() - 1000 // Ordered samples; not a timing trial.
    private var down = time

    private fun send(action: Int, vararg points: Contact, index: Int = 0, history: List<Contact>? = null) {
        if (action == ACTION_DOWN) down = time
        val event = MotionEvent.obtain(down, time++, action or (index shl ACTION_POINTER_INDEX_SHIFT),
            points.size, points.map { it.properties() }.toTypedArray(),
            (history ?: points.asList()).map { it.coords() }.toTypedArray(),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try {
            if (history != null) event.addBatch(time++, points.map { it.coords() }.toTypedArray(), 0)
            check(view.dispatchTouchEvent(event)) { "Unhandled ${MotionEvent.actionToString(event.action)}" }
        } finally {
            event.recycle()
        }
    }

    private fun snapshot(): Bitmap {
        check(view.width >= 200 && view.height >= 180) { "Test needs a 200 × 180 px area of the sheet" }
        return Bitmap.createBitmap(200, 180, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
    }

    private fun Bitmap.expect(x: Int, y: Int, ink: Boolean = true) {
        val color = getPixel(x, y)
        check(if (ink) Color.red(color) < 128 else color == Color.WHITE) {
            "Expected ${if (ink) "ink" else "paper"} at ($x,$y); got ${Integer.toHexString(color)}"
        }
    }

    fun penFirst() {
        val palm = finger(3, 160, 20)
        val other = finger(7, 180, 20)
        send(ACTION_DOWN, pen(20, 40))
        send(ACTION_POINTER_DOWN, pen(20, 40), palm, index = 1)
        send(ACTION_MOVE, pen(40, 40), palm)
        send(ACTION_POINTER_UP, pen(40, 60), palm, index = 0)
        val committed = snapshot()
        committed.expect(40, 40) // corner
        committed.expect(40, 60)
        committed.expect(palm.x, palm.y, ink = false)

        // One remaining finger alone could never pan. Add a second without lifting the palm.
        send(ACTION_POINTER_DOWN, palm, other, index = 1)
        val a = palm.copy(y = 100)
        val b = other.copy(y = 100)
        send(ACTION_MOVE, a, b)
        check(committed.sameAs(snapshot())) { "Surviving palm and second finger changed the sheet" }
        send(ACTION_POINTER_UP, a, b, index = 1)
        send(ACTION_UP, a)

        // Only a fresh sequence may navigate. Double the span and move the stroke's corner.
        val left = palm.copy(x = 20, y = 40)
        val right = other.copy(x = 60, y = 40)
        send(ACTION_DOWN, left)
        send(ACTION_POINTER_DOWN, left, right, index = 1)
        send(ACTION_MOVE, left.copy(x = 60, y = 80), right.copy(x = 140, y = 80))
        snapshot().apply {
            expect(100, 80); expect(62, 80); expect(100, 118) // moved corner and both scaled legs
            expect(40, 40, ink = false)
        }
        send(ACTION_MOVE, left, right)
        send(ACTION_POINTER_UP, left, right, index = 1)
        send(ACTION_UP, left)
        check(committed.sameAs(snapshot())) { "Inverse pinch did not restore only the committed ink" }
    }

    fun fingersFirst() {
        val a = finger(3, 150, 90)
        val b = finger(7, 175, 90)
        send(ACTION_DOWN, a.copy(y = 80))
        send(ACTION_POINTER_DOWN, a.copy(y = 80), b.copy(y = 80), index = 1)
        send(ACTION_MOVE, a, b)
        snapshot().expect(30, 50) // move the previous stroke down 10 px before the pen arrives
        send(ACTION_POINTER_DOWN, a, b, pen(20, 90), index = 2)
        val resting = b.copy(y = 120)
        send(ACTION_MOVE, a.copy(y = 120), resting, pen(20, 90)) // fingers move, camera must not
        send(ACTION_POINTER_UP, a.copy(y = 120), resting, pen(20, 90), index = 0)
        send(ACTION_MOVE, resting, pen(60, 130), history = listOf(resting, pen(20, 130))) // index 1
        send(ACTION_POINTER_UP, resting, pen(60, 130), index = 0)
        send(ACTION_UP, pen(60, 90)) // same pen ID, now index 0
        snapshot().apply {
            expect(20, 110); expect(40, 130); expect(60, 110) // left, bottom, right of a U
            expect(40, 110, ink = false) // skipping the history point would take this shortcut
            expect(resting.x, resting.y, ink = false)
            expect(30, 50) // no further pan while the pen owned the sheet
        }
    }

    fun interruptAndRecover(pauseResume: () -> Unit) {
        val committed = snapshot()
        val tip = pen(130, 155)
        for (pause in listOf(false, true)) {
            send(ACTION_DOWN, pen(90, tip.y))
            send(ACTION_MOVE, tip)
            snapshot().expect(110, tip.y) // must actually have live ink to discard
            if (pause) pauseResume() else send(ACTION_CANCEL, tip)
            check(committed.sameAs(snapshot())) {
                "${if (pause) "Pause" else "CANCEL"} did not discard only the live stroke"
            }
        }
        send(ACTION_DOWN, tip)
        send(ACTION_UP, tip)
        val palm = finger(3, 160, 20)
        send(ACTION_DOWN, palm) // clears any preview; the new tap must be committed
        send(ACTION_UP, palm)
        snapshot().apply { expect(tip.x, tip.y); expect(palm.x, palm.y, ink = false) }
    }
}
