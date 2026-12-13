package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import kotlin.math.abs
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
internal fun opaqueInkArgb(color: InkColor) = 0xff000000.toInt() or color.rgb

/** Sheet-local preview, final replay and export share these brush rules. */
internal class CanvasPen(private val camera: Viewport) {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.BLACK
        style = Paint.Style.FILL
        strokeCap = Paint.Cap.ROUND
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.BLACK
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val replace = PorterDuffXfermode(PorterDuff.Mode.SRC)
    private val path = Path()
    private val clipRect = Rect()
    private val projected = FloatArray(4)
    private var activeColor = InkColor.BLACK

    fun draw(canvas: Canvas, stroke: Stroke) {
        if (stroke.sampleCount == 0) return
        val layer = if (stroke.style.isTranslucent) {
            beginTranslucentLayer(canvas, stroke.inkBounds, stroke.style) ?: return
        } else null
        try {
            drawStrokeMarks(canvas, stroke, 0, stroke.sampleCount, allowLod = true)
        } finally {
            if (layer != null) canvas.restoreToCount(layer)
        }
    }

    fun draw(canvas: Canvas, samples: List<StrokeSample>, size: PenSize, breaks: Set<Int> = emptySet(),
        style: InkStyle = InkStyle.PEN, color: InkColor = InkColor.BLACK, bounds: InkBounds? = null) {
        if (samples.isEmpty()) return
        // A single highlighter pass is composited once. Joins and self-overlap do not darken it.
        // Pencil varies opacity with pressure, and replaces the previous deposit at sample joins.
        val layer = if (style.isTranslucent) {
            beginTranslucentLayer(canvas, bounds ?: BasicPen.bounds(samples, size, style), style) ?: return
        } else null
        try {
            drawMarks(canvas, samples, 0, samples.size, size, breaks, style, color, allowLod = true)
        } finally {
            if (layer != null) canvas.restoreToCount(layer)
        }
    }

    private fun beginTranslucentLayer(canvas: Canvas, b: InkBounds, style: InkStyle): Int? {
        camera.projectBounds(b, projected)
        if (!canvas.getClipBounds(clipRect)) return null
        val l = maxOf(clipRect.left.toFloat(), projected[0] - 2f)
        val t = maxOf(clipRect.top.toFloat(), projected[1] - 2f)
        val r = minOf(clipRect.right.toFloat(), projected[2] + 2f)
        val bottom = minOf(clipRect.bottom.toFloat(), projected[3] + 2f)
        if (!(l < r && t < bottom)) return null
        return canvas.saveLayerAlpha(l, t, r, bottom, if (style == InkStyle.HIGHLIGHTER) HIGHLIGHTER_ALPHA else 255)
    }

    /** Draw a slice [start, end) of an opaque stroke for chunked idle cache preparation. */
    fun drawOpaqueSlice(canvas: Canvas, stroke: Stroke, start: Int, end: Int) {
        if (start >= end || stroke.sampleCount == 0) return
        drawStrokeMarks(canvas, stroke, start, minOf(end, stroke.sampleCount), allowLod = true)
    }

    /** Marks already go into a transparent contact buffer, so no additional layer is needed. */
    fun drawDraftDelta(canvas: Canvas, samples: List<StrokeSample>, start: Int, size: PenSize,
        style: InkStyle, color: InkColor) =
        drawMarks(canvas, samples, start, samples.size, size, emptySet(), style, color, allowLod = false)

    private fun setColor(color: InkColor) {
        if (activeColor != color) {
            val argb = opaqueInkArgb(color)
            fillPaint.color = argb
            strokePaint.color = argb
            activeColor = color
        }
    }

