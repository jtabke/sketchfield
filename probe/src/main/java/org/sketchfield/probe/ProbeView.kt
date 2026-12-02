package org.sketchfield.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.SystemClock
import android.os.Trace
import android.util.Log
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/** Buffered Android control. No prediction, render loop, SDK overlay or EPD mode changes. */
internal class ProbeView(context: Context) : View(context) {
    private data class Pinch(val x: Double, val y: Double, val span: Double)

    private val camera = Camera()
    private val ink = InkBuffer()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        strokeCap = Paint.Cap.ROUND
    }
    private var pinch: Pinch? = null
    private var suppressFingers = false
    private var maxDispatchAgeMs = 0L
    var timings: ActionTimings? = null
    val gestureActive: Boolean get() = ink.live != null || pinch != null

    // Captured once, outside the measured loop. Start between gestures, on a laid-out sheet.
    fun timingContext(): String? {
        if (!hasWindowFocus() || width == 0 || height == 0 || gestureActive) return null
        return "$width $height ${ink.strokes.size} ${ink.strokes.sumOf { it.size.toLong() }} ${camera.scale}"
    }

    init {
        setBackgroundColor(Color.WHITE)
        contentDescription = resources.getString(R.string.sheet)
    }

    fun cancelInteraction() {
        if (ink.live != null) {
            timings?.cancelLivePen()
            ink.end(commit = false)
            invalidate()
        }
        pinch = null
        suppressFingers = true
    }

    private fun sample(x: Float, y: Float, p: Float, time: Long) =
        Sample(camera.worldX(x.toDouble()), camera.worldY(y.toDouble()), p, time)

    private fun MotionEvent.current(i: Int) = sample(getX(i), getY(i), getPressure(i), eventTime)

    private fun requestDrawFor(action: ProbeAction, event: MotionEvent, handlerMs: Long) {
        timings?.record(action, event.eventTime, handlerMs, SystemClock.uptimeMillis())
        invalidate()
    }

    // The surface handles continuous pen/gesture input, not button clicks.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handlerMs = if (timings == null) 0L else SystemClock.uptimeMillis()
        val action = event.actionMasked
        val index = event.actionIndex
        if (action == MotionEvent.ACTION_CANCEL) {
            cancelInteraction()
            Log.i("SketchfieldProbe", "cancel")
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) {
            cancelInteraction()
            suppressFingers = false
        }
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        if (down && event.getToolType(index) == MotionEvent.TOOL_TYPE_STYLUS && ink.live == null) {
            requestUnbufferedDispatch(event)
            pinch = null
            suppressFingers = true  // until a fresh touch sequence, even after pen up
            maxDispatchAgeMs = SystemClock.uptimeMillis() - event.eventTime
            ink.begin(event.getPointerId(index), event.current(index))
            requestDrawFor(ProbeAction.PEN_DOWN, event, handlerMs)
            return true
        }

        val live = ink.live
        if (live != null) {
            val i = event.findPointerIndex(live.pointerId)
            val up = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
            val ending = up && i == index
            if (i >= 0 && (action == MotionEvent.ACTION_MOVE || ending)) {
                for (h in 0 until event.historySize) {
                    live.points.add(sample(event.getHistoricalX(i, h), event.getHistoricalY(i, h),
                        event.getHistoricalPressure(i, h), event.getHistoricalEventTime(h)))
                }
                live.points.add(event.current(i))
                maxDispatchAgeMs = maxOf(maxDispatchAgeMs, SystemClock.uptimeMillis() - event.eventTime)
                if (ending) {
                    val canceled = Build.VERSION.SDK_INT >= 33 &&
                        event.flags and MotionEvent.FLAG_CANCELED != 0
                    ink.end(commit = !canceled)
                    // No per-sample logging; this is queue age, NOT pen-to-display latency.
                    Log.i("SketchfieldProbe", "commit=${!canceled} samples=${live.points.size} " +
                        "maxCurrentDispatchAgeMs=$maxDispatchAgeMs")
                    if (canceled) {
                        timings?.cancelLivePen()
                        invalidate()
                        return true
                    }
                }
                requestDrawFor(if (ending) ProbeAction.PEN_UP else ProbeAction.PEN_MOVE, event, handlerMs)
            }
            return true
        }

        if (!suppressFingers) navigate(event, handlerMs)
        return true
    }

    private fun navigate(event: MotionEvent, handlerMs: Long) {
        if (event.pointerCount != 2 ||
            event.actionMasked !in NAV_ACTIONS ||
            event.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER ||
            event.getToolType(1) != MotionEvent.TOOL_TYPE_FINGER) {
            pinch = null
            return
        }
        val x0 = event.getX(0).toDouble()
        val y0 = event.getY(0).toDouble()
        val x1 = event.getX(1).toDouble()
        val y1 = event.getY(1).toDouble()
        val now = Pinch((x0 + x1) / 2, (y0 + y1) / 2, hypot(x0 - x1, y0 - y1))
        val old = pinch
        if (old != null && old.span > 1 && now.span > 1) {
            camera.navigate(old.x, old.y, now.x, now.y, now.span / old.span)
            requestDrawFor(ProbeAction.NAV_UPDATE, event, handlerMs)
        }
        pinch = now
    }

    override fun onDraw(canvas: Canvas) {
        val recorder = timings
        val startMs = if (recorder == null) 0L else SystemClock.uptimeMillis()
        Trace.beginSection("SF.draw")
        try {
            // Deliberately replay all segments. This is the small-scene control,
            // not the proposed large-document renderer.
            for (stroke in ink.strokes) drawStroke(canvas, stroke)
            ink.live?.let { drawStroke(canvas, it.points) }
        } finally {
            Trace.endSection()
        }
        recorder?.drawn(startMs, SystemClock.uptimeMillis())
    }

    private fun width(pressure: Float) =
        ((1.5 + 4.0 * pressure.coerceIn(0f, 1f)) * camera.scale).toFloat()

    private fun drawStroke(canvas: Canvas, points: List<Sample>) {
        var prev = points.first()
        canvas.drawCircle(camera.viewX(prev.x), camera.viewY(prev.y), width(prev.pressure) / 2, pen)
        for (i in 1 until points.size) {
            val p = points[i]
            pen.strokeWidth = width((prev.pressure + p.pressure) / 2)
            canvas.drawLine(camera.viewX(prev.x), camera.viewY(prev.y),
                camera.viewX(p.x), camera.viewY(p.y), pen)
            prev = p
        }
    }

    private companion object {
        val NAV_ACTIONS = setOf(MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE)
    }
}
