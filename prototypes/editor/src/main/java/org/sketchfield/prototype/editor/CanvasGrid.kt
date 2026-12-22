package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.PaperTone
import org.sketchfield.core.canvas.Viewport

/**
 * Crisp E Ink world-space paper guide renderer. Batches primitives into reusable FloatArrays
 * so rendering stays under a fraction of a millisecond even on software surfaces.
 */
internal class CanvasGrid(private val camera: Viewport) {
    private val linePaint = Paint().apply {
        color = LINE_COLOR
        strokeWidth = 1f
        style = Paint.Style.STROKE
        isAntiAlias = false
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DOT_COLOR
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.FILL
    }
    private val clip = Rect()
    private var buffer = FloatArray(1024)

    fun draw(canvas: Canvas, grid: PaperGrid, tone: PaperTone = PaperTone.WHITE) {
        if (grid == PaperGrid.NONE) return
        if (!canvas.getClipBounds(clip) || clip.isEmpty) return
        linePaint.color = tone.gridLineArgb
        dotPaint.color = tone.gridDotArgb
        val bounds = camera.worldBounds(clip.left - 2.0, clip.top - 2.0, clip.right + 2.0, clip.bottom + 2.0)
        val spacing = PaperGrid.effectiveSpacing(camera.scale)
        when (grid) {
            PaperGrid.NONE -> Unit
            PaperGrid.LINED -> drawHorizontal(canvas, bounds.left, bounds.top, bounds.right, bounds.bottom, spacing)
            PaperGrid.SQUARE -> {
                drawHorizontal(canvas, bounds.left, bounds.top, bounds.right, bounds.bottom, spacing)
                drawVertical(canvas, bounds.left, bounds.top, bounds.right, bounds.bottom, spacing)
            }
            PaperGrid.DOTS -> drawDots(canvas, bounds.left, bounds.top, bounds.right, bounds.bottom, spacing)
            PaperGrid.ISOMETRIC -> drawIsometric(canvas, bounds.left, bounds.top, bounds.right, bounds.bottom, spacing)
        }
    }

    private fun ensureCapacity(needed: Int) {
        if (buffer.size < needed) buffer = FloatArray(maxOf(needed, buffer.size * 2))
    }

    private fun drawHorizontal(canvas: Canvas, l: Double, t: Double, r: Double, b: Double, step: Double) {
        val rows = PaperGrid.indexRange(t, b, step) ?: return
        val count = (rows.last - rows.first + 1).toInt()
        if (count <= 0) return
        ensureCapacity(count * 4)
        var offset = 0
        for (row in rows) {
            val y = row * step
            buffer[offset] = camera.viewX(l, y)
            buffer[offset + 1] = camera.viewY(y, l)
            buffer[offset + 2] = camera.viewX(r, y)
            buffer[offset + 3] = camera.viewY(y, r)
            offset += 4
        }
        canvas.drawLines(buffer, 0, offset, linePaint)
    }

    private fun drawVertical(canvas: Canvas, l: Double, t: Double, r: Double, b: Double, step: Double) {
        val cols = PaperGrid.indexRange(l, r, step) ?: return
        val count = (cols.last - cols.first + 1).toInt()
        if (count <= 0) return
        ensureCapacity(count * 4)
        var offset = 0
        for (col in cols) {
            val x = col * step
            buffer[offset] = camera.viewX(x, t)
            buffer[offset + 1] = camera.viewY(t, x)
            buffer[offset + 2] = camera.viewX(x, b)
            buffer[offset + 3] = camera.viewY(b, x)
            offset += 4
        }
        canvas.drawLines(buffer, 0, offset, linePaint)
    }

    private fun drawDots(canvas: Canvas, l: Double, t: Double, r: Double, b: Double, step: Double) {
        val cols = PaperGrid.indexRange(l, r, step) ?: return
        val rows = PaperGrid.indexRange(t, b, step) ?: return
        val total = (cols.last - cols.first + 1) * (rows.last - rows.first + 1)
        if (total <= 0 || total > MAX_DOTS) return
        ensureCapacity((total * 2).toInt())
        var offset = 0
        for (row in rows) {
            val y = row * step
            for (col in cols) {
                val x = col * step
                buffer[offset] = camera.viewX(x, y)
                buffer[offset + 1] = camera.viewY(y, x)
                offset += 2
            }
        }
        dotPaint.strokeWidth = (2.2f * camera.scale.toFloat().coerceIn(0.8f, 1.6f))
        canvas.drawPoints(buffer, 0, offset, dotPaint)
    }

    private fun drawIsometric(canvas: Canvas, l: Double, t: Double, r: Double, b: Double, step: Double) {
        // Three families: horizontal (y = k * h) plus +/- 60 degree diagonals (y +/- sqrt(3)*x = 2*k*h).
        val h = step * PaperGrid.SQRT3 * 0.5
        drawHorizontal(canvas, l, t, r, b, h)
        val diagStep = 2.0 * h
        val s3 = PaperGrid.SQRT3
        drawDiagonals(canvas, l, t, r, b, diagStep, +s3)
        drawDiagonals(canvas, l, t, r, b, diagStep, -s3)
    }

    private fun drawDiagonals(canvas: Canvas, l: Double, t: Double, r: Double, b: Double, step: Double, slope: Double) {
        // Lines y - slope * x = c, where c = k * step.
        val c0 = t - slope * l; val c1 = t - slope * r
        val c2 = b - slope * l; val c3 = b - slope * r
        val cMin = minOf(minOf(c0, c1), minOf(c2, c3))
        val cMax = maxOf(maxOf(c0, c1), maxOf(c2, c3))
        val range = PaperGrid.indexRange(cMin, cMax, step) ?: return
        val count = (range.last - range.first + 1).toInt()
        if (count <= 0) return
        ensureCapacity(count * 4)
        var offset = 0
        for (k in range) {
            val c = k * step
            // Clip y = slope * x + c to [l, r] x [t, b].
            val xAtT = (t - c) / slope
            val xAtB = (b - c) / slope
            val x0 = maxOf(l, minOf(xAtT, xAtB))
            val x1 = minOf(r, maxOf(xAtT, xAtB))
            if (x1 <= x0) continue
            val y0 = slope * x0 + c
            val y1 = slope * x1 + c
            buffer[offset] = camera.viewX(x0, y0)
            buffer[offset + 1] = camera.viewY(y0, x0)
            buffer[offset + 2] = camera.viewX(x1, y1)
            buffer[offset + 3] = camera.viewY(y1, x1)
            offset += 4
        }
        if (offset > 0) canvas.drawLines(buffer, 0, offset, linePaint)
    }

    private companion object {
        const val LINE_COLOR = 0xFFB8B8B8.toInt()
        const val DOT_COLOR = 0xFF8C8C8C.toInt()
        const val MAX_DOTS = 16_384L
    }
}