    /** Zero-boxing replay directly from Stroke's packed primitive arrays. */
    private fun drawStrokeMarks(canvas: Canvas, stroke: Stroke, start: Int, end: Int, allowLod: Boolean) {
        if (start >= end) return
        val size = stroke.size; val style = stroke.style; val breaks = stroke.breaks
        setColor(stroke.color)
        val hasClip = canvas.getClipBounds(clipRect)
        val pad = camera.viewLength(BasicPen.width(1f, size, style) * 0.5) + 2f
        val clipL = clipRect.left - pad; val clipT = clipRect.top - pad
        val clipR = clipRect.right + pad; val clipB = clipRect.bottom + pad

        if (style == InkStyle.FINELINER || style == InkStyle.HIGHLIGHTER) {
            val width = camera.viewLength(BasicPen.width(0.5f, size, style).toDouble())
            val radius = width * 0.5f
            strokePaint.strokeWidth = width
            path.rewind()
            var pathHasSegments = false
            val hasBreaks = breaks.isNotEmpty()
            val useLod = allowLod && start == 0 && end > 4
            val firstIdx0 = maxOf(0, start - 1)
            var fx = camera.viewX(stroke.x(firstIdx0), stroke.y(firstIdx0))
            var fy = camera.viewY(stroke.y(firstIdx0), stroke.x(firstIdx0))
            var inPath = false
            var contourNeedsDot = start == 0
            var contourDotX = fx; var contourDotY = fy
            fun flushDot() {
                if (contourNeedsDot) {
                    if (!hasClip || (contourDotX >= clipL && contourDotX <= clipR && contourDotY >= clipT && contourDotY <= clipB)) {
                        canvas.drawCircle(contourDotX, contourDotY, radius, fillPaint)
                    }
                    contourNeedsDot = false
                }
            }
            for (i in maxOf(1, start) until end) {
                val sx = stroke.x(i); val sy = stroke.y(i)
                val tx = camera.viewX(sx, sy); val ty = camera.viewY(sy, sx)
                if (hasBreaks && i in breaks) {
                    flushDot()
                    fx = tx; fy = ty; inPath = false
                    contourNeedsDot = true; contourDotX = tx; contourDotY = ty
                    continue
                }
                if (useLod && i < end - 1 && !(hasBreaks && (i + 1) in breaks) &&
                    abs(tx - fx) < LOD_PX && abs(ty - fy) < LOD_PX) continue
                if (tx == fx && ty == fy) continue
                contourNeedsDot = false
                if (!hasClip || (maxOf(fx, tx) >= clipL && minOf(fx, tx) <= clipR &&
                        maxOf(fy, ty) >= clipT && minOf(fy, ty) <= clipB)) {
                    if (!inPath) { path.moveTo(fx, fy); inPath = true }
                    path.lineTo(tx, ty)
                    pathHasSegments = true
                } else inPath = false
                fx = tx; fy = ty
            }
            flushDot()
            if (pathHasSegments) canvas.drawPath(path, strokePaint)
            return
        }

        val pencil = style == InkStyle.PENCIL
        val fixedWidth = if (pencil) camera.viewLength(BasicPen.width(0.5f, size, style).toDouble()) else 0f
        if (pencil) { fillPaint.xfermode = replace; fillPaint.strokeWidth = fixedWidth }
        val useLod = allowLod && start == 0 && end > 4
        try {
            val firstIdx0 = maxOf(0, start - 1)
            val f0x = stroke.x(firstIdx0); val f0y = stroke.y(firstIdx0); val f0p = stroke.pressure(firstIdx0)
            var fx = camera.viewX(f0x, f0y); var fy = camera.viewY(f0y, f0x)
            var lastAlpha = if (pencil) pencilAlpha(f0p) else 255
            var lastWidth = if (pencil) fixedWidth else camera.viewLength(BasicPen.width(f0p, size, style).toDouble())
            if (start == 0) {
                if (!hasClip || (fx >= clipL && fx <= clipR && fy >= clipT && fy <= clipB)) {
                    if (pencil) fillPaint.alpha = lastAlpha
                    canvas.drawCircle(fx, fy, lastWidth * 0.5f, fillPaint)
                }
            }
            val hasBreaks = breaks.isNotEmpty()
            for (i in maxOf(1, start) until end) {
                val sx = stroke.x(i); val sy = stroke.y(i); val sp = stroke.pressure(i)
                val tx = camera.viewX(sx, sy); val ty = camera.viewY(sy, sx)
                val isBreak = hasBreaks && i in breaks
                val w = if (pencil) fixedWidth else camera.viewLength(BasicPen.width(sp, size, style).toDouble())
                val a = if (pencil) pencilAlpha(sp) else 255
                if (isBreak) {
                    if (!hasClip || (tx >= clipL && tx <= clipR && ty >= clipT && ty <= clipB)) {
                        if (pencil) fillPaint.alpha = a
                        canvas.drawCircle(tx, ty, w * 0.5f, fillPaint)
                    }
                    fx = tx; fy = ty; lastWidth = w; lastAlpha = a
                    continue
                }
                if (useLod && i < end - 1 && !(hasBreaks && (i + 1) in breaks) &&
                    abs(tx - fx) < LOD_PX && abs(ty - fy) < LOD_PX &&
                    abs(w - lastWidth) < 0.25f && abs(a - lastAlpha) <= 2) continue
                if (!hasClip || (maxOf(fx, tx) >= clipL && minOf(fx, tx) <= clipR &&
                        maxOf(fy, ty) >= clipT && minOf(fy, ty) <= clipB)) {
                    if (pencil) fillPaint.alpha = a else if (fillPaint.strokeWidth != w) fillPaint.strokeWidth = w
                    canvas.drawLine(fx, fy, tx, ty, fillPaint)
                }
                fx = tx; fy = ty; lastWidth = w; lastAlpha = a
            }
        } finally {
            if (pencil) { fillPaint.xfermode = null; fillPaint.alpha = 255 }
        }
    }

