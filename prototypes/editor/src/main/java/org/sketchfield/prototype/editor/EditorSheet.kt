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
import org.sketchfield.core.canvas.TwoFingerNavigation
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.StrokeSample

internal class EditorSheet(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val camera = Viewport()
    private val navigation = TwoFingerNavigation(camera)
    private var document: StrokeDocument? = null
    private var eraser: StrokeEraser? = null // Only during an eraser contact, at its frozen scale.
    var commitEdit: ((StrokeDocument) -> Unit) -> Unit = {}

    fun display(document: StrokeDocument?) {
        if (this.document === document) return
        cancelGesture()
        this.document = document
        invalidate()
    }

    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        strokeCap = Paint.Cap.ROUND
    }
    private val live = ArrayList<StrokeSample>()
    private var penId = MotionEvent.INVALID_POINTER_ID
    private var penTool = MotionEvent.TOOL_TYPE_UNKNOWN

    fun overview() {
        // A toolbar accessibility action can arrive even while the sheet owns the pointer stream.
        if (penId != MotionEvent.INVALID_POINTER_ID) return
        val ink = document?.inkBounds()
        if (camera.fitInk(ink, paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)) {
            navigation.cancel() // Do not bridge a resting pair's old centroid across this camera change.
            invalidate()
        }
    }

    fun cancelGesture() {
        val redraw = live.isNotEmpty() || eraser?.hasHits == true
        live.clear()
        eraser = null // Dropping the pending sweep restores its preview; nothing was committed.
        penId = MotionEvent.INVALID_POINTER_ID
        navigation.cancel()
        if (redraw) invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelGesture()
    }

    // Continuous pen/navigation surface, not a click target. The toolbar uses native Buttons.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val doc = document ?: return true // No editable page during (or after failed) recovery.
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            cancelGesture()
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) {
            cancelGesture()
            navigation.startContact()
        }
        val index = event.actionIndex
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        val up = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
        if (down && penId == MotionEvent.INVALID_POINTER_ID) {
            val tool = event.getToolType(index)
            if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
                navigation.cancel() // Including fingers already resting on the sheet, even after pen lift.
                if (event.getX(index) >= 0 && event.getX(index) < width &&
                    event.getY(index) >= 0 && event.getY(index) < height) {
                    penId = event.getPointerId(index)
                    penTool = tool
                    // Latch mode and convert the 8-view-pixel eraser radius once at contact.
                    if (tool == MotionEvent.TOOL_TYPE_ERASER || event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0) {
                        eraser = StrokeEraser(doc, camera.worldLength(8.0))
                    }
                }
            }
        }

        val canceledUp = up && Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0
        if (penId == MotionEvent.INVALID_POINTER_ID) {
            if (canceledUp) navigation.cancel() else navigate(event)
            return true
        }
        val i = event.findPointerIndex(penId)
        val ending = up && index == i
        if (i < 0 || (ending && canceledUp) || event.getToolType(i) != penTool) {
            // Never append an eraser-reported point to ink, or start erasing halfway through a contact.
            cancelGesture()
            return true
        }
        if (down || action == MotionEvent.ACTION_MOVE || up) {
            val sweep = eraser
            val redraw = appendSamples(event, i, sweep) ?: run { cancelGesture(); return true }
            if (ending) {
                commitEdit { document ->
                    if (sweep != null) sweep.commit() else document.addStroke(live)
                }
                live.clear() // The document now owns any committed samples.
                penId = MotionEvent.INVALID_POINTER_ID
                eraser = null
            }
            if (redraw) invalidate()
        }
        return true
    }

    // Null discards a malformed contact; never commit a partial stroke or bridge an invalid sweep.
    private fun appendSamples(event: MotionEvent, i: Int, sweep: StrokeEraser?): Boolean? {
        var redraw = false
        fun append(x: Float, y: Float, time: Long, pressure: Float): Boolean {
            val wx = camera.worldX(x.toDouble())
            val wy = camera.worldY(y.toDouble())
            if (!wx.isFinite() || !wy.isFinite() || !pressure.isFinite()) return false
            if (sweep == null) {
                live.add(StrokeSample(wx, wy, time, pressure))
                redraw = true
            } else if (sweep.moveTo(wx, wy)) redraw = true
            return true
        }
        for (h in 0 until event.historySize) {
            if (!append(event.getHistoricalX(i, h), event.getHistoricalY(i, h),
                    event.getHistoricalEventTime(h), event.getHistoricalPressure(i, h))) return null
        }
        if (!append(event.getX(i), event.getY(i), event.eventTime, event.getPressure(i))) return null
        return redraw
    }

    private fun navigate(event: MotionEvent) {
        fun pair(a: Int, b: Int) {
            if (event.getToolType(a) != MotionEvent.TOOL_TYPE_FINGER || event.getToolType(b) != MotionEvent.TOOL_TYPE_FINGER) {
                navigation.clearPair()
            } else if (navigation.update(event.getPointerId(a), event.getX(a), event.getY(a),
                    event.getPointerId(b), event.getX(b), event.getY(b))) invalidate()
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                navigation.clearPair()
                if (event.pointerCount == 2) pair(0, 1)
            }
            MotionEvent.ACTION_MOVE -> if (event.pointerCount == 2) pair(0, 1) else navigation.clearPair()
            MotionEvent.ACTION_POINTER_UP -> {
                // A resampled MOVE can overshoot. Settle the active pair at the real lift positions.
                if (event.pointerCount == 2) pair(0, 1)
                navigation.clearPair()
                if (event.pointerCount == 3) {
                    val lifted = event.actionIndex
                    pair(if (lifted == 0) 1 else 0, if (lifted == 2) 1 else 2) // Baseline for the remaining two.
                }
            }
            else -> navigation.clearPair()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val document = document ?: return
        // Stroke bounds already include round caps. Keep one extra *view pixel* for antialiasing.
        val left = camera.worldX(-1.0)
        val top = camera.worldY(-1.0)
        val right = camera.worldX(width + 1.0)
        val bottom = camera.worldY(height + 1.0)
        for (i in 0 until document.strokeCount) {
            val stroke = document[i]
            if (!stroke.inkBounds.intersects(left, top, right, bottom)) continue
            if (eraser?.hides(stroke) != true) drawInk(canvas, stroke.samples)
        }
        drawInk(canvas, live)
    }

    private fun drawInk(canvas: Canvas, samples: List<StrokeSample>) {
        fun x(p: StrokeSample) = camera.viewX(p.x)
        fun y(p: StrokeSample) = camera.viewY(p.y)
        BasicPen.replay(samples, dot = { p, width ->
            canvas.drawCircle(x(p), y(p), camera.viewLength(width * 0.5), pen)
        }, segment = { a, b, width ->
            pen.strokeWidth = camera.viewLength(width.toDouble())
            canvas.drawLine(x(a), y(a), x(b), y(b), pen)
        })
    }
}
