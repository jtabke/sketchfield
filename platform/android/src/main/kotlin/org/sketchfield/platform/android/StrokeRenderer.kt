package org.sketchfield.platform.android

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Shader
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.CanvasObject
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.document.TextObject
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusCalibration

/**
 * Clean, zero-GC Android Canvas renderer for the v2 Product Sketching brushes and drafting grids.
 * Supports tilt-broadened graphite Pencil, crisp Micron Fineliner, tapered Contour & Brush ribbons,
 * Copic MULTIPLY Marker washes, and White highlight glaze.
 */
class StrokeRenderer {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    /** Active live flow multiplier (scales Marker wash opacity and Pencil graphite density). */
    var markerFlow: Float = 1.0f
        set(value) {
            field = value.coerceIn(0.4f, 1.8f)
            markerMultiplyLayer.alpha = (StylusCalibration.MARKER_ALPHA * field).roundToInt().coerceIn(36, 170)
        }
    var pencilDensity: Float = 1.0f
        set(value) {
            field = value.coerceIn(0.5f, 1.25f)
        }
    private val markerMultiplyLayer = Paint().apply {
        alpha = StylusCalibration.MARKER_ALPHA
        blendMode = BlendMode.MULTIPLY
    }
    private val whiteMarkerLayer = Paint().apply {
        alpha = StylusCalibration.WHITE_MARKER_ALPHA
    }
    private val path = Path()
    private val clipRect = Rect()

    // Reusable ribbon buffers (zero allocation per stroke).
    private var ribX = FloatArray(128)
    private var ribY = FloatArray(128)
    private var ribR = FloatArray(128)
    private var ribLx = FloatArray(128)
    private var ribLy = FloatArray(128)
    private var ribRx = FloatArray(128)
    private var ribRy = FloatArray(128)

    private fun resolveArgb(color: PaletteColor, tone: PaperTone): Int =
        if (tone.invertBlackInk && color == PaletteColor.BLACK) 0xFFF2F2F2.toInt() else color.argb

    fun drawPaperPattern(canvas: Canvas, camera: Camera, width: Int, height: Int, tone: PaperTone, pattern: PaperPattern) {
        if (pattern == PaperPattern.NONE || width <= 0 || height <= 0) return
        val spacing = PaperPattern.BASE_SPACING
        val screenStep = spacing * camera.scale
        if (screenStep < 8.0) return
        val vis = camera.visibleWorldBounds(width, height)
        gridPaint.color = tone.gridArgb
        gridPaint.strokeWidth = 1.2f

        when (pattern) {
            PaperPattern.NONE -> Unit
            PaperPattern.DOTS -> {
                val x0 = floor(vis.left / spacing).toLong()
                val x1 = floor(vis.right / spacing).toLong()
                val y0 = floor(vis.top / spacing).toLong()
                val y1 = floor(vis.bottom / spacing).toLong()
                if ((x1 - x0 + 1L) * (y1 - y0 + 1L) > 6000L) return
                fillPaint.shader = null
                fillPaint.alpha = 255
                fillPaint.color = tone.gridArgb
                val r = (1.6f * (camera.scale.coerceIn(0.6, 1.8)).toFloat()).coerceIn(1.1f, 2.8f)
                for (iy in y0..y1) {
                    val wy = iy * spacing
                    for (ix in x0..x1) {
                        val wx = ix * spacing
                        canvas.drawCircle(camera.screenX(wx, wy), camera.screenY(wx, wy), r, fillPaint)
                    }
                }
            }
            PaperPattern.SQUARE -> {
                val x0 = floor(vis.left / spacing).toLong()
                val x1 = floor(vis.right / spacing).toLong()
                val y0 = floor(vis.top / spacing).toLong()
                val y1 = floor(vis.bottom / spacing).toLong()
                if ((x1 - x0) + (y1 - y0) > 400L) return
                for (ix in x0..x1) {
                    val wx = ix * spacing
                    canvas.drawLine(
                        camera.screenX(wx, vis.top), camera.screenY(wx, vis.top),
                        camera.screenX(wx, vis.bottom), camera.screenY(wx, vis.bottom),
                        gridPaint,
                    )
                }
                for (iy in y0..y1) {
                    val wy = iy * spacing
                    canvas.drawLine(
                        camera.screenX(vis.left, wy), camera.screenY(vis.left, wy),
                        camera.screenX(vis.right, wy), camera.screenY(vis.right, wy),
                        gridPaint,
                    )
                }
            }
            PaperPattern.ISOMETRIC_30 -> {
                // Classic industrial design 30-degree isometric axes: vertical + (+30 deg) + (-30 deg).
                val vStep = spacing * 0.8660254 // cos(30 deg)
                val tan30 = 0.57735027
                val vx0 = floor(vis.left / vStep).toLong()
                val vx1 = floor(vis.right / vStep).toLong()
                if (vx1 - vx0 <= 220L) {
                    for (ix in vx0..vx1) {
                        val wx = ix * vStep
                        canvas.drawLine(
                            camera.screenX(wx, vis.top), camera.screenY(wx, vis.top),
                            camera.screenX(wx, vis.bottom), camera.screenY(wx, vis.bottom),
                            gridPaint,
                        )
                    }
                }
                // Sloped lines: y - tan30 * x = k * spacing  and  y + tan30 * x = k * spacing
                val spanX = vis.right - vis.left
                val minC1 = floor((vis.top - tan30 * vis.right) / spacing).toLong()
                val maxC1 = floor((vis.bottom - tan30 * vis.left) / spacing).toLong()
                if (maxC1 - minC1 <= 260L) {
                    for (k in minC1..maxC1) {
                        val c = k * spacing
                        val yL = c + tan30 * vis.left
                        val yR = c + tan30 * vis.right
                        canvas.drawLine(
                            camera.screenX(vis.left, yL), camera.screenY(vis.left, yL),
                            camera.screenX(vis.right, yR), camera.screenY(vis.right, yR),
                            gridPaint,
                        )
                    }
                }
                val minC2 = floor((vis.top + tan30 * vis.left) / spacing).toLong()
                val maxC2 = floor((vis.bottom + tan30 * vis.right) / spacing).toLong()
                if (maxC2 - minC2 <= 260L && spanX > 0.0) {
                    for (k in minC2..maxC2) {
                        val c = k * spacing
                        val yL = c - tan30 * vis.left
                        val yR = c - tan30 * vis.right
                        canvas.drawLine(
                            camera.screenX(vis.left, yL), camera.screenY(vis.left, yL),
                            camera.screenX(vis.right, yR), camera.screenY(vis.right, yR),
                            gridPaint,
                        )
                    }
                }
            }
        }
    }

