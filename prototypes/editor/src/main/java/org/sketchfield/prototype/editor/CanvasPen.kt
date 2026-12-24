package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

internal const val HIGHLIGHTER_ALPHA = 98
internal const val WHITE_MARKER_ALPHA = 150
internal fun pencilAlpha(pressure: Float): Int {
    val p = pressure.coerceIn(0f, 1f).toDouble()
    return (96.0 + 159.0 * p.pow(0.60)).roundToInt().coerceIn(96, 255)
}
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
    private val highlighterLayerPaint = Paint().apply {
        alpha = HIGHLIGHTER_ALPHA
        blendMode = BlendMode.MULTIPLY
    }
    private val whiteMarkerLayerPaint = Paint().apply {
        alpha = WHITE_MARKER_ALPHA
    }
    private val replace = PorterDuffXfermode(PorterDuff.Mode.SRC)
    private val path = Path()
    private val clipRect = Rect()
    private val projected = FloatArray(4)
    private var activeColor: InkColor? = null
    var invertBlackInk: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                activeColor = null
            }
        }
    // Reusable scratch arrays for zero-GC filled tapered-ribbon outline tessellation (x, y, halfWidth).
    private var ribX = FloatArray(128)
    private var ribY = FloatArray(128)
    private var ribR = FloatArray(128)
    private var ribLx = FloatArray(128)
    private var ribLy = FloatArray(128)
    private var ribRx = FloatArray(128)
    private var ribRy = FloatArray(128)

    fun draw(canvas: Canvas, stroke: Stroke) {
        if (stroke.sampleCount == 0) return
        // Highlighter uses a single MULTIPLY layer so joins never double-darken.
        // Multi-sample Pencil uses non-overlapping filled ribbon runs (no saveLayerAlpha overhead).
        val needsLayer = stroke.style == InkStyle.HIGHLIGHTER ||
            (stroke.style == InkStyle.PENCIL && stroke.sampleCount <= 4)
        val layer = if (needsLayer) {
            beginTranslucentLayer(canvas, stroke.inkBounds, stroke.style, stroke.color) ?: return
        } else null
        try {
            drawStrokeMarks(canvas, stroke, 0, stroke.sampleCount, allowLod = true)
        } finally {
            if (layer != null) canvas.restoreToCount(layer)
        }
    }

    fun draw(canvas: Canvas, samples: List<StrokeSample>, size: PenSize, breaks: Set<Int> = emptySet(),
        style: InkStyle = InkStyle.PEN, color: InkColor = InkColor.BLACK, bounds: InkBounds? = null,
        widthScale: Float = 1f) {
        if (samples.isEmpty()) return
        // A single highlighter pass is composited once. Joins and self-overlap do not darken it.
        // Pencil varies opacity with pressure, and replaces the previous deposit at sample joins.
        val layer = if (style.isTranslucent) {
            beginTranslucentLayer(canvas, bounds ?: BasicPen.bounds(samples, size, style, widthScale), style, color) ?: return
        } else null
        try {
            drawMarks(canvas, samples, 0, samples.size, size, breaks, style, color, allowLod = true, widthScale = widthScale)
        } finally {
            if (layer != null) canvas.restoreToCount(layer)
        }
    }

    private fun beginTranslucentLayer(canvas: Canvas, b: InkBounds, style: InkStyle, color: InkColor): Int? {
        camera.projectBounds(b, projected)
        if (!canvas.getClipBounds(clipRect)) return null
        val l = maxOf(clipRect.left.toFloat(), projected[0] - 2f)
        val t = maxOf(clipRect.top.toFloat(), projected[1] - 2f)
        val r = minOf(clipRect.right.toFloat(), projected[2] + 2f)
        val bottom = minOf(clipRect.bottom.toFloat(), projected[3] + 2f)
        if (!(l < r && t < bottom)) return null
        return if (style == InkStyle.HIGHLIGHTER) {
            // Colored Copic markers use MULTIPLY so linework stays crisp; white acts as a soft highlight glaze.
            canvas.saveLayer(l, t, r, bottom, if (color == InkColor.WHITE) whiteMarkerLayerPaint else highlighterLayerPaint)
        } else {
            canvas.saveLayerAlpha(l, t, r, bottom, 255)
        }
    }

    /** Draw a slice [start, end) of an opaque stroke for chunked idle cache preparation. */
    fun drawOpaqueSlice(canvas: Canvas, stroke: Stroke, start: Int, end: Int) {
        if (start >= end || stroke.sampleCount == 0) return
        drawStrokeMarks(canvas, stroke, start, minOf(end, stroke.sampleCount), allowLod = true)
    }

    /** Marks already go into a transparent contact buffer, so no additional layer is needed. */
    fun drawDraftDelta(canvas: Canvas, samples: List<StrokeSample>, start: Int, size: PenSize,
        style: InkStyle, color: InkColor, widthScale: Float = 1f) =
        drawMarks(canvas, samples, start, samples.size, size, emptySet(), style, color, allowLod = false, widthScale = widthScale)

    private fun setColor(color: InkColor) {
        if (activeColor != color) {
            val argb = if (invertBlackInk && color == InkColor.BLACK) 0xFFF2F2F2.toInt() else opaqueInkArgb(color)
            fillPaint.color = argb
            strokePaint.color = argb
            activeColor = color
        }
    }

    /** Zero-boxing replay directly from Stroke's packed primitive arrays. */
    private fun drawStrokeMarks(canvas: Canvas, stroke: Stroke, start: Int, end: Int, allowLod: Boolean) {
        if (start >= end) return
        val size = stroke.size; val style = stroke.style; val breaks = stroke.breaks; val widthScale = stroke.widthScale
        setColor(stroke.color)
        val hasClip = canvas.getClipBounds(clipRect)
        val pad = camera.viewLength(BasicPen.width(1f, size, style, widthScale) * 0.5) + 2f
        val clipL = clipRect.left - pad; val clipT = clipRect.top - pad
        val clipR = clipRect.right + pad; val clipB = clipRect.bottom + pad

        if (style == InkStyle.FINELINER || style == InkStyle.HIGHLIGHTER) {
            val width = camera.viewLength(BasicPen.width(0.5f, size, style, widthScale).toDouble())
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
        val useLod = allowLod && start == 0 && end > 4
        var activeGrainBand = -1
        fun applyPencilStyle(pressure: Float, alpha: Int) {
            fillPaint.alpha = alpha
            val band = pencilGrainBand(pressure)
            if (band != activeGrainBand) {
                fillPaint.shader = pencilGrainShaders[band]
                activeGrainBand = band
            }
        }
        // Only the legacy per-segment drawLine fallback needs SRC replacement inside saveLayerAlpha.
        if (pencil && !useLod) {
            fillPaint.xfermode = replace
        }
        val camScale = camera.scale
        val camScaleF = camScale.toFloat()
        val camLeft = camera.left
        val camTop = camera.top
        val unrotated = camera.angle == 0.0
        val widthFactor = size.scale * widthScale * camScaleF
        try {
            val firstIdx0 = maxOf(0, start - 1)
            val f0x = stroke.x(firstIdx0); val f0y = stroke.y(firstIdx0); val f0p = stroke.pressure(firstIdx0)
            var fx = if (unrotated) ((f0x - camLeft) * camScale).toFloat() else camera.viewX(f0x, f0y)
            var fy = if (unrotated) ((f0y - camTop) * camScale).toFloat() else camera.viewY(f0y, f0x)
            var lastAlpha = if (pencil) pencilAlpha(f0p) else 255
            var lastWidth = camera.viewLength(BasicPen.width(f0p, size, style, widthScale).toDouble())
            if (start == 0) {
                if (!hasClip || (fx >= clipL && fx <= clipR && fy >= clipT && fy <= clipB)) {
                    if (pencil) applyPencilStyle(f0p, if (useLod) quantizePencilAlpha(lastAlpha) else lastAlpha)
                    canvas.drawCircle(fx, fy, lastWidth * 0.5f, fillPaint)
                }
            }
            val hasBreaks = breaks.isNotEmpty()
            // Fast path for variable-width strokes (PEN / BRUSH / PENCIL): tessellate each contour
            // (or contiguous pencil grain+alpha run) into closed filled ribbon Paths.
            if (useLod) {
                var ribN = 0
                fun ensureRib(cap: Int) {
                    if (cap <= ribX.size) return
                    var next = ribX.size
                    while (next < cap) next *= 2
                    ribX = ribX.copyOf(next); ribY = ribY.copyOf(next); ribR = ribR.copyOf(next)
                    ribLx = ribLx.copyOf(next); ribLy = ribLy.copyOf(next)
                    ribRx = ribRx.copyOf(next); ribRy = ribRy.copyOf(next)
                }
                fun pushRib(x: Float, y: Float, r: Float) {
                    ensureRib(ribN + 1)
                    ribX[ribN] = x; ribY[ribN] = y; ribR[ribN] = r
                    ribN++
                }
                fun flushRibbon(emitEndCap: Boolean = true) {
                    if (ribN < 2) { ribN = 0; return }
                    val n = ribN
                    val xs = ribX; val ys = ribY; val rs = ribR
                    val lx = ribLx; val ly = ribLy; val rx = ribRx; val ry = ribRy
                    var prevNx = 0f; var prevNy = 0f
                    var hasPrev = false
                    for (k in 0 until n) {
                        var nx: Float; var ny: Float
                        if (k < n - 1) {
                            val dx = xs[k + 1] - xs[k]
                            val dy = ys[k + 1] - ys[k]
                            val len = kotlin.math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
                            if (len > 1e-4f) {
                                val snx = -dy / len
                                val sny = dx / len
                                if (hasPrev) {
                                    // Average adjacent segment normals (clamped miter) for smooth joins.
                                    val ax = prevNx + snx
                                    val ay = prevNy + sny
                                    val alenSq = ax * ax + ay * ay
                                    if (alenSq > 0.1225f) { // > 0.35^2
                                        val inv = 1f / kotlin.math.sqrt(alenSq.toDouble()).toFloat()
                                        nx = ax * inv; ny = ay * inv
                                    } else {
                                        nx = snx; ny = sny
                                        // Genuine hairpin reversal (>~160 deg): cap pinch with one join circle.
                                        if (!pencil) {
                                            val r = rs[k]
                                            if (r >= 1.25f) {
                                                val jx = xs[k]; val jy = ys[k]
                                                if (!hasClip || (jx >= clipL && jx <= clipR && jy >= clipT && jy <= clipB)) {
                                                    canvas.drawCircle(jx, jy, r, fillPaint)
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    nx = snx; ny = sny
                                }
                                prevNx = snx; prevNy = sny; hasPrev = true
                            } else if (hasPrev) {
                                nx = prevNx; ny = prevNy
                            } else {
                                nx = 0f; ny = 1f
                            }
                        } else {
                            nx = if (hasPrev) prevNx else 0f
                            ny = if (hasPrev) prevNy else 1f
                        }
                        val r = rs[k]
                        lx[k] = xs[k] + nx * r; ly[k] = ys[k] + ny * r
                        rx[k] = xs[k] - nx * r; ry[k] = ys[k] - ny * r
                    }
                    path.rewind()
                    path.moveTo(lx[0], ly[0])
                    for (k in 1 until n) path.lineTo(lx[k], ly[k])
                    for (k in n - 1 downTo 0) path.lineTo(rx[k], ry[k])
                    path.close()
                    canvas.drawPath(path, fillPaint)
                    // Round end cap (start cap already emitted by drawCircle above).
                    if (emitEndCap && !pencil) {
                        val lastX = xs[n - 1]; val lastY = ys[n - 1]; val lastR = rs[n - 1]
                        if (lastR >= 1.0f && (!hasClip || (lastX >= clipL && lastX <= clipR && lastY >= clipT && lastY <= clipB))) {
                            canvas.drawCircle(lastX, lastY, lastR, fillPaint)
                        }
                    }
                    ribN = 0
                }
                var runBand = if (pencil) pencilGrainBand(f0p) else -1
                var runAlpha = if (pencil) quantizePencilAlpha(lastAlpha) else 255
                if (pencil) applyPencilStyle(f0p, runAlpha)
                pushRib(fx, fy, lastWidth * 0.5f)
                for (i in maxOf(1, start) until end) {
                    val sx = stroke.x(i); val sy = stroke.y(i); val sp = stroke.pressure(i)
                    val tx = if (unrotated) ((sx - camLeft) * camScale).toFloat() else camera.viewX(sx, sy)
                    val ty = if (unrotated) ((sy - camTop) * camScale).toFloat() else camera.viewY(sy, sx)
                    val isBreak = hasBreaks && i in breaks
                    val w = when (style) {
                        InkStyle.PEN -> (2f + 4f * sp.coerceIn(0f, 1f)) * widthFactor
                        InkStyle.PENCIL -> (2.0f + 2.4f * sp.coerceIn(0f, 1f)) * widthFactor
                        InkStyle.BRUSH -> (1.8f + 11.2f * sp.coerceIn(0f, 1f)) * widthFactor
                        else -> camera.viewLength(BasicPen.width(sp, size, style, widthScale).toDouble())
                    }
                    if (isBreak) {
                        flushRibbon(emitEndCap = true)
                        if (pencil) {
                            runBand = pencilGrainBand(sp)
                            runAlpha = quantizePencilAlpha(pencilAlpha(sp))
                            applyPencilStyle(sp, runAlpha)
                        }
                        if (!hasClip || (tx >= clipL && tx <= clipR && ty >= clipT && ty <= clipB)) {
                            canvas.drawCircle(tx, ty, w * 0.5f, fillPaint)
                        }
                        fx = tx; fy = ty; lastWidth = w
                        pushRib(tx, ty, w * 0.5f)
                        continue
                    }
                    val nextBand = if (pencil) pencilGrainBand(sp) else -1
                    val nextAlpha = if (pencil) quantizePencilAlpha(pencilAlpha(sp)) else 255
                    if (i < end - 1 && !(hasBreaks && (i + 1) in breaks) &&
                        abs(tx - fx) < LOD_PX && abs(ty - fy) < LOD_PX &&
                        abs(w - lastWidth) < 0.35f &&
                        (!pencil || (nextBand == runBand && nextAlpha == runAlpha))) continue
                    if (tx == fx && ty == fy) continue
                    if (pencil && (nextBand != runBand || nextAlpha != runAlpha)) {
                        if (ribN >= 2) flushRibbon(emitEndCap = false) else ribN = 0
                        runBand = nextBand; runAlpha = nextAlpha
                        applyPencilStyle(sp, runAlpha)
                    }
                    if (!hasClip || (maxOf(fx, tx) >= clipL && minOf(fx, tx) <= clipR &&
                            maxOf(fy, ty) >= clipT && minOf(fy, ty) <= clipB)) {
                        if (ribN == 0) pushRib(fx, fy, lastWidth * 0.5f)
                        pushRib(tx, ty, w * 0.5f)
                    } else if (ribN >= 2) {
                        flushRibbon(emitEndCap = false)
                    } else {
                        ribN = 0
                    }
                    fx = tx; fy = ty; lastWidth = w
                }
                flushRibbon(emitEndCap = true)
            } else {
                for (i in maxOf(1, start) until end) {
                    val sx = stroke.x(i); val sy = stroke.y(i); val sp = stroke.pressure(i)
                    val tx = if (unrotated) ((sx - camLeft) * camScale).toFloat() else camera.viewX(sx, sy)
                    val ty = if (unrotated) ((sy - camTop) * camScale).toFloat() else camera.viewY(sy, sx)
                    val isBreak = hasBreaks && i in breaks
                    val w = when (style) {
                        InkStyle.PEN -> (2f + 4f * sp.coerceIn(0f, 1f)) * widthFactor
                        InkStyle.PENCIL -> (2.0f + 2.4f * sp.coerceIn(0f, 1f)) * widthFactor
                        InkStyle.BRUSH -> (1.8f + 11.2f * sp.coerceIn(0f, 1f)) * widthFactor
                        else -> camera.viewLength(BasicPen.width(sp, size, style, widthScale).toDouble())
                    }
                    val a = if (pencil) pencilAlpha(sp) else 255
                    if (isBreak) {
                        if (!hasClip || (tx >= clipL && tx <= clipR && ty >= clipT && ty <= clipB)) {
                            if (pencil) applyPencilStyle(sp, a)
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
                        if (pencil) applyPencilStyle(sp, a)
                        if (fillPaint.strokeWidth != w) fillPaint.strokeWidth = w
                        canvas.drawLine(fx, fy, tx, ty, fillPaint)
                    }
                    fx = tx; fy = ty; lastWidth = w; lastAlpha = a
                }
            }
        } finally {
            if (pencil) {
                fillPaint.xfermode = null
                fillPaint.shader = null
                fillPaint.alpha = 255
            }
        }
    }

    private fun drawMarks(
        canvas: Canvas, samples: List<StrokeSample>, start: Int, end: Int, size: PenSize,
        breaks: Set<Int>, style: InkStyle, color: InkColor, allowLod: Boolean, widthScale: Float = 1f,
    ) {
        if (start >= end) return
        setColor(color)
        val hasClip = canvas.getClipBounds(clipRect)
        val pad = camera.viewLength(BasicPen.width(1f, size, style, widthScale) * 0.5) + 2f
        val clipL = clipRect.left - pad
        val clipT = clipRect.top - pad
        val clipR = clipRect.right + pad
        val clipB = clipRect.bottom + pad

        if (style == InkStyle.FINELINER || style == InkStyle.HIGHLIGHTER) {
            drawConstantWidth(canvas, samples, start, end, size, breaks, style, widthScale, allowLod, hasClip, clipL, clipT, clipR, clipB)
            return
        }

        val pencil = style == InkStyle.PENCIL
        var activeGrainBand = -1
        fun applyPencilStyle(pressure: Float, alpha: Int) {
            fillPaint.alpha = alpha
            val band = pencilGrainBand(pressure)
            if (band != activeGrainBand) {
                fillPaint.shader = pencilGrainShaders[band]
                activeGrainBand = band
            }
        }
        if (pencil) {
            fillPaint.xfermode = replace
        }
        val useLod = allowLod && start == 0 && end > 4
        try {
            var from = samples[maxOf(0, start - 1)]
            var fx = camera.viewX(from.x, from.y)
            var fy = camera.viewY(from.y, from.x)
            var lastAlpha = if (pencil) pencilAlpha(from.pressure) else 255
            var lastWidth = camera.viewLength(BasicPen.width(from.pressure, size, style, widthScale).toDouble())

            if (start == 0) {
                if (!hasClip || (fx >= clipL && fx <= clipR && fy >= clipT && fy <= clipB)) {
                    if (pencil) applyPencilStyle(from.pressure, lastAlpha)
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
                val w = camera.viewLength(BasicPen.width(to.pressure, size, style, widthScale).toDouble())
                val a = if (pencil) pencilAlpha(to.pressure) else 255

                if (isBreak) {
                    if (!hasClip || (tx >= clipL && tx <= clipR && ty >= clipT && ty <= clipB)) {
                        if (pencil) applyPencilStyle(to.pressure, a)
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
                    if (pencil) applyPencilStyle(to.pressure, a)
                    if (fillPaint.strokeWidth != w) fillPaint.strokeWidth = w
                    canvas.drawLine(fx, fy, tx, ty, fillPaint)
                }
                fx = tx; fy = ty; lastWidth = w; lastAlpha = a
            }
        } finally {
            if (pencil) {
                fillPaint.xfermode = null
                fillPaint.shader = null
                fillPaint.alpha = 255
            }
        }
    }

    /** Batch FINELINER and HIGHLIGHTER contours into a single Path draw call. */
    private fun drawConstantWidth(
        canvas: Canvas, samples: List<StrokeSample>, start: Int, end: Int, size: PenSize,
        breaks: Set<Int>, style: InkStyle, widthScale: Float, allowLod: Boolean,
        hasClip: Boolean, clipL: Float, clipT: Float, clipR: Float, clipB: Float,
    ) {
        val width = camera.viewLength(BasicPen.width(0.5f, size, style, widthScale).toDouble())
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

    internal companion object {
        const val LOD_PX = 0.5f

        private fun pencilGrainBand(pressure: Float): Int = when {
            pressure < 0.30f -> 0
            pressure < 0.60f -> 1
            pressure < 0.85f -> 2
            else -> 3
        }

        // Quantize pencil alpha to 16-unit steps so shading transitions stay smooth while batching runs.
        private fun quantizePencilAlpha(alpha: Int): Int = ((alpha + 8) / 16 * 16).coerceIn(96, 255)

        /**
         * 4 deterministic 64x64 charcoal paper-tooth shaders (light airy stipple -> rich dark grain).
         * Light pressure deposits on paper peaks; heavy pressure fills valleys like BOOX Charcoal.
         */
        val pencilGrainShaders: Array<BitmapShader> by lazy {
            val size = 64
            // Base deterministic 2-octave paper tooth map [0..255].
            val tooth = IntArray(size * size)
            var state = 0x5F3759DF
            val coarse = IntArray((size / 2) * (size / 2))
            for (i in coarse.indices) {
                state = state xor (state shl 13); state = state xor (state ushr 17); state = state xor (state shl 5)
                coarse[i] = (state ushr 24) and 0xFF
            }
            for (y in 0 until size) {
                for (x in 0 until size) {
                    state = state xor (state shl 13); state = state xor (state ushr 17); state = state xor (state shl 5)
                    val fine = (state ushr 24) and 0xFF
                    val macro = coarse[(y / 2) * (size / 2) + (x / 2)]
                    tooth[y * size + x] = (fine * 3 + macro) ushr 2
                }
            }
            val floors = intArrayOf(130, 165, 200, 230)
            Array(floors.size) { band ->
                val floor = floors[band]
                val span = 255 - floor
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
                val pixels = ByteArray(size * size)
                for (i in tooth.indices) {
                    // Push contrast toward crisp dark flecks and bright tooth valleys for E Ink.
                    val t = tooth[i]
                    val shaped = if (t < 110) (t * 2) / 3 else minOf(255, t + (255 - t) / 2)
                    pixels[i] = (floor + ((shaped * span) / 255)).coerceIn(floor, 255).toByte()
                }
                bmp.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(pixels))
                BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            }
        }
    }
}