    private fun drawMarks(
        canvas: Canvas, samples: List<StrokeSample>, start: Int, end: Int, size: PenSize,
        breaks: Set<Int>, style: InkStyle, color: InkColor, allowLod: Boolean,
    ) {
        if (start >= end) return
        setColor(color)
        val hasClip = canvas.getClipBounds(clipRect)
        val pad = camera.viewLength(BasicPen.width(1f, size, style) * 0.5) + 2f
        val clipL = clipRect.left - pad
        val clipT = clipRect.top - pad
        val clipR = clipRect.right + pad
        val clipB = clipRect.bottom + pad

        if (style == InkStyle.FINELINER || style == InkStyle.HIGHLIGHTER) {
            drawConstantWidth(canvas, samples, start, end, size, breaks, style, allowLod, hasClip, clipL, clipT, clipR, clipB)
            return
        }

        val pencil = style == InkStyle.PENCIL
        val fixedWidth = if (pencil) camera.viewLength(BasicPen.width(0.5f, size, style).toDouble()) else 0f
        if (pencil) {
            fillPaint.xfermode = replace
            fillPaint.strokeWidth = fixedWidth
        }
        val useLod = allowLod && start == 0 && end > 4
        try {
            var from = samples[maxOf(0, start - 1)]
            var fx = camera.viewX(from.x, from.y)
            var fy = camera.viewY(from.y, from.x)
            var lastAlpha = if (pencil) pencilAlpha(from.pressure) else 255
            var lastWidth = if (pencil) fixedWidth else camera.viewLength(BasicPen.width(from.pressure, size, style).toDouble())

            if (start == 0) {
                if (!hasClip || (fx >= clipL && fx <= clipR && fy >= clipT && fy <= clipB)) {
                    if (pencil) fillPaint.alpha = lastAlpha
                    canvas.drawCircle(fx, fy, lastWidth * 0.5f, fillPaint)
                }
            }
            val firstIdx = maxOf(1, start)
            val hasBreaks = breaks.isNotEmpty()
            for (i in firstIdx until end) {
                val to = samples[i]
                val tx = camera.viewX(to.x, to.y)
                val ty = camera.viewY(to.y, to.x)
                val isBreak = hasBreaks && i in breaks
                val w = if (pencil) fixedWidth else camera.viewLength(BasicPen.width(to.pressure, size, style).toDouble())
                val a = if (pencil) pencilAlpha(to.pressure) else 255

                if (isBreak) {
                    if (!hasClip || (tx >= clipL && tx <= clipR && ty >= clipT && ty <= clipB)) {
                        if (pencil) fillPaint.alpha = a
                        canvas.drawCircle(tx, ty, w * 0.5f, fillPaint)
                    }
                    fx = tx; fy = ty; lastWidth = w; lastAlpha = a
                    continue
                }

                // Skip sub-pixel intermediate samples when zoomed out unless endpoint, next is a break, or style changes.
                if (useLod && i < end - 1 && !(hasBreaks && (i + 1) in breaks) &&
                    abs(tx - fx) < LOD_PX && abs(ty - fy) < LOD_PX &&
                    abs(w - lastWidth) < 0.25f && abs(a - lastAlpha) <= 2) {
                    continue
                }

                val visible = !hasClip || (maxOf(fx, tx) >= clipL && minOf(fx, tx) <= clipR &&
                    maxOf(fy, ty) >= clipT && minOf(fy, ty) <= clipB)
                if (visible) {
                    if (pencil) {
                        fillPaint.alpha = a
                    } else if (fillPaint.strokeWidth != w) {
                        fillPaint.strokeWidth = w
                    }
                    canvas.drawLine(fx, fy, tx, ty, fillPaint)
                }
                fx = tx; fy = ty; lastWidth = w; lastAlpha = a
            }
        } finally {
            if (pencil) {
                fillPaint.xfermode = null
                fillPaint.alpha = 255
            }
        }
    }

