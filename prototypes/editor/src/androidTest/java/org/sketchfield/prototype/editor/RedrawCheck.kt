package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/** Test APK only. Drive the displayed Activity, then sample the composed screen (not model counts). */
class RedrawCheck : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        try {
            val activity = startActivitySync(Intent(targetContext, EditorActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            })
            waitForIdleSync()
            val sheet = bounds(activity, R.id.sheet)
            val unit = min(sheet.width(), sheet.height()) / 12
            check(unit > 8) { "Sheet not laid out" }
            fun at(x: Int, y: Int) = Point(sheet.left + unit * x, sheet.top + unit * y)
            val a = at(3, 3)
            val b = at(7, 6)
            expect("empty", emptyList(), listOf(a, b))
            stroke(at(2, 3), a, at(4, 3)) // Horizontal A, vertical B.
            stroke(at(7, 5), b, at(7, 7))
            expect("draw two", listOf(a, b), emptyList())
            tap(bounds(activity, R.id.undo))
            expect("undo", listOf(a), listOf(b))
            tap(bounds(activity, R.id.redo))
            expect("redo", listOf(a, b), emptyList())
            pan(at(3, 9), at(6, 9), at(4, 10), at(7, 10))
            expect("pan", listOf(at(4, 4), at(8, 7)), listOf(a, b, at(3, 9), at(7, 10)))
            finish(Activity.RESULT_OK, message("PASS: final ink redrawn at the new positions"))
        } catch (e: Exception) {
            finish(Activity.RESULT_CANCELED, message("FAIL: $e"))
        }
    }

    private fun bounds(activity: Activity, id: Int): Rect {
        val bounds = Rect()
        runOnMainSync {
            val view = activity.findViewById<View>(id)
            val xy = IntArray(2)
            view.getLocationOnScreen(xy)
            bounds.set(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
        }
        return bounds
    }

    private fun stroke(from: Point, via: Point, to: Point) {
        val down = SystemClock.uptimeMillis()
        send(down, MotionEvent.ACTION_DOWN, MotionEvent.TOOL_TYPE_STYLUS, from)
        send(down, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_STYLUS, via)
        send(down, MotionEvent.ACTION_UP, MotionEvent.TOOL_TYPE_STYLUS, to)
    }

    private fun tap(button: Rect) {
        val down = SystemClock.uptimeMillis()
        val center = Point(button.centerX(), button.centerY())
        send(down, MotionEvent.ACTION_DOWN, MotionEvent.TOOL_TYPE_FINGER, center)
        send(down, MotionEvent.ACTION_UP, MotionEvent.TOOL_TYPE_FINGER, center)
    }

    private fun pan(a: Point, b: Point, nextA: Point, nextB: Point) {
        val down = SystemClock.uptimeMillis()
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(down, MotionEvent.ACTION_DOWN, MotionEvent.TOOL_TYPE_FINGER, a)
        send(down, MotionEvent.ACTION_POINTER_DOWN or second, MotionEvent.TOOL_TYPE_FINGER, a, b)
        send(down, MotionEvent.ACTION_MOVE, MotionEvent.TOOL_TYPE_FINGER, nextA, nextB)
        send(down, MotionEvent.ACTION_POINTER_UP or second, MotionEvent.TOOL_TYPE_FINGER, nextA, nextB)
        send(down, MotionEvent.ACTION_UP, MotionEvent.TOOL_TYPE_FINGER, nextA)
    }

    private fun send(down: Long, action: Int, tool: Int, vararg points: Point) {
        val props = Array(points.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = i + 3
                toolType = tool
            }
        }
        val coords = Array(points.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = points[i].x.toFloat()
                y = points[i].y.toFloat()
                pressure = 1f
                size = 1f
            }
        }
        val source = if (tool == MotionEvent.TOOL_TYPE_STYLUS) InputDevice.SOURCE_STYLUS
            else InputDevice.SOURCE_TOUCHSCREEN
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, points.size, props, coords,
            0, 0, 1f, 1f, 0, 0, source, 0)
        try {
            sendPointerSync(event)
        } finally {
            event.recycle()
        }
    }

    private fun expect(step: String, ink: List<Point>, paper: List<Point>) {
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
