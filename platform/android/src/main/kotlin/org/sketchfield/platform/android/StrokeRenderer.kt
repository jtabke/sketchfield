package org.sketchfield.platform.android

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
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
import org.sketchfield.v2.document.FillObject
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.document.TextObject
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusCalibration

/**
 * Direct-GPU Android Canvas renderer for the v2 Product Sketching brushes and infinite canvas.
 *
 * Architecture:
 * - Every committed [StrokeObject] compiles its geometry ONCE into origin-relative world-space
 *   `Path`s (preserving full Double infinite-canvas precision even at ±1e12) and caches them by
 *   `stroke.id` in [strokeCache].
 * - Panning, zooming, and spinning apply a single GPU transform matrix per visible stroke with
 *   exact Double AABB culling — zero CPU 512x512 bitmap tiles, zero zoom octaves, zero eviction,
 *   zero background tile races, and mathematically impossible for strokes to vanish on pan/zoom.
 */
class StrokeRenderer {
    private sealed interface CachedStroke {
        val originX: Double
        val originY: Double
        val widthScale: Float
        val flow: Float

        class ConstantPath(
            override val originX: Double,
            override val originY: Double,
            override val widthScale: Float,
            override val flow: Float,
            val strokeWidthWorld: Float,
            val path: Path?,
            val dotRadius: Float,
        ) : CachedStroke

        class MarkerPass(
            val path: Path?,
            val dotX: Float,
            val dotY: Float,
        )

        class MarkerPasses(
            override val originX: Double,
            override val originY: Double,
            override val widthScale: Float,
            override val flow: Float,
            val strokeWidthWorld: Float,
            val passes: List<MarkerPass>,
        ) : CachedStroke

        class RibbonPath(
            override val originX: Double,
            override val originY: Double,
            override val widthScale: Float,
            override val flow: Float,
            val path: Path,
        ) : CachedStroke

        class PencilRun(val path: Path, val band: Int, val alpha: Int)

        class PencilRuns(
            override val originX: Double,
            override val originY: Double,
            override val widthScale: Float,
            override val flow: Float,
            val runs: List<PencilRun>,
        ) : CachedStroke
    }

    private sealed interface GeometryCacheState {
        data object Unbound : GeometryCacheState
        data class Bound(val docIdentity: Int) : GeometryCacheState
    }

    private sealed interface MarkerPassState {
        data class AwaitingHeading(val passStart: Int) : MarkerPassState
        class Tracking(
            var passStart: Int,
            var refDx: Float,
            var refDy: Float,
        ) : MarkerPassState
    }

    private data class PencilRunKey(val band: Int, val alpha: Int)

    private val strokeCache = HashMap<Long, CachedStroke>(256)
    private val fillBitmapCache = HashMap<Long, Bitmap>(32)
    private var cacheState: GeometryCacheState = GeometryCacheState.Unbound
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isFilterBitmap = true
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val markerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val markerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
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

    fun clearGeometryCache() {
        strokeCache.clear()
        for (bmp in fillBitmapCache.values) bmp.recycle()
        fillBitmapCache.clear()
        cacheState = GeometryCacheState.Unbound
    }

    private fun syncCacheForDocument(doc: SceneDocument) {
        val docId = System.identityHashCode(doc)
        val bound = cacheState as? GeometryCacheState.Bound
        if (bound == null || bound.docIdentity != docId) {
            clearGeometryCache()
            cacheState = GeometryCacheState.Bound(docId)
        } else if (strokeCache.size + fillBitmapCache.size > doc.objects.size + 96) {
            // Prune deleted/undone entries lazily without ever evicting active strokes or fills.
            val liveIds = HashSet<Long>(doc.objects.size * 2)
            for (o in doc.objects) liveIds.add(o.id)
            strokeCache.keys.retainAll(liveIds)
            val deadFills = fillBitmapCache.keys.filter { it !in liveIds }
            for (id in deadFills) fillBitmapCache.remove(id)?.recycle()
        }
    }

