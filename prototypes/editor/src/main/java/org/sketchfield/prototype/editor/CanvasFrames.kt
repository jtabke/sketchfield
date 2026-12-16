package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import org.sketchfield.core.canvas.PageFrame
import org.sketchfield.core.canvas.Viewport

/** Draws non-printing page frame guides (dashed border + page badge) on the infinite canvas. */
internal class CanvasFrames(private val camera: Viewport) {
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(0x55, 0x55, 0x55)
        strokeWidth = 2f
        pathEffect = DashPathEffect(floatArrayOf(14f, 9f), 0f)
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val badgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(0x44, 0x44, 0x44)
        strokeWidth = 1.5f
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0x22, 0x22, 0x22)
        textSize = 24f
    }
    private val path = Path()
    private val pill = RectF()

    fun draw(canvas: Canvas, frames: List<PageFrame>, density: Float) {
        if (frames.isEmpty()) return
        borderPaint.strokeWidth = (1.25f * density).coerceAtLeast(1.5f)
        badgeStrokePaint.strokeWidth = (1f * density).coerceAtLeast(1f)
        badgeTextPaint.textSize = 11f * density
        val padH = 7f * density
        val pillH = 22f * density
        val radius = 6f * density
        val fm = badgeTextPaint.fontMetrics

        for (i in frames.indices) {
            val f = frames[i]
            val x0 = camera.viewX(f.left, f.top); val y0 = camera.viewY(f.top, f.left)
            val x1 = camera.viewX(f.right, f.top); val y1 = camera.viewY(f.top, f.right)
            val x2 = camera.viewX(f.right, f.bottom); val y2 = camera.viewY(f.bottom, f.right)
            val x3 = camera.viewX(f.left, f.bottom); val y3 = camera.viewY(f.bottom, f.left)
            path.rewind()
            path.moveTo(x0, y0)
            path.lineTo(x1, y1)
            path.lineTo(x2, y2)
            path.lineTo(x3, y3)
            path.close()
            canvas.drawPath(path, borderPaint)

            val label = "${i + 1} · ${f.title}"
            val textW = badgeTextPaint.measureText(label)
            val pillW = textW + padH * 2f
            val bx = x0
            val by = y0 - pillH - 4f * density
            pill.set(bx, by, bx + pillW, by + pillH)
            canvas.drawRoundRect(pill, radius, radius, badgeBgPaint)
            canvas.drawRoundRect(pill, radius, radius, badgeStrokePaint)
            val baseline = pill.centerY() - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(label, pill.left + padH, baseline, badgeTextPaint)
        }
    }
}