    fun drawObject(canvas: Canvas, obj: CanvasObject, camera: Camera, tone: PaperTone) {
        when (obj) {
            is StrokeObject -> drawStroke(canvas, obj.samples, obj.brush, obj.color, obj.widthScale, camera, tone)
            is TextObject -> {
                textPaint.color = resolveArgb(obj.color, tone)
                textPaint.textSize = (obj.fontSize * camera.scale).toFloat().coerceAtLeast(6f)
                val sx = camera.screenX(obj.x, obj.y)
                val sy = camera.screenY(obj.x, obj.y)
                val lineH = textPaint.textSize * 1.3f
                obj.text.split('\n').forEachIndexed { idx, line ->
                    canvas.drawText(line, sx, sy + textPaint.textSize + idx * lineH, textPaint)
                }
            }
            else -> Unit
        }
    }

    fun drawDraft(
        canvas: Canvas,
        points: List<InputPoint>,
        brush: ProductBrush,
        color: PaletteColor,
        widthScale: Float,
        camera: Camera,
        tone: PaperTone,
    ) {
        if (points.isEmpty()) return
        drawStroke(canvas, PackedSamples.from(points), brush, color, widthScale, camera, tone)
    }

    fun drawStroke(
        canvas: Canvas,
        samples: PackedSamples,
        brush: ProductBrush,
        color: PaletteColor,
        widthScale: Float,
        camera: Camera,
        tone: PaperTone,
    ) {
        val n = samples.size
        if (n == 0) return
        val argb = resolveArgb(color, tone)
        val hasClip = canvas.getClipBounds(clipRect)

        // Constant-width strokes:
        // - Copic Marker splits into overlapping MULTIPLY passes on direction reversals and
        //   self-crossings so shading back and forth in one stroke darkens naturally like real
        //   alcohol ink, with tight per-pass saveLayer bounds for fast GPU rendering.
        // - Fineliner batches into a single crisp Path draw call.
        if (!brush.pressureSensitive) {
            val w = (brush.widthAt(0.5f, widthScale) * camera.scale).toFloat().coerceAtLeast(0.8f)
            strokePaint.color = argb
            strokePaint.strokeWidth = w
            fillPaint.shader = null
            fillPaint.alpha = 255
            fillPaint.color = argb
            if (brush == ProductBrush.MARKER) {
                drawMarkerWithBuildup(canvas, samples, w, color, camera, hasClip)
                return
            }
            val x0 = camera.screenX(samples.x(0), samples.y(0))
            val y0 = camera.screenY(samples.x(0), samples.y(0))
            if (n == 1) {
                canvas.drawCircle(x0, y0, w * 0.5f, fillPaint)
                return
            }
            path.rewind()
            path.moveTo(x0, y0)
            var lx = x0; var ly = y0
            var moved = false
            for (i in 1 until n) {
                val sx = camera.screenX(samples.x(i), samples.y(i))
                val sy = camera.screenY(samples.x(i), samples.y(i))
                if (i < n - 1 && abs(sx - lx) < 0.5f && abs(sy - ly) < 0.5f) continue
                path.lineTo(sx, sy)
                lx = sx; ly = sy; moved = true
            }
            if (moved) canvas.drawPath(path, strokePaint)
            else canvas.drawCircle(x0, y0, w * 0.5f, fillPaint)
            return
        }

        // Variable-width strokes (Pencil with tilt shading, Contour Pen, Bold Brush) tessellate
        // into closed filled tapered ribbons (zero per-segment drawLine overhead).
        val isPencil = brush == ProductBrush.PENCIL
        fillPaint.color = argb
        fillPaint.shader = null
        fillPaint.alpha = 255
        var activeBand = -1

        fun applyPencil(pressure: Float, alpha: Int) {
            fillPaint.alpha = alpha
            val band = when {
                pressure < 0.30f -> 0
                pressure < 0.60f -> 1
                pressure < 0.85f -> 2
                else -> 3
            }
            if (band != activeBand) {
                fillPaint.shader = pencilGrainShaders[band]
                activeBand = band
            }
        }

        try {
            val p0 = samples.pressure(0); val t0 = samples.tiltRad(0)
            var fx = camera.screenX(samples.x(0), samples.y(0))
            var fy = camera.screenY(samples.x(0), samples.y(0))
            var fw = (brush.widthAt(p0, widthScale, t0) * camera.scale).toFloat().coerceAtLeast(0.8f)
            var runAlpha = if (isPencil) quantizeAlpha(StylusCalibration.pencilAlpha(p0, t0, pencilDensity)) else 255
            var runBand = if (isPencil) grainBand(p0) else -1
            if (isPencil) applyPencil(p0, runAlpha)
            canvas.drawCircle(fx, fy, fw * 0.5f, fillPaint)
            if (n == 1) return

            var ribN = 0
            fun push(x: Float, y: Float, r: Float) {
                if (ribN >= ribX.size) {
                    val next = ribX.size * 2
                    ribX = ribX.copyOf(next); ribY = ribY.copyOf(next); ribR = ribR.copyOf(next)
                    ribLx = ribLx.copyOf(next); ribLy = ribLy.copyOf(next)
                    ribRx = ribRx.copyOf(next); ribRy = ribRy.copyOf(next)
                }
                ribX[ribN] = x; ribY[ribN] = y; ribR[ribN] = r
                ribN++
            }

            fun flush(endCap: Boolean) {
                if (ribN < 2) { ribN = 0; return }
                var prevNx = 0f; var prevNy = 0f; var hasPrev = false
                for (k in 0 until ribN) {
                    val nx: Float; val ny: Float
                    if (k < ribN - 1) {
                        val dx = ribX[k + 1] - ribX[k]
                        val dy = ribY[k + 1] - ribY[k]
                        val len = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        if (len > 1e-4f) {
                            val snx = -dy / len; val sny = dx / len
                            if (hasPrev) {
                                val ax = prevNx + snx; val ay = prevNy + sny
                                val alenSq = ax * ax + ay * ay
                                if (alenSq > 0.1225f) {
                                    val inv = 1f / sqrt(alenSq)
                                    nx = ax * inv; ny = ay * inv
                                } else {
                                    nx = snx; ny = sny
                                    if (!isPencil && ribR[k] >= 1.2f) canvas.drawCircle(ribX[k], ribY[k], ribR[k], fillPaint)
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
                    val r = ribR[k]
                    ribLx[k] = ribX[k] + nx * r; ribLy[k] = ribY[k] + ny * r
                    ribRx[k] = ribX[k] - nx * r; ribRy[k] = ribY[k] - ny * r
                }
                path.rewind()
                path.moveTo(ribLx[0], ribLy[0])
                for (k in 1 until ribN) path.lineTo(ribLx[k], ribLy[k])
                for (k in ribN - 1 downTo 0) path.lineTo(ribRx[k], ribRy[k])
                path.close()
                canvas.drawPath(path, fillPaint)
                if (endCap && !isPencil && ribR[ribN - 1] >= 1f) {
                    canvas.drawCircle(ribX[ribN - 1], ribY[ribN - 1], ribR[ribN - 1], fillPaint)
                }
                ribN = 0
            }

            push(fx, fy, fw * 0.5f)
            for (i in 1 until n) {
                val sp = samples.pressure(i); val st = samples.tiltRad(i)
                val tx = camera.screenX(samples.x(i), samples.y(i))
                val ty = camera.screenY(samples.x(i), samples.y(i))
                val tw = (brush.widthAt(sp, widthScale, st) * camera.scale).toFloat().coerceAtLeast(0.8f)
                val nextBand = if (isPencil) grainBand(sp) else -1
                val nextAlpha = if (isPencil) quantizeAlpha(StylusCalibration.pencilAlpha(sp, st, pencilDensity)) else 255
                if (i < n - 1 && abs(tx - fx) < 0.5f && abs(ty - fy) < 0.5f &&
                    abs(tw - fw) < 0.35f && (!isPencil || (nextBand == runBand && nextAlpha == runAlpha))) {
                    continue
                }
                if (tx == fx && ty == fy) continue
                if (isPencil && (nextBand != runBand || nextAlpha != runAlpha)) {
                    if (ribN >= 2) flush(endCap = false) else ribN = 0
                    runBand = nextBand; runAlpha = nextAlpha
                    applyPencil(sp, runAlpha)
                    push(fx, fy, fw * 0.5f)
                }
                push(tx, ty, tw * 0.5f)
                fx = tx; fy = ty; fw = tw
            }
            flush(endCap = true)
        } finally {
            if (isPencil) {
                fillPaint.shader = null
                fillPaint.alpha = 255
            }
        }
    }

    /**
     * Renders a Copic alcohol-marker wash with authentic back-and-forth buildup inside a single
     * continuous stroke. Smooth forward sweeps stay uniform (zero vertex dots); direction
     * reversals (> 102 deg) and self-crossings split cleanly into stacked MULTIPLY passes so
     * shading back and forth over the same area darkens smoothly in real time.
     */
    private fun drawMarkerWithBuildup(
        canvas: Canvas,
        samples: PackedSamples,
        w: Float,
        color: PaletteColor,
        camera: Camera,
        hasClip: Boolean,
    ) {
        val n = samples.size
        val layerPaint = if (color == PaletteColor.WHITE) whiteMarkerLayer else markerMultiplyLayer
        val pad = w * 0.5f + 2f

        // Project screen-space polyline into reusable buffers (ribX, ribY, ribR=cumulative arc).
        var m = 0
        fun ensureCap(need: Int) {
            if (need <= ribX.size) return
            var next = ribX.size
            while (next < need) next *= 2
            ribX = ribX.copyOf(next); ribY = ribY.copyOf(next); ribR = ribR.copyOf(next)
            ribLx = ribLx.copyOf(next); ribLy = ribLy.copyOf(next)
            ribRx = ribRx.copyOf(next); ribRy = ribRy.copyOf(next)
        }
        val x0 = camera.screenX(samples.x(0), samples.y(0))
        val y0 = camera.screenY(samples.x(0), samples.y(0))
        ensureCap(1)
        ribX[0] = x0; ribY[0] = y0; ribR[0] = 0f; m = 1
        for (i in 1 until n) {
            val sx = camera.screenX(samples.x(i), samples.y(i))
            val sy = camera.screenY(samples.x(i), samples.y(i))
            val d = hypot((sx - ribX[m - 1]).toDouble(), (sy - ribY[m - 1]).toDouble()).toFloat()
            if (i < n - 1 && d < 1.0f) continue
            ensureCap(m + 1)
            ribX[m] = sx; ribY[m] = sy; ribR[m] = ribR[m - 1] + d
            m++
        }

        fun flushPass(startIdx: Int, endIdx: Int) {
            var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
            for (k in startIdx..endIdx) {
                val px = ribX[k]; val py = ribY[k]
                if (px < minX) minX = px; if (px > maxX) maxX = px
                if (py < minY) minY = py; if (py > maxY) maxY = py
            }
            var l = minX - pad; var t = minY - pad; var r = maxX + pad; var b = maxY + pad
            if (hasClip) {
                if (l < clipRect.left) l = clipRect.left.toFloat()
                if (t < clipRect.top) t = clipRect.top.toFloat()
                if (r > clipRect.right) r = clipRect.right.toFloat()
                if (b > clipRect.bottom) b = clipRect.bottom.toFloat()
                if (l >= r || t >= b) return
            }
            val saved = canvas.saveLayer(l, t, r, b, layerPaint)
            try {
                if (endIdx <= startIdx) {
                    canvas.drawCircle(ribX[startIdx], ribY[startIdx], w * 0.5f, fillPaint)
                } else {
                    path.rewind()
                    path.moveTo(ribX[startIdx], ribY[startIdx])
                    for (k in startIdx + 1..endIdx) path.lineTo(ribX[k], ribY[k])
                    canvas.drawPath(path, strokePaint)
                }
            } finally {
                canvas.restoreToCount(saved)
            }
        }

        if (m == 1) {
            flushPass(0, 0)
            return
        }

        var passStart = 0
        var refDx = 0f; var refDy = 0f; var hasRef = false
        val minTurnArc = (w * 0.50f).coerceAtLeast(6f)
        val minCrossArc = (w * 2.0f).coerceAtLeast(24f)
        val crossRadSq = (w * 0.58f) * (w * 0.58f)

        for (i in 1 until m) {
            val dx = ribX[i] - ribX[i - 1]
            val dy = ribY[i] - ribY[i - 1]
            val segLen = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (segLen < 0.5f) continue
            val ux = dx / segLen; val uy = dy / segLen
            val passArc = ribR[i] - ribR[passStart]

            var shouldSplit = false
            if (hasRef && passArc >= minTurnArc && (refDx * ux + refDy * uy) < -0.20f) {
                shouldSplit = true
            } else if (passArc >= minCrossArc && i - passStart >= 6) {
                val curX = ribX[i]; val curY = ribY[i]; val curArc = ribR[i]
                var checks = 0
                var j = i - 4
                while (j >= passStart && checks < 64) {
                    if (curArc - ribR[j] >= minCrossArc) {
                        val ex = curX - ribX[j]; val ey = curY - ribY[j]
                        if (ex * ex + ey * ey < crossRadSq) {
                            shouldSplit = true
                            break
                        }
                        checks++
                    }
                    j -= 2
                }
            }

            if (shouldSplit && i - 1 > passStart) {
                flushPass(passStart, i - 1)
                passStart = i - 1
                refDx = ux; refDy = uy; hasRef = true
            } else if (!hasRef) {
                refDx = ux; refDy = uy; hasRef = true
            } else {
                val bx = refDx * 0.72f + ux * 0.28f
                val by = refDy * 0.72f + uy * 0.28f
                val bl = hypot(bx.toDouble(), by.toDouble()).toFloat()
                if (bl > 1e-4f) { refDx = bx / bl; refDy = by / bl }
            }
        }
        flushPass(passStart, m - 1)
    }

    private companion object {
        fun grainBand(p: Float): Int = when {
            p < 0.30f -> 0
            p < 0.60f -> 1
            p < 0.85f -> 2
            else -> 3
        }

        fun quantizeAlpha(a: Int): Int = ((a + 8) / 16 * 16).coerceIn(72, 255)

        val pencilGrainShaders: Array<BitmapShader> by lazy {
            val size = 64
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
                    tooth[y * size + x] = (fine * 3 + coarse[(y / 2) * (size / 2) + (x / 2)]) ushr 2
                }
            }
            val floors = StylusCalibration.PENCIL_GRAIN_FLOORS
            Array(floors.size) { band ->
                val floor = floors[band]
                val span = 255 - floor
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
                val pixels = ByteArray(size * size)
                for (i in tooth.indices) {
                    val t = tooth[i]
                    val shaped = if (t < 110) (t * 2) / 3 else minOf(255, t + (255 - t) / 2)
                    pixels[i] = (floor + ((shaped * span) / 255)).coerceIn(floor, 255).toByte()
                }
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
                BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            }
        }
    }
}