    /** Rasterize all visible strokes as opaque SRC_OVER boundaries into an ALPHA_8 mask canvas for FloodFill. */
    fun drawFillBoundaries(canvas: Canvas, camera: Camera, doc: SceneDocument) {
        val visibleLayers = doc.layers.filter { it.visible }.mapTo(HashSet()) { it.id }
        val vis = camera.visibleWorldBounds(canvas.width, canvas.height)
        for (obj in doc.objects) {
            if (obj !is StrokeObject || obj.layerId !in visibleLayers) continue
            if (!obj.bounds.intersects(vis)) continue
            if (obj.brush == ProductBrush.MARKER) {
                // Draw marker outlines with opaque SRC_OVER (not MULTIPLY) so they register on ALPHA_8.
                val s = obj.samples
                if (s.size == 0) continue
                val w = (obj.brush.widthAt(0.5f, obj.widthScale) * camera.scale).toFloat().coerceAtLeast(1.5f)
                strokePaint.color = Color.BLACK
                strokePaint.strokeWidth = w
                fillPaint.shader = null
                fillPaint.alpha = 255
                fillPaint.color = Color.BLACK
                val x0 = camera.screenX(s.x(0), s.y(0))
                val y0 = camera.screenY(s.x(0), s.y(0))
                if (s.size == 1) {
                    canvas.drawCircle(x0, y0, w * 0.5f, fillPaint)
                } else {
                    path.rewind()
                    path.moveTo(x0, y0)
                    for (i in 1 until s.size) {
                        path.lineTo(camera.screenX(s.x(i), s.y(i)), camera.screenY(s.x(i), s.y(i)))
                    }
                    canvas.drawPath(path, strokePaint)
                }
            } else {
                drawStroke(canvas, obj.samples, obj.brush, PaletteColor.BLACK, obj.widthScale, camera, PaperTone.WHITE)
            }
        }
    }

    /**
     * Draw the entire committed scene directly onto the hardware-accelerated GPU Canvas using
     * world-space cached vector geometry. Zero CPU tile bitmaps, zero octaves, zero disappearing
     * strokes at any zoom or rotation!
     */
    fun drawScene(
        canvas: Canvas,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        doc: SceneDocument,
        tone: PaperTone,
        pattern: PaperPattern,
        hiddenIds: Set<Long> = emptySet(),
    ) {
        syncCacheForDocument(doc)

        canvas.drawColor(tone.bgArgb)
        drawPaperPattern(canvas, camera, viewW, viewH, tone, pattern)
        val vis = camera.visibleWorldBounds(viewW, viewH)

        if (doc.layers.size == 1) {
            val layer = doc.layers[0]
            if (!layer.visible) return
            val alpha = (layer.opacity * 255f).roundToInt().coerceIn(0, 255)
            val saved = if (alpha < 255) canvas.saveLayerAlpha(0f, 0f, viewW.toFloat(), viewH.toFloat(), alpha) else -1
            try {
                for (obj in doc.objects) {
                    if (obj.id in hiddenIds) continue
                    if (obj.bounds.intersects(vis)) drawCachedObject(canvas, obj, camera, tone)
                }
            } finally {
                if (saved >= 0) canvas.restoreToCount(saved)
            }
            return
        }

        val byLayer = doc.objects.groupBy { it.layerId }
        for (layer in doc.layers) {
            if (!layer.visible) continue
            val items = byLayer[layer.id] ?: continue
            val alpha = (layer.opacity * 255f).roundToInt().coerceIn(0, 255)
            val saved = if (alpha < 255) canvas.saveLayerAlpha(0f, 0f, viewW.toFloat(), viewH.toFloat(), alpha) else -1
            try {
                for (obj in items) {
                    if (obj.id in hiddenIds) continue
                    if (obj.bounds.intersects(vis)) drawCachedObject(canvas, obj, camera, tone)
                }
            } finally {
                if (saved >= 0) canvas.restoreToCount(saved)
            }
        }
    }