    /** Batch FINELINER and HIGHLIGHTER contours into a single Path draw call. */
    private fun drawConstantWidth(
        canvas: Canvas, samples: List<StrokeSample>, start: Int, end: Int, size: PenSize,
        breaks: Set<Int>, style: InkStyle, allowLod: Boolean,
        hasClip: Boolean, clipL: Float, clipT: Float, clipR: Float, clipB: Float,
    ) {
        val width = camera.viewLength(BasicPen.width(0.5f, size, style).toDouble())
        val radius = width * 0.5f
        strokePaint.strokeWidth = width
        path.rewind()
        var pathHasSegments = false
        val hasBreaks = breaks.isNotEmpty()
        val useLod = allowLod && start == 0 && end > 4

        val first = samples[maxOf(0, start - 1)]
        var fx = camera.viewX(first.x, first.y)
        var fy = camera.viewY(first.y, first.x)
        var inPath = false
        var contourNeedsDot = start == 0
        var contourDotX = fx
        var contourDotY = fy

        fun flushDot() {
            if (contourNeedsDot) {
                if (!hasClip || (contourDotX >= clipL && contourDotX <= clipR && contourDotY >= clipT && contourDotY <= clipB)) {
                    canvas.drawCircle(contourDotX, contourDotY, radius, fillPaint)
                }
                contourNeedsDot = false
            }
        }

        val firstIdx = maxOf(1, start)
        for (i in firstIdx until end) {
            val to = samples[i]
            val tx = camera.viewX(to.x, to.y)
            val ty = camera.viewY(to.y, to.x)
            if (hasBreaks && i in breaks) {
                flushDot()
                fx = tx; fy = ty
                inPath = false
                contourNeedsDot = true
                contourDotX = tx; contourDotY = ty
                continue
            }
            if (useLod && i < end - 1 && !(hasBreaks && (i + 1) in breaks) &&
                abs(tx - fx) < LOD_PX && abs(ty - fy) < LOD_PX) {
                continue
            }
            if (tx == fx && ty == fy) continue
            contourNeedsDot = false
            val visible = !hasClip || (maxOf(fx, tx) >= clipL && minOf(fx, tx) <= clipR &&
                maxOf(fy, ty) >= clipT && minOf(fy, ty) <= clipB)
            if (visible) {
                if (!inPath) {
                    path.moveTo(fx, fy)
                    inPath = true
                }
                path.lineTo(tx, ty)
                pathHasSegments = true
            } else {
                inPath = false
            }
            fx = tx; fy = ty
        }
        flushDot()
        if (pathHasSegments) canvas.drawPath(path, strokePaint)
    }

    private companion object {
        const val LOD_PX = 0.5f
    }
}
