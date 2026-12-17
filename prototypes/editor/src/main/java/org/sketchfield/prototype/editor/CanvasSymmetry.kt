package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import org.sketchfield.core.canvas.SymmetryGuide
import org.sketchfield.core.canvas.Viewport

/** Monochrome E Ink Symmetry / Mirror axis overlay with draggable center pill and 1-tap × close pill. */
internal class CanvasSymmetry(private val camera: Viewport) {
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF171717.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.2f
        pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
    }
    private val pillFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF171717.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF171717.toInt()
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        textSize = 22f
    }
    private val closeLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF171717.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
    }

    /** Screen coordinates of the draggable center handle pill along the axis. */
    fun handleCenter(guide: SymmetryGuide, viewW: Int, viewH: Int): Pair<Float, Float> {
        val midWorldX = camera.worldX(viewW * 0.5, viewH * 0.5)
        val midWorldY = camera.worldY(viewH * 0.5, viewW * 0.5)
        return when (guide.mode) {
            SymmetryGuide.Mode.VERTICAL -> {
                val sx = camera.viewX(guide.axisWorld, midWorldY)
                val sy = camera.viewY(midWorldY, guide.axisWorld)
                sx.coerceIn(48f, (viewW - 48f).coerceAtLeast(48f)) to sy.coerceIn(72f, (viewH - 72f).coerceAtLeast(72f))
            }
            SymmetryGuide.Mode.HORIZONTAL -> {
                val sx = camera.viewX(midWorldX, guide.axisWorld)
                val sy = camera.viewY(guide.axisWorld, midWorldX)
                sx.coerceIn(72f, (viewW - 72f).coerceAtLeast(72f)) to sy.coerceIn(48f, (viewH - 48f).coerceAtLeast(48f))
            }
            SymmetryGuide.Mode.OFF -> 0f to 0f
        }
    }

    /** Screen coordinates of the 1-tap `×` close button beside the drag handle. */
    fun closeCenter(guide: SymmetryGuide, viewW: Int, viewH: Int): Pair<Float, Float> {
        val (hx, hy) = handleCenter(guide, viewW, viewH)
        return when (guide.mode) {
            SymmetryGuide.Mode.VERTICAL -> hx to (hy + CLOSE_OFFSET_PX).coerceAtMost((viewH - 36f).coerceAtLeast(36f))
            SymmetryGuide.Mode.HORIZONTAL -> (hx + CLOSE_OFFSET_PX).coerceAtMost((viewW - 36f).coerceAtLeast(36f)) to hy
            SymmetryGuide.Mode.OFF -> 0f to 0f
        }
    }

    fun draw(canvas: Canvas, guide: SymmetryGuide, viewW: Int, viewH: Int) {
        if (!guide.active || viewW <= 0 || viewH <= 0) return
        val bounds = camera.worldBounds(0.0, 0.0, viewW.toDouble(), viewH.toDouble())
        when (guide.mode) {
            SymmetryGuide.Mode.VERTICAL -> {
                val x = guide.axisWorld
                val x0 = camera.viewX(x, bounds.top)
                val y0 = camera.viewY(bounds.top, x)
                val x1 = camera.viewX(x, bounds.bottom)
                val y1 = camera.viewY(bounds.bottom, x)
                canvas.drawLine(x0, y0, x1, y1, axisPaint)
            }
            SymmetryGuide.Mode.HORIZONTAL -> {
                val y = guide.axisWorld
                val x0 = camera.viewX(bounds.left, y)
                val y0 = camera.viewY(y, bounds.left)
                val x1 = camera.viewX(bounds.right, y)
                val y1 = camera.viewY(y, bounds.right)
                canvas.drawLine(x0, y0, x1, y1, axisPaint)
            }
            SymmetryGuide.Mode.OFF -> return
        }

        // Draggable handle pill (`⇄` or `⇅`)
        val (hx, hy) = handleCenter(guide, viewW, viewH)
        canvas.drawCircle(hx, hy, HANDLE_RADIUS_PX, pillFill)
        canvas.drawCircle(hx, hy, HANDLE_RADIUS_PX, pillStroke)
        val glyph = if (guide.mode == SymmetryGuide.Mode.VERTICAL) "⇄" else "⇅"
        val ty = hy - (labelPaint.descent() + labelPaint.ascent()) * 0.5f
        canvas.drawText(glyph, hx, ty, labelPaint)

        // 1-tap `×` close badge right beside the handle
        val (cx, cy) = closeCenter(guide, viewW, viewH)
        canvas.drawCircle(cx, cy, CLOSE_RADIUS_PX, pillFill)
        canvas.drawCircle(cx, cy, CLOSE_RADIUS_PX, pillStroke)
        val arm = CLOSE_RADIUS_PX * 0.38f
        canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, closeLinePaint)
        canvas.drawLine(cx + arm, cy - arm, cx - arm, cy + arm, closeLinePaint)
    }

    companion object {
        const val HANDLE_RADIUS_PX = 21f
        const val CLOSE_RADIUS_PX = 18f
        const val CLOSE_OFFSET_PX = 52f
    }
}