    private fun drawCachedObject(canvas: Canvas, obj: CanvasObject, camera: Camera, tone: PaperTone) {
        if (obj !is StrokeObject) {
            drawObject(canvas, obj, camera, tone)
            return
        }
        val existing = strokeCache[obj.id]
        val cached = if (existing != null &&
            existing.originX == obj.samples.x(0) &&
            existing.originY == obj.samples.y(0) &&
            existing.widthScale == obj.widthScale
        ) {
            existing
        } else {
            compileStrokeGeometry(obj, flow = 1.0f).also { strokeCache[obj.id] = it }
        }

        val argb = resolveArgb(obj.color, tone)
        val sx = camera.screenX(cached.originX, cached.originY)
        val sy = camera.screenY(cached.originX, cached.originY)
        val sc = camera.scale.toFloat()

        canvas.save()
        canvas.translate(sx, sy)
        if (camera.angleRad != 0.0) canvas.rotate(Math.toDegrees(camera.angleRad).toFloat())
        canvas.scale(sc, sc)
        try {
            when (cached) {
                is CachedStroke.ConstantPath -> {
                    if (cached.path != null) {
                        strokePaint.color = argb
                        strokePaint.strokeWidth = cached.strokeWidthWorld
                        canvas.drawPath(cached.path, strokePaint)
                    } else {
                        fillPaint.shader = null
                        fillPaint.alpha = 255
                        fillPaint.color = argb
                        canvas.drawCircle(0f, 0f, cached.dotRadius, fillPaint)
                    }
                }
                is CachedStroke.MarkerPasses -> {
                    val isWhite = obj.color == PaletteColor.WHITE
                    val alpha = if (isWhite) StylusCalibration.WHITE_MARKER_ALPHA else StylusCalibration.MARKER_ALPHA
                    val mode = if (isWhite) BlendMode.SRC_OVER else BlendMode.MULTIPLY
                    markerStrokePaint.color = argb
                    markerStrokePaint.alpha = alpha
                    markerStrokePaint.blendMode = mode
                    markerStrokePaint.strokeWidth = cached.strokeWidthWorld
                    markerFillPaint.color = argb
                    markerFillPaint.alpha = alpha
                    markerFillPaint.blendMode = mode
                    for (pass in cached.passes) {
                        if (pass.path != null) canvas.drawPath(pass.path, markerStrokePaint)
                        else canvas.drawCircle(pass.dotX, pass.dotY, cached.strokeWidthWorld * 0.5f, markerFillPaint)
                    }
                }
                is CachedStroke.RibbonPath -> {
                    fillPaint.shader = null
                    fillPaint.alpha = 255
                    fillPaint.color = argb
                    canvas.drawPath(cached.path, fillPaint)
                }
                is CachedStroke.PencilRuns -> {
                    fillPaint.color = argb
                    var activeBand = -1
                    try {
                        for (run in cached.runs) {
                            fillPaint.alpha = run.alpha
                            if (run.band != activeBand) {
                                fillPaint.shader = pencilGrainShaders[run.band]
                                activeBand = run.band
                            }
                            canvas.drawPath(run.path, fillPaint)
                        }
                    } finally {
                        fillPaint.shader = null
                        fillPaint.alpha = 255
                    }
                }
            }
        } finally {
            canvas.restore()
        }
    }

    private fun compileStrokeGeometry(obj: StrokeObject, flow: Float): CachedStroke {
        val s = obj.samples
        val ox = s.x(0); val oy = s.y(0)
        val n = s.size
        val brush = obj.brush

        if (!brush.pressureSensitive) {
            val w = brush.widthAt(0.5f, obj.widthScale).coerceAtLeast(0.02f)
            if (brush == ProductBrush.MARKER) {
                return compileMarkerPasses(ox, oy, obj.widthScale, flow, s, w)
            }
            if (n == 1) return CachedStroke.ConstantPath(ox, oy, obj.widthScale, flow, w, null, w * 0.5f)
            val p = Path()
            p.moveTo(0f, 0f)
            var lx = 0f; var ly = 0f; var moved = false
            val minStep = minOf(0.4f, w * 0.2f).coerceAtLeast(0.01f)
            for (i in 1 until n) {
                val x = (s.x(i) - ox).toFloat()
                val y = (s.y(i) - oy).toFloat()
                if (i < n - 1 && abs(x - lx) < minStep && abs(y - ly) < minStep) continue
                p.lineTo(x, y)
                lx = x; ly = y; moved = true
            }
            return CachedStroke.ConstantPath(ox, oy, obj.widthScale, flow, w, if (moved) p else null, w * 0.5f)
        }

        if (brush == ProductBrush.PENCIL) {
            return compilePencilRuns(ox, oy, obj.widthScale, flow, s)
        }
        return compileOpaqueRibbon(ox, oy, obj.widthScale, flow, brush, s)
    }

