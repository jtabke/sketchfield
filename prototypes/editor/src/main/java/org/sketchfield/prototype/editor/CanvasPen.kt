package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

internal const val HIGHLIGHTER_ALPHA = 80
internal fun pencilAlpha(pressure: Float) = 36 + (169 * pressure.coerceIn(0f, 1f)).roundToInt()

/** Sheet-local preview, final replay and export share these brush rules. */
internal class CanvasPen(private val camera: Viewport) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.BLACK
        strokeCap = Paint.Cap.ROUND
    }
    private val replace = PorterDuffXfermode(PorterDuff.Mode.SRC)
    private var activeColor = InkColor.BLACK

    fun draw(canvas: Canvas, stroke: Stroke) =
        draw(canvas, stroke.samples, stroke.size, stroke.breaks, stroke.style, stroke.color, stroke.inkBounds)

    fun draw(canvas: Canvas, samples: List<StrokeSample>, size: PenSize, breaks: Set<Int> = emptySet(),
        style: InkStyle = InkStyle.PEN, color: InkColor = InkColor.BLACK, bounds: InkBounds? = null) {
        if (samples.isEmpty()) return
        // A single highlighter pass is composited once. Joins and self-overlap do not darken it.
        // Pencil varies opacity with pressure, and replaces the previous deposit at sample joins.
        val layer = if (style.isTranslucent) {
            val b = bounds ?: BasicPen.bounds(samples, size, style)
            val x = floatArrayOf(camera.viewX(b.left, b.top), camera.viewX(b.left, b.bottom),
                camera.viewX(b.right, b.top), camera.viewX(b.right, b.bottom))
            val y = floatArrayOf(camera.viewY(b.top, b.left), camera.viewY(b.top, b.right),
                camera.viewY(b.bottom, b.left), camera.viewY(b.bottom, b.right))
            val clip = canvas.clipBounds
            val l = maxOf(clip.left.toFloat(), x.min() - 2f)
            val t = maxOf(clip.top.toFloat(), y.min() - 2f)
            val r = minOf(clip.right.toFloat(), x.max() + 2f)
            val bottom = minOf(clip.bottom.toFloat(), y.max() + 2f)
            if (!(l < r && t < bottom)) return
            canvas.saveLayerAlpha(l, t, r, bottom, if (style == InkStyle.HIGHLIGHTER) HIGHLIGHTER_ALPHA else 255)
        } else null
        try {
            drawMarks(canvas, samples, 0, size, breaks, style, color)
        } finally {
            if (layer != null) canvas.restoreToCount(layer)
        }
    }

    /** Marks already go into a transparent contact buffer, so no additional layer is needed. */
    fun drawDraftDelta(canvas: Canvas, samples: List<StrokeSample>, start: Int, size: PenSize,
        style: InkStyle, color: InkColor) =
        drawMarks(canvas, samples, start, size, emptySet(), style, color)

    private fun drawMarks(canvas: Canvas, samples: List<StrokeSample>, start: Int, size: PenSize,
        breaks: Set<Int>, style: InkStyle, color: InkColor) {
        val pencil = style == InkStyle.PENCIL
        if (activeColor != color) {
            paint.color = 0xff000000.toInt() or color.rgb
            activeColor = color
        }
        if (pencil) paint.xfermode = replace
        fun x(p: StrokeSample) = camera.viewX(p.x, p.y)
        fun y(p: StrokeSample) = camera.viewY(p.y, p.x)
        fun pressure(p: StrokeSample) {
            if (pencil) paint.alpha = pencilAlpha(p.pressure)
        }
        try {
            BasicPen.replay(samples, size, breaks, style, start, dot = { p, width ->
                pressure(p)
                canvas.drawCircle(x(p), y(p), camera.viewLength(width * 0.5), paint)
            }, segment = { a, b, width ->
                pressure(b)
                paint.strokeWidth = camera.viewLength(width.toDouble())
                canvas.drawLine(x(a), y(a), x(b), y(b), paint)
            })
        } finally {
            if (pencil) {
                paint.xfermode = null
                paint.alpha = 255
            }
        }
    }
}
