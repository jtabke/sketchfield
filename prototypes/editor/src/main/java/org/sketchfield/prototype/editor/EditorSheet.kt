package org.sketchfield.prototype.editor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.StrokeSample

internal class EditorSheet(context: Context, attrs: AttributeSet) : View(context, attrs) {
    val document = StrokeDocument()
    var onStrokeCommitted: () -> Unit = {}

    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        strokeCap = Paint.Cap.ROUND
    }
    private val live = ArrayList<StrokeSample>()
    private var penId = MotionEvent.INVALID_POINTER_ID
    private var suppressPan = false
    private var panning = false
    private var centroidX = 0.0
    private var centroidY = 0.0

    // Top left in world units. At this prototype's fixed scale, one unit is one view pixel.
    private var worldLeft = 0.0
    private var worldTop = 0.0

    fun cancelGesture() {
        if (live.isNotEmpty()) {
            live.clear()
            invalidate()
        }
        penId = MotionEvent.INVALID_POINTER_ID
        panning = false
        suppressPan = true // A resting finger must lift before it can start a new gesture.
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelGesture()
    }

    // Continuous pen/pan surface, not a click target. The toolbar uses native Buttons.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            cancelGesture()
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) {
            cancelGesture()
            suppressPan = false
        }
        val index = event.actionIndex
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        val up = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
        if (down && penId == MotionEvent.INVALID_POINTER_ID &&
            event.getToolType(index) == MotionEvent.TOOL_TYPE_STYLUS &&
            event.getX(index) >= 0 && event.getX(index) < width &&
            event.getY(index) >= 0 && event.getY(index) < height) {
            penId = event.getPointerId(index)
            suppressPan = true
            panning = false
        }

        if (penId == MotionEvent.INVALID_POINTER_ID) {
            if (!suppressPan) pan(event)
            return true
        }
        val i = event.findPointerIndex(penId)
        val ending = up && index == i
        val canceled = ending && Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0
        if (i < 0 || canceled) {
            cancelGesture()
            return true
        }
        if (action == MotionEvent.ACTION_MOVE || (down && index == i) || ending) {
            appendSamples(event, i)
            if (ending) {
                document.addStroke(live)
                live.clear() // This buffer is never the source of a final stroke.
                penId = MotionEvent.INVALID_POINTER_ID
                onStrokeCommitted()
            }
            invalidate()
        }
        return true
    }

    private fun appendSamples(event: MotionEvent, i: Int) {
        fun append(x: Float, y: Float, time: Long, pressure: Float) {
            live.add(StrokeSample(worldLeft + x, worldTop + y, time, pressure))
        }
        for (h in 0 until event.historySize) {
            append(event.getHistoricalX(i, h), event.getHistoricalY(i, h),
                event.getHistoricalEventTime(h), event.getHistoricalPressure(i, h))
        }
        append(event.getX(i), event.getY(i), event.eventTime, event.getPressure(i))
    }

    private fun pan(event: MotionEvent) {
        if (event.pointerCount != 2 || event.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER ||
            event.getToolType(1) != MotionEvent.TOOL_TYPE_FINGER) {
            panning = false
            return
        }
        val x = (event.getX(0).toDouble() + event.getX(1)) / 2
        val y = (event.getY(0).toDouble() + event.getY(1)) / 2
        val action = event.actionMasked
        // MOVE can be resampled beyond the real position. Settle at the two-pointer centroid on lift.
        if (panning && (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_POINTER_UP)) {
            worldLeft -= x - centroidX
            worldTop -= y - centroidY
            invalidate()
        }
        centroidX = x
        centroidY = y
        panning = action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_MOVE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (i in 0 until document.strokeCount) drawInk(canvas, document[i].samples)
        drawInk(canvas, live)
    }

    private fun drawInk(canvas: Canvas, samples: List<StrokeSample>) {
        fun x(p: StrokeSample) = (p.x - worldLeft).toFloat()
        fun y(p: StrokeSample) = (p.y - worldTop).toFloat()
        BasicPen.replay(samples, dot = { p, width ->
            canvas.drawCircle(x(p), y(p), width / 2, pen)
        }, segment = { a, b, width ->
            pen.strokeWidth = width
            canvas.drawLine(x(a), y(a), x(b), y(b), pen)
        })
    }
}