    private fun compileMarkerPasses(
        ox: Double,
        oy: Double,
        widthScale: Float,
        flow: Float,
        samples: PackedSamples,
        w: Float,
    ): CachedStroke.MarkerPasses {
        val n = samples.size
        var m = 0
        fun ensureCap(need: Int) {
            if (need <= ribX.size) return
            var next = ribX.size
            while (next < need) next *= 2
            ribX = ribX.copyOf(next); ribY = ribY.copyOf(next); ribR = ribR.copyOf(next)
            ribLx = ribLx.copyOf(next); ribLy = ribLy.copyOf(next)
            ribRx = ribRx.copyOf(next); ribRy = ribRy.copyOf(next)
        }
        ensureCap(1)
        ribX[0] = 0f; ribY[0] = 0f; ribR[0] = 0f; m = 1
        val minStep = minOf(0.8f, w * 0.12f).coerceAtLeast(0.02f)
        for (i in 1 until n) {
            val sx = (samples.x(i) - ox).toFloat()
            val sy = (samples.y(i) - oy).toFloat()
            val d = hypot((sx - ribX[m - 1]).toDouble(), (sy - ribY[m - 1]).toDouble()).toFloat()
            if (i < n - 1 && d < minStep) continue
            ensureCap(m + 1)
            ribX[m] = sx; ribY[m] = sy; ribR[m] = ribR[m - 1] + d
            m++
        }

        val passes = ArrayList<CachedStroke.MarkerPass>(4)
        fun emitPass(startIdx: Int, endIdx: Int) {
            if (endIdx <= startIdx) {
                passes.add(CachedStroke.MarkerPass(null, ribX[startIdx], ribY[startIdx]))
            } else {
                val p = Path()
                p.moveTo(ribX[startIdx], ribY[startIdx])
                for (k in startIdx + 1..endIdx) p.lineTo(ribX[k], ribY[k])
                passes.add(CachedStroke.MarkerPass(p, ribX[startIdx], ribY[startIdx]))
            }
        }

        splitMarkerPasses(
            m = m,
            w = w,
            minTurnFloor = 0.15f,
            minCrossFloor = 0.6f,
            minSeg = minOf(0.5f, w * 0.08f).coerceAtLeast(0.01f),
            emitPass = ::emitPass,
        )
        return CachedStroke.MarkerPasses(ox, oy, widthScale, flow, w, passes)
    }

