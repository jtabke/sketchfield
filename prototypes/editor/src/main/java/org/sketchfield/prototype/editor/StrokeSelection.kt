package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.geometry.LassoSelection
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

/** Freehand lasso selection with static E Ink frame, drag move, corner scale, and top rotation handle. */
internal class StrokeSelection(
    private val view: View,
    private val camera: Viewport,
    private val redraw: () -> Unit,
) {
    var enabled = false
        private set
    var redrawDamage: ((InkBounds) -> Unit)? = null
    var firmwareLassoActive: () -> Boolean = { false }
    var onSelectionChanged: (() -> Unit)? = null
    private val selectedIds = LinkedHashSet<Long>()
    val selected: Set<Long> get() = selectedIds
    val hasSelection: Boolean get() = selectedIds.isNotEmpty()
    val isDrawingLasso: Boolean get() = lasso.isNotEmpty()

    private enum class DragMode { MOVE, SCALE, ROTATE }
    private val lasso = ArrayList<StrokeSample>()
    private var lassoPointerId = MotionEvent.INVALID_POINTER_ID
    private data class Drag(val x0: Double, val y0: Double, val bounds: InkBounds, val mode: DragMode)
    private var drag: Drag? = null
    private var dragPointerId = MotionEvent.INVALID_POINTER_ID
    private var dx = 0.0
    private var dy = 0.0
    private var scale = 1.0
    private var angleRad = 0.0
    private val density get() = view.resources.displayMetrics.density
    private val lassoPath = Path()
    private val lassoPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lastDashDensity = 0f

    fun setEnabled(enabled: Boolean) {
        if (this.enabled == enabled && selectedIds.isEmpty() && lasso.isEmpty() && drag == null) return
        val hadSelection = selectedIds.isNotEmpty()
        this.enabled = enabled
        selectedIds.clear()
        lasso.clear()
        lassoPointerId = MotionEvent.INVALID_POINTER_ID
        drag = null
        dragPointerId = MotionEvent.INVALID_POINTER_ID
        resetTransform()
        if (hadSelection) onSelectionChanged?.invoke()
        redraw()
    }

    fun setSelection(ids: Collection<Long>) {
        selectedIds.clear()
        selectedIds.addAll(ids)
        lasso.clear()
        lassoPointerId = MotionEvent.INVALID_POINTER_ID
        drag = null
        dragPointerId = MotionEvent.INVALID_POINTER_ID
        resetTransform()
        onSelectionChanged?.invoke()
        redraw()
    }

    fun clearSelection() {
        if (selectedIds.isEmpty() && lasso.isEmpty() && drag == null) return
        val hadSelection = selectedIds.isNotEmpty()
        selectedIds.clear()
        lasso.clear()
        lassoPointerId = MotionEvent.INVALID_POINTER_ID
        drag = null
        dragPointerId = MotionEvent.INVALID_POINTER_ID
        resetTransform()
        if (hadSelection) onSelectionChanged?.invoke()
        redraw()
    }

    fun cancelDrag() {
        val active = lasso.isNotEmpty() || drag != null
        lasso.clear()
        lassoPointerId = MotionEvent.INVALID_POINTER_ID
        drag = null
        dragPointerId = MotionEvent.INVALID_POINTER_ID
        resetTransform()
        if (active) redraw()
    }

    private fun resetTransform() {
        dx = 0.0; dy = 0.0; scale = 1.0; angleRad = 0.0
    }

    private fun pivotOf(d: Drag): Pair<Double, Double> = when (d.mode) {
        DragMode.ROTATE -> ((d.bounds.left + d.bounds.right) * 0.5) to ((d.bounds.top + d.bounds.bottom) * 0.5)
        DragMode.SCALE -> d.bounds.left to d.bounds.top
        DragMode.MOVE -> 0.0 to 0.0
    }

    /** Returns transformed stroke during an active drag/scale/rotate preview, or the original stroke. */
    fun preview(stroke: Stroke): Stroke {
        val current = drag ?: return stroke
        if (stroke.id !in selectedIds) return stroke
        val (px, py) = pivotOf(current)
        return LassoSelection.transform(stroke, dx, dy, px, py, scale, angleRad) ?: stroke
    }

    fun activeStrokes(doc: StrokeDocument): List<Stroke> {
        if (!enabled || selectedIds.isEmpty() || !doc.canEditActive) return emptyList()
        val layer = doc.activeLayerId
        val out = ArrayList<Stroke>(selectedIds.size)
        for (i in 0 until doc.strokeCount) {
            val s = doc[i]
            if (s.id in selectedIds && s.layerId == layer) out.add(s)
        }
        return out
    }

    /** Screen coordinates of the rotation handle stem above top-center of [bounds]. */
    private fun rotateHandleScreen(bounds: InkBounds): Pair<Float, Float> {
        val midX = (bounds.left + bounds.right) * 0.5
        val topX = camera.viewX(midX, bounds.top)
        val topY = camera.viewY(bounds.top, midX)
        val stem = 26f * density
        // "Up" in selection frame is rotated by camera.angle: (sin(a), -cos(a)).
        val hx = topX + (stem * sin(camera.angle)).toFloat()
        val hy = topY - (stem * cos(camera.angle)).toFloat()
        return hx to hy
    }

    /** True when a stylus contact at [pointerIndex] starts a freehand lasso loop rather than dragging handles. */
    fun willStartLasso(event: MotionEvent, pointerIndex: Int, doc: StrokeDocument): Boolean {
        if (!enabled || !doc.canEditActive) return false
        if (pointerIndex !in 0 until event.pointerCount ||
            event.getToolType(pointerIndex) != MotionEvent.TOOL_TYPE_STYLUS) return false
        val px = event.getX(pointerIndex).toDouble()
        val py = event.getY(pointerIndex).toDouble()
        val wx = camera.worldX(px, py)
        val wy = camera.worldY(py, px)
        if (!wx.isFinite() || !wy.isFinite()) return false
        val bounds = LassoSelection.boundsOf(activeStrokes(doc)) ?: return true
        val (rx, ry) = rotateHandleScreen(bounds)
        if (hypot(px - rx, py - ry) <= 24 * density) return false
        val handleDist = hypot(px - camera.viewX(bounds.right, bounds.bottom),
            py - camera.viewY(bounds.bottom, bounds.right))
        if (handleDist <= 24 * density) return false
        return !(wx in bounds.left..bounds.right && wy in bounds.top..bounds.bottom)
    }

    fun touch(
        event: MotionEvent,
        doc: StrokeDocument,
        commitTransform: (ids: Set<Long>, dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double, angleRad: Double) -> Unit,
    ) {
        val action = event.actionMasked
        val actionIndex = event.actionIndex
        if (action == MotionEvent.ACTION_CANCEL) {
            cancelDrag()
            return
        }
        val canceledPointer = Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        if (down && lassoPointerId == MotionEvent.INVALID_POINTER_ID && drag == null) {
            val tool = event.getToolType(actionIndex)
            if (tool != MotionEvent.TOOL_TYPE_STYLUS &&
                !(action == MotionEvent.ACTION_DOWN && tool == MotionEvent.TOOL_TYPE_FINGER)) {
                return
            }
            val px = event.getX(actionIndex).toDouble()
            val py = event.getY(actionIndex).toDouble()
            val wx = camera.worldX(px, py)
            val wy = camera.worldY(py, px)
            if (!wx.isFinite() || !wy.isFinite()) {
                cancelDrag()
                return
            }
            lasso.clear()
            drag = null
            resetTransform()
            val currentStrokes = activeStrokes(doc)
            val bounds = LassoSelection.boundsOf(currentStrokes)
            if (bounds != null) {
                val (rx, ry) = rotateHandleScreen(bounds)
                if (hypot(px - rx, py - ry) <= 24 * density) {
                    drag = Drag(wx, wy, bounds, DragMode.ROTATE)
                    dragPointerId = event.getPointerId(actionIndex)
                    redraw()
                    return
                }
                val handleDist = hypot(px - camera.viewX(bounds.right, bounds.bottom),
                    py - camera.viewY(bounds.bottom, bounds.right))
                if (handleDist <= 24 * density) {
                    drag = Drag(wx, wy, bounds, DragMode.SCALE)
                    dragPointerId = event.getPointerId(actionIndex)
                    redraw()
                    return
                }
                if (wx in bounds.left..bounds.right && wy in bounds.top..bounds.bottom) {
                    drag = Drag(wx, wy, bounds, DragMode.MOVE)
                    dragPointerId = event.getPointerId(actionIndex)
                    redraw()
                    return
                }
            }
            if (tool == MotionEvent.TOOL_TYPE_STYLUS) {
                val hadSelection = selectedIds.isNotEmpty()
                selectedIds.clear()
                lassoPointerId = event.getPointerId(actionIndex)
                lasso.add(StrokeSample(wx, wy, event.eventTime, 0.5f))
                if (hadSelection) onSelectionChanged?.invoke()
                if (!firmwareLassoActive() || hadSelection) redraw()
            } else if (selectedIds.isNotEmpty()) {
                selectedIds.clear()
                onSelectionChanged?.invoke()
                redraw()
            }
            return
        }

        val activeDrag = drag
        if (activeDrag != null) {
            val idx = event.findPointerIndex(dragPointerId)
            if (idx < 0) { cancelDrag(); return }
            val ending = action == MotionEvent.ACTION_UP || (action == MotionEvent.ACTION_POINTER_UP && actionIndex == idx)
            if (ending && canceledPointer) { cancelDrag(); return }
            if (!ending && action != MotionEvent.ACTION_MOVE) return
            val wx = camera.worldX(event.getX(idx).toDouble(), event.getY(idx).toDouble())
            val wy = camera.worldY(event.getY(idx).toDouble(), event.getX(idx).toDouble())
            if (!wx.isFinite() || !wy.isFinite()) { cancelDrag(); return }
            when (activeDrag.mode) {
                DragMode.ROTATE -> {
                    val (cx, cy) = pivotOf(activeDrag)
                    val startAngle = atan2(activeDrag.y0 - cy, activeDrag.x0 - cx)
                    val curAngle = atan2(wy - cy, wx - cx)
                    angleRad = curAngle - startAngle
                    dx = 0.0; dy = 0.0; scale = 1.0
                }
                DragMode.SCALE -> {
                    val deltaX = wx - activeDrag.x0
                    val deltaY = wy - activeDrag.y0
                    val w = (activeDrag.bounds.right - activeDrag.bounds.left).coerceAtLeast(1.0)
                    val h = (activeDrag.bounds.bottom - activeDrag.bounds.top).coerceAtLeast(1.0)
                    val diag = hypot(w, h)
                    val proj = (deltaX * (w / diag) + deltaY * (h / diag)) / diag
                    scale = (1.0 + proj).coerceIn(0.15, 8.0)
                    dx = 0.0; dy = 0.0; angleRad = 0.0
                }
                DragMode.MOVE -> {
                    dx = wx - activeDrag.x0
                    dy = wy - activeDrag.y0
                    scale = 1.0; angleRad = 0.0
                }
            }
            if (ending) {
                val commitIds = selectedIds.toSet()
                val (pivotX, pivotY) = pivotOf(activeDrag)
                val finalDx = dx; val finalDy = dy; val finalScale = scale; val finalAngle = angleRad
                drag = null
                dragPointerId = MotionEvent.INVALID_POINTER_ID
                resetTransform()
                if (finalDx != 0.0 || finalDy != 0.0 || finalScale != 1.0 || finalAngle != 0.0) {
                    commitTransform(commitIds, finalDx, finalDy, pivotX, pivotY, finalScale, finalAngle)
                }
            }
            redraw()
            return
        }

        if (lassoPointerId != MotionEvent.INVALID_POINTER_ID && lasso.isNotEmpty()) {
            val idx = event.findPointerIndex(lassoPointerId)
            if (idx < 0) { cancelDrag(); return }
            val ending = action == MotionEvent.ACTION_UP || (action == MotionEvent.ACTION_POINTER_UP && actionIndex == idx)
            if (ending && canceledPointer) { cancelDrag(); return }
            if (!ending && action != MotionEvent.ACTION_MOVE) return
            val wx = camera.worldX(event.getX(idx).toDouble(), event.getY(idx).toDouble())
            val wy = camera.worldY(event.getY(idx).toDouble(), event.getX(idx).toDouble())
            if (!wx.isFinite() || !wy.isFinite()) { cancelDrag(); return }
            val start = lasso.size
            for (h in 0 until event.historySize) {
                val hx = camera.worldX(event.getHistoricalX(idx, h).toDouble(), event.getHistoricalY(idx, h).toDouble())
                val hy = camera.worldY(event.getHistoricalY(idx, h).toDouble(), event.getHistoricalX(idx, h).toDouble())
                if (hx.isFinite() && hy.isFinite()) lasso.add(StrokeSample(hx, hy, event.getHistoricalEventTime(h), 0.5f))
            }
            lasso.add(StrokeSample(wx, wy, event.eventTime, 0.5f))
            if (ending) {
                val hits = LassoSelection.select(doc, lasso, camera.worldLength(10.0))
                selectedIds.clear()
                selectedIds.addAll(hits)
                lasso.clear()
                lassoPointerId = MotionEvent.INVALID_POINTER_ID
                onSelectionChanged?.invoke()
                redraw()
            } else if (!firmwareLassoActive()) {
                val repair = redrawDamage
                if (repair != null) {
                    repair(BasicPen.bounds(lasso.subList(maxOf(0, start - 1), lasso.size), PenSize.THICK))
                } else redraw()
            }
        }
    }

    fun draw(canvas: Canvas, doc: StrokeDocument) {
        if (!enabled) return
        val d = density
        if (lastDashDensity != d) {
            lassoPaint.strokeWidth = 2f * d
            lassoPaint.pathEffect = DashPathEffect(floatArrayOf(6f * d, 4f * d), 0f)
            lastDashDensity = d
        }
        if (lasso.size >= 2) {
            lassoPath.rewind()
            lassoPath.moveTo(camera.viewX(lasso[0].x, lasso[0].y), camera.viewY(lasso[0].y, lasso[0].x))
            for (i in 1 until lasso.size) {
                lassoPath.lineTo(camera.viewX(lasso[i].x, lasso[i].y), camera.viewY(lasso[i].y, lasso[i].x))
            }
            canvas.drawPath(lassoPath, lassoPaint)
            return
        }
        val currentStrokes = activeStrokes(doc)
        if (currentStrokes.isEmpty()) {
            selectedIds.clear()
            return
        }
        val baseBounds = LassoSelection.boundsOf(currentStrokes) ?: return
        val activeDrag = drag
        val l = if (activeDrag != null && activeDrag.mode != DragMode.ROTATE)
            activeDrag.bounds.left + (baseBounds.left - activeDrag.bounds.left) * scale + dx else baseBounds.left
        val t = if (activeDrag != null && activeDrag.mode != DragMode.ROTATE)
            activeDrag.bounds.top + (baseBounds.top - activeDrag.bounds.top) * scale + dy else baseBounds.top
        val r = if (activeDrag != null && activeDrag.mode != DragMode.ROTATE)
            activeDrag.bounds.left + (baseBounds.right - activeDrag.bounds.left) * scale + dx else baseBounds.right
        val b = if (activeDrag != null && activeDrag.mode != DragMode.ROTATE)
            activeDrag.bounds.top + (baseBounds.bottom - activeDrag.bounds.top) * scale + dy else baseBounds.bottom
        val saved = canvas.save()
        if (activeDrag?.mode == DragMode.ROTATE && angleRad != 0.0) {
            val (cx, cy) = pivotOf(activeDrag)
            canvas.rotate(Math.toDegrees(angleRad).toFloat(), camera.viewX(cx, cy), camera.viewY(cy, cx))
        }
        canvas.translate(camera.viewX(l, t), camera.viewY(t, l))
        canvas.rotate(Math.toDegrees(camera.angle).toFloat())
        val w = camera.viewLength(r - l)
        val h = camera.viewLength(b - t)
        val stem = 26f * d
        // Selection box + top rotation handle stem.
        framePaint.style = Paint.Style.STROKE
        framePaint.color = Color.WHITE
        framePaint.strokeWidth = 4f * d
        canvas.drawRect(0f, 0f, w, h, framePaint)
        canvas.drawLine(w * 0.5f, 0f, w * 0.5f, -stem, framePaint)
        framePaint.color = Color.BLACK
        framePaint.strokeWidth = 2f * d
        canvas.drawRect(0f, 0f, w, h, framePaint)
        canvas.drawLine(w * 0.5f, 0f, w * 0.5f, -stem, framePaint)
        // Corner scale handle (bottom-right) and top rotation handle.
        framePaint.style = Paint.Style.FILL
        canvas.drawCircle(w, h, 9f * d, framePaint)
        canvas.drawCircle(w * 0.5f, -stem, 9f * d, framePaint)
        framePaint.color = Color.WHITE
        canvas.drawCircle(w, h, 6f * d, framePaint)
        canvas.drawCircle(w * 0.5f, -stem, 6f * d, framePaint)
        canvas.restoreToCount(saved)
    }
}
