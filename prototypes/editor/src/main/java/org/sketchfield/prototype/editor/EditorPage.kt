package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.os.Build
import android.view.MotionEvent
import android.view.View
import org.sketchfield.core.canvas.TwoFingerNavigation
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.StrokeSample

/** The same page, input rules and bounds-culled replay on either kind of Android sheet. */
internal class EditorPage(private val view: View, val redraw: () -> Unit) {
    val camera = Viewport()
    private val navigation = TwoFingerNavigation(camera)
    var document: StrokeDocument? = null
        private set
    private var eraser: StrokeEraser? = null // Only during an eraser contact, at its frozen scale.
    var eraseWithNib = false // Editor choice for the next contact, not part of the document.
    var commitEdit: ((StrokeDocument) -> Unit) -> Unit = {}
    var redrawDamage: ((InkBounds) -> Unit)? = null

    private fun repaint(bounds: InkBounds) = redrawDamage?.invoke(bounds) ?: redraw()

    fun redrawEdit(before: Long?) {
        val doc = document ?: return
        if (doc.revision != before) doc.lastEditBounds?.let(::repaint) ?: redraw()
    }

    fun display(document: StrokeDocument?) {
        if (this.document === document) return
        cancelGesture()
        this.document = document
        redraw()
    }

    var front: LiveStrokeSurface? = null
    private val pen = CanvasPen(camera)
    private val live = ArrayList<StrokeSample>()
    private var penId = MotionEvent.INVALID_POINTER_ID
    private var penTool = MotionEvent.TOOL_TYPE_UNKNOWN
    val hasPenContact get() = penId != MotionEvent.INVALID_POINTER_ID

    private val hasSheetArea get() = view.isLaidOut && view.width > 0 && view.height > 0

    fun captureView(): ViewPng.Region? {
        if (!hasSheetArea) return null
        return ViewPng.Region(view.width, view.height, camera.worldX(0.0), camera.worldY(0.0), camera.scale)
    }

    fun captureCenter(): Viewport.Center? = if (hasSheetArea) camera.center(view.width, view.height) else null

    // Call before displaying the named document. False means first layout is still needed;
    // an invalid center, like a missing one, leaves the default camera in place.
    fun restoreCenter(center: Viewport.Center): Boolean {
        if (!hasSheetArea) return false
        camera.restoreCenter(center, view.width, view.height)
        return true
    }

    fun overview() {
        // A toolbar accessibility action can arrive even while the sheet owns the pointer stream.
        if (penId != MotionEvent.INVALID_POINTER_ID) return
        val ink = document?.inkBounds()
        if (camera.fitInk(ink, view.paddingLeft, view.paddingTop, view.width - view.paddingRight, view.height - view.paddingBottom)) {
            navigation.cancel() // Do not bridge a resting pair's old centroid across this camera change.
            redraw()
        }
    }

    fun cancelGesture() {
        front?.finish()
        val inkDraft = live.isNotEmpty()
        val preview = eraser?.previewBounds
        live.clear()
        eraser = null // Dropping the pending sweep restores its preview; nothing was committed.
        penId = MotionEvent.INVALID_POINTER_ID
        navigation.cancel()
        if (inkDraft) redraw() else preview?.let(::repaint)
    }

    fun touch(event: MotionEvent): Boolean {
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
                if (event.getX(index) >= 0 && event.getX(index) < view.width &&
                    event.getY(index) >= 0 && event.getY(index) < view.height) {
                    penId = event.getPointerId(index)
                    penTool = tool
                    // Latch mode and convert the 8-view-pixel eraser radius once at contact.
                    if (eraseWithNib || tool == MotionEvent.TOOL_TYPE_ERASER ||
                        event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0) {
                        eraser = StrokeEraser(doc, camera.worldLength(8.0))
                    } else if (front != null) {
                        view.requestUnbufferedDispatch(event)
                        front?.begin()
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
            val start = live.size
            val changed = appendSamples(event, i, sweep) ?: run { cancelGesture(); return true }
            if (ending) {
                val before = doc.revision
                val preview = sweep?.previewBounds
                commitEdit { document ->
                    if (sweep != null) sweep.commit() else document.addStroke(live)
                }
                // The UP batch belongs to the same final frame that removes the Android overlay.
                front?.finish()
                live.clear()
                penId = MotionEvent.INVALID_POINTER_ID
                eraser = null
                if (doc.revision != before) redrawEdit(before)
                else if (sweep != null) preview?.let(::repaint)
                else if (changed) redraw()
            } else if (front?.active == true) {
                front?.append(camera, live, start)
            } else if (sweep != null) sweep.takeDamage()?.let(::repaint)
            else if (changed) redraw()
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
                    event.getPointerId(b), event.getX(b), event.getY(b))) redraw()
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

    fun draw(canvas: Canvas, showDraft: Boolean = true) {
        val document = document ?: return
        // SurfaceHolder may expand the requested damage; redraw its actual clip in painter order.
        val clip = canvas.clipBounds
        val left = camera.worldX(clip.left - 1.0)
        val top = camera.worldY(clip.top - 1.0)
        val right = camera.worldX(clip.right + 1.0)
        val bottom = camera.worldY(clip.bottom + 1.0)
        for (stroke in document.strokesIn(left, top, right, bottom)) {
            if (eraser?.hides(stroke) != true) pen.draw(canvas, stroke.samples)
        }
        if (showDraft) pen.draw(canvas, live)
    }
}