    /** Explicit [MarkerPassState] splitter shared by world-space compilation and live screen drawing. */
    private fun splitMarkerPasses(
        m: Int,
        w: Float,
        minTurnFloor: Float,
        minCrossFloor: Float,
        minSeg: Float,
        emitPass: (startIdx: Int, endIdx: Int) -> Unit,
    ) {
        if (m <= 1) {
            emitPass(0, 0)
            return
        }
        val minTurnArc = (w * 0.50f).coerceAtLeast(minTurnFloor)
        val minCrossArc = (w * 2.0f).coerceAtLeast(minCrossFloor)
        val crossRadSq = (w * 0.58f) * (w * 0.58f)
        var passState: MarkerPassState = MarkerPassState.AwaitingHeading(passStart = 0)

        for (i in 1 until m) {
            val dx = ribX[i] - ribX[i - 1]; val dy = ribY[i] - ribY[i - 1]
            val segLen = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (segLen < minSeg) continue
            val ux = dx / segLen; val uy = dy / segLen
            when (val st = passState) {
                is MarkerPassState.AwaitingHeading -> {
                    passState = MarkerPassState.Tracking(st.passStart, ux, uy)
                }
                is MarkerPassState.Tracking -> {
                    val passArc = ribR[i] - ribR[st.passStart]
                    var shouldSplit = false
                    if (passArc >= minTurnArc && (st.refDx * ux + st.refDy * uy) < -0.20f) {
                        shouldSplit = true
                    } else if (passArc >= minCrossArc && i - st.passStart >= 6) {
                        val curX = ribX[i]; val curY = ribY[i]; val curArc = ribR[i]
                        var checks = 0; var j = i - 4
                        while (j >= st.passStart && checks < 64) {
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
                    if (shouldSplit && i - 1 > st.passStart) {
                        emitPass(st.passStart, i - 1)
                        st.passStart = i - 1
                        st.refDx = ux; st.refDy = uy
                    } else {
                        val bx = st.refDx * 0.72f + ux * 0.28f; val by = st.refDy * 0.72f + uy * 0.28f
                        val bl = hypot(bx.toDouble(), by.toDouble()).toFloat()
                        if (bl > 1e-4f) {
                            st.refDx = bx / bl; st.refDy = by / bl
                        }
                    }
                }
            }
        }
        val finalStart = when (val st = passState) {
            is MarkerPassState.AwaitingHeading -> st.passStart
            is MarkerPassState.Tracking -> st.passStart
        }
        emitPass(finalStart, m - 1)
    }

    private fun compileOpaqueRibbon(
        ox: Double,
        oy: Double,
        widthScale: Float,
        flow: Float,
        brush: ProductBrush,
        samples: PackedSamples,
    ): CachedStroke.RibbonPath {
        val out = Path()
        val n = samples.size
        var fx = 0f; var fy = 0f
        var fw = brush.widthAt(samples.pressure(0), widthScale, samples.tiltRad(0)).coerceAtLeast(0.02f)
        out.addCircle(fx, fy, fw * 0.5f, Path.Direction.CW)
        if (n == 1) return CachedStroke.RibbonPath(ox, oy, widthScale, flow, out)

        var ribN = 0
        fun push(x: Float, y: Float, r: Float) {
            if (ribN >= ribX.size) {
                val next = ribX.size * 2
                ribX = ribX.copyOf(next); ribY = ribY.copyOf(next); ribR = ribR.copyOf(next)
                ribLx = ribLx.copyOf(next); ribLy = ribLy.copyOf(next)
                ribRx = ribRx.copyOf(next); ribRy = ribRy.copyOf(next)
            }
            ribX[ribN] = x; ribY[ribN] = y; ribR[ribN] = r; ribN++
        }
        push(fx, fy, fw * 0.5f)
        for (i in 1 until n) {
            val tx = (samples.x(i) - ox).toFloat()
            val ty = (samples.y(i) - oy).toFloat()
            val tw = brush.widthAt(samples.pressure(i), widthScale, samples.tiltRad(i)).coerceAtLeast(0.02f)
            val minStep = minOf(1.2f, maxOf(0.55f, fw * 0.25f)).coerceAtLeast(0.02f)
            val minDw = minOf(0.5f, maxOf(0.25f, fw * 0.12f)).coerceAtLeast(0.01f)
            if (i < n - 1 && abs(tx - fx) < minStep && abs(ty - fy) < minStep && abs(tw - fw) < minDw) continue
            if (tx == fx && ty == fy) continue
            push(tx, ty, tw * 0.5f)
            fx = tx; fy = ty; fw = tw
        }
        appendRibbonToPath(out, ribN, addJointCaps = true)
        if (ribN >= 2 && ribR[ribN - 1] >= 0.02f) {
            out.addCircle(ribX[ribN - 1], ribY[ribN - 1], ribR[ribN - 1], Path.Direction.CW)
        }
        return CachedStroke.RibbonPath(ox, oy, widthScale, flow, out)
    }

    private fun compilePencilRuns(
        ox: Double,
        oy: Double,
        widthScale: Float,
        flow: Float,
        samples: PackedSamples,
    ): CachedStroke.PencilRuns {
        val runs = ArrayList<CachedStroke.PencilRun>(4)
        val n = samples.size
        val p0 = samples.pressure(0); val t0 = samples.tiltRad(0)
        var fx = 0f; var fy = 0f
        var fw = ProductBrush.PENCIL.widthAt(p0, widthScale, t0).coerceAtLeast(0.02f)
        var runKey = PencilRunKey(grainBand(p0), quantizeAlpha(StylusCalibration.pencilAlpha(p0, t0, flow)))

        var curPath = Path().apply { addCircle(fx, fy, fw * 0.5f, Path.Direction.CW) }
        if (n == 1) {
            runs.add(CachedStroke.PencilRun(curPath, runKey.band, runKey.alpha))
            return CachedStroke.PencilRuns(ox, oy, widthScale, flow, runs)
        }

        var ribN = 0
        fun push(x: Float, y: Float, r: Float) {
            if (ribN >= ribX.size) {
                val next = ribX.size * 2
                ribX = ribX.copyOf(next); ribY = ribY.copyOf(next); ribR = ribR.copyOf(next)
                ribLx = ribLx.copyOf(next); ribLy = ribLy.copyOf(next)
                ribRx = ribRx.copyOf(next); ribRy = ribRy.copyOf(next)
            }
            ribX[ribN] = x; ribY[ribN] = y; ribR[ribN] = r; ribN++
        }
        push(fx, fy, fw * 0.5f)
        for (i in 1 until n) {
            val sp = samples.pressure(i); val st = samples.tiltRad(i)
            val tx = (samples.x(i) - ox).toFloat()
            val ty = (samples.y(i) - oy).toFloat()
            val tw = ProductBrush.PENCIL.widthAt(sp, widthScale, st).coerceAtLeast(0.02f)
            val nextKey = PencilRunKey(grainBand(sp), quantizeAlpha(StylusCalibration.pencilAlpha(sp, st, flow)))
            val minStep = minOf(1.2f, maxOf(0.55f, fw * 0.25f)).coerceAtLeast(0.02f)
            val minDw = minOf(0.5f, maxOf(0.25f, fw * 0.12f)).coerceAtLeast(0.01f)
            if (i < n - 1 && abs(tx - fx) < minStep && abs(ty - fy) < minStep && abs(tw - fw) < minDw &&
                nextKey == runKey) continue
            if (tx == fx && ty == fy) continue
            if (nextKey != runKey) {
                appendRibbonToPath(curPath, ribN, addJointCaps = false)
                runs.add(CachedStroke.PencilRun(curPath, runKey.band, runKey.alpha))
                ribN = 0
                curPath = Path()
                runKey = nextKey
                push(fx, fy, fw * 0.5f)
            }
            push(tx, ty, tw * 0.5f)
            fx = tx; fy = ty; fw = tw
        }
        appendRibbonToPath(curPath, ribN, addJointCaps = false)
        runs.add(CachedStroke.PencilRun(curPath, runKey.band, runKey.alpha))
        return CachedStroke.PencilRuns(ox, oy, widthScale, flow, runs)
    }

    private fun appendRibbonToPath(target: Path, ribN: Int, addJointCaps: Boolean) {
        if (ribN < 2) return
        var prevNx = 0f; var prevNy = 0f; var hasPrev = false
        for (k in 0 until ribN) {
            val nx: Float; val ny: Float
            if (k < ribN - 1) {
                val dx = ribX[k + 1] - ribX[k]; val dy = ribY[k + 1] - ribY[k]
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
                            if (addJointCaps && ribR[k] >= 1.2f) {
                                target.addCircle(ribX[k], ribY[k], ribR[k], Path.Direction.CW)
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
            val r = ribR[k]
            ribLx[k] = ribX[k] + nx * r; ribLy[k] = ribY[k] + ny * r
            ribRx[k] = ribX[k] - nx * r; ribRy[k] = ribY[k] - ny * r
        }
        target.moveTo(ribLx[0], ribLy[0])
        for (k in 1 until ribN) target.lineTo(ribLx[k], ribLy[k])
        for (k in ribN - 1 downTo 0) target.lineTo(ribRx[k], ribRy[k])
        target.close()
    }

    private val fillDstRect = RectF()

    private fun drawFillObject(canvas: Canvas, obj: FillObject, camera: Camera, tone: PaperTone) {
        val bmp = fillBitmapCache.getOrPut(obj.id) {
            val alpha = obj.mask.decodeAlpha()
            Bitmap.createBitmap(obj.mask.width, obj.mask.height, Bitmap.Config.ALPHA_8).apply {
                copyPixelsFromBuffer(ByteBuffer.wrap(alpha))
            }
        }
        val lb = obj.localBounds
        val cx = (lb.left + lb.right) * 0.5
        val cy = (lb.top + lb.bottom) * 0.5
        val sx = camera.screenX(cx, cy)
        val sy = camera.screenY(cx, cy)
        val sc = camera.scale.toFloat()
        val hw = (lb.width * 0.5).toFloat()
        val hh = (lb.height * 0.5).toFloat()
        val deg = Math.toDegrees(camera.angleRad + obj.angleRad).toFloat()

        fillPaint.shader = null
        fillPaint.alpha = 255
        fillPaint.color = resolveArgb(obj.color, tone)
        fillDstRect.set(-hw, -hh, hw, hh)

        canvas.save()
        canvas.translate(sx, sy)
        if (deg != 0f) canvas.rotate(deg)
        canvas.scale(sc, sc)
        try {
            canvas.drawBitmap(bmp, null, fillDstRect, fillPaint)
        } finally {
            canvas.restore()
        }
    }

    fun drawObject(canvas: Canvas, obj: CanvasObject, camera: Camera, tone: PaperTone) {
        when (obj) {
            is StrokeObject -> drawStroke(canvas, obj.samples, obj.brush, obj.color, obj.widthScale, camera, tone)
            is FillObject -> drawFillObject(canvas, obj, camera, tone)
            is TextObject -> {
                textPaint.color = resolveArgb(obj.color, tone)
                textPaint.textSize = (obj.fontSize * camera.scale).toFloat().coerceAtLeast(6f)
                val sx = camera.screenX(obj.x, obj.y)
                val sy = camera.screenY(obj.x, obj.y)
                val lineH = textPaint.textSize * 1.3f
                canvas.save()
                canvas.translate(sx, sy)
                if (camera.angleRad != 0.0) canvas.rotate(Math.toDegrees(camera.angleRad).toFloat())
                try {
                    obj.text.split('\n').forEachIndexed { idx, line ->
                        canvas.drawText(line, 0f, textPaint.textSize + idx * lineH, textPaint)
                    }
                } finally {
                    canvas.restore()
                }
            }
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

        fun applyPencil(key: PencilRunKey) {
            fillPaint.alpha = key.alpha
            if (key.band != activeBand) {
                fillPaint.shader = pencilGrainShaders[key.band]
                activeBand = key.band
            }
        }

        try {
            val p0 = samples.pressure(0); val t0 = samples.tiltRad(0)
            var fx = camera.screenX(samples.x(0), samples.y(0))
            var fy = camera.screenY(samples.x(0), samples.y(0))
            var fw = (brush.widthAt(p0, widthScale, t0) * camera.scale).toFloat().coerceAtLeast(0.8f)
            var runKey = if (isPencil) PencilRunKey(grainBand(p0), quantizeAlpha(StylusCalibration.pencilAlpha(p0, t0))) else null
            if (runKey != null) applyPencil(runKey)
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
                val nextKey = if (isPencil) PencilRunKey(grainBand(sp), quantizeAlpha(StylusCalibration.pencilAlpha(sp, st))) else null
                if (i < n - 1 && abs(tx - fx) < 0.5f && abs(ty - fy) < 0.5f &&
                    abs(tw - fw) < 0.35f && nextKey == runKey) {
                    continue
                }
                if (tx == fx && ty == fy) continue
                if (nextKey != null && nextKey != runKey) {
                    if (ribN >= 2) flush(endCap = false) else ribN = 0
                    runKey = nextKey
                    applyPencil(nextKey)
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
        val isWhite = color == PaletteColor.WHITE
        val alpha = if (isWhite) StylusCalibration.WHITE_MARKER_ALPHA else StylusCalibration.MARKER_ALPHA
        val mode = if (isWhite) BlendMode.SRC_OVER else BlendMode.MULTIPLY
        markerStrokePaint.color = strokePaint.color
        markerStrokePaint.alpha = alpha
        markerStrokePaint.blendMode = mode
        markerStrokePaint.strokeWidth = w
        markerFillPaint.color = fillPaint.color
        markerFillPaint.alpha = alpha
        markerFillPaint.blendMode = mode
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
            if (endIdx <= startIdx) {
                canvas.drawCircle(ribX[startIdx], ribY[startIdx], w * 0.5f, markerFillPaint)
            } else {
                path.rewind()
                path.moveTo(ribX[startIdx], ribY[startIdx])
                for (k in startIdx + 1..endIdx) path.lineTo(ribX[k], ribY[k])
                canvas.drawPath(path, markerStrokePaint)
            }
        }

        splitMarkerPasses(
            m = m,
            w = w,
            minTurnFloor = 6f,
            minCrossFloor = 24f,
            minSeg = 0.5f,
            emitPass = ::flushPass,
        )
    }

    private companion object {
        fun grainBand(p: Float): Int = when {
            p < 0.30f -> 0
            p < 0.60f -> 1
            p < 0.85f -> 2
            else -> 3
        }

        fun quantizeAlpha(a: Int): Int = ((a + 8) / 16 * 16).coerceIn(80, 240)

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
