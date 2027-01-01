package org.sketchfield.platform.android

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import java.nio.ByteBuffer
import kotlin.math.floor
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
import org.sketchfield.v2.ink.LineStyle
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
    private sealed interface GeometryCacheState {
        data object Unbound : GeometryCacheState
        data class Bound(val docIdentity: Int) : GeometryCacheState
    }

    private val geometryCompiler = StrokeGeometryCompiler()
    private val fillBitmapCache = FillBitmapCache()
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
    private val fillDstRect = RectF()
    private var gridCoords = FloatArray(0)

    private fun ensureGridCoords(needed: Int): FloatArray {
        if (gridCoords.size < needed) {
            gridCoords = FloatArray(maxOf(needed, gridCoords.size * 2))
        }
        return gridCoords
    }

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
                val nx = x1 - x0 + 1L
                val ny = y1 - y0 + 1L
                if (nx <= 0L || ny <= 0L || nx * ny > 6000L) return
                val r = (1.6f * (camera.scale.coerceIn(0.6, 1.8)).toFloat()).coerceIn(1.1f, 2.8f)
                gridPaint.strokeCap = Paint.Cap.ROUND
                gridPaint.strokeWidth = r * 2f
                val pts = ensureGridCoords((nx * ny).toInt() * 2)
                var count = 0
                for (iy in y0..y1) {
                    val wy = iy * spacing
                    for (ix in x0..x1) {
                        val wx = ix * spacing
                        pts[count++] = camera.screenX(wx, wy)
                        pts[count++] = camera.screenY(wx, wy)
                    }
                }
                if (count > 0) canvas.drawPoints(pts, 0, count, gridPaint)
            }
            PaperPattern.SQUARE -> {
                val x0 = floor(vis.left / spacing).toLong()
                val x1 = floor(vis.right / spacing).toLong()
                val y0 = floor(vis.top / spacing).toLong()
                val y1 = floor(vis.bottom / spacing).toLong()
                if ((x1 - x0) + (y1 - y0) > 400L) return
                val nx = (x1 - x0 + 1L).coerceAtLeast(0L).toInt()
                val ny = (y1 - y0 + 1L).coerceAtLeast(0L).toInt()
                val totalLines = nx + ny
                if (totalLines <= 0) return
                gridPaint.strokeCap = Paint.Cap.BUTT
                val pts = ensureGridCoords(totalLines * 4)
                var count = 0
                for (ix in x0..x1) {
                    val wx = ix * spacing
                    pts[count++] = camera.screenX(wx, vis.top)
                    pts[count++] = camera.screenY(wx, vis.top)
                    pts[count++] = camera.screenX(wx, vis.bottom)
                    pts[count++] = camera.screenY(wx, vis.bottom)
                }
                for (iy in y0..y1) {
                    val wy = iy * spacing
                    pts[count++] = camera.screenX(vis.left, wy)
                    pts[count++] = camera.screenY(vis.left, wy)
                    pts[count++] = camera.screenX(vis.right, wy)
                    pts[count++] = camera.screenY(vis.right, wy)
                }
                if (count > 0) canvas.drawLines(pts, 0, count, gridPaint)
            }
            PaperPattern.ISOMETRIC_30 -> {
                // Classic industrial design 30-degree isometric axes: vertical + (+30 deg) + (-30 deg).
                val vStep = spacing * 0.8660254 // cos(30 deg)
                val tan30 = 0.57735027
                val vx0 = floor(vis.left / vStep).toLong()
                val vx1 = floor(vis.right / vStep).toLong()
                val spanX = vis.right - vis.left
                val minC1 = floor((vis.top - tan30 * vis.right) / spacing).toLong()
                val maxC1 = floor((vis.bottom - tan30 * vis.left) / spacing).toLong()
                val minC2 = floor((vis.top + tan30 * vis.left) / spacing).toLong()
                val maxC2 = floor((vis.bottom + tan30 * vis.right) / spacing).toLong()
                val nV = if (vx1 >= vx0 && vx1 - vx0 <= 220L) (vx1 - vx0 + 1L).toInt() else 0
                val n1 = if (maxC1 >= minC1 && maxC1 - minC1 <= 260L) (maxC1 - minC1 + 1L).toInt() else 0
                val n2 = if (spanX > 0.0 && maxC2 >= minC2 && maxC2 - minC2 <= 260L) (maxC2 - minC2 + 1L).toInt() else 0
                val totalLines = nV + n1 + n2
                if (totalLines <= 0) return
                gridPaint.strokeCap = Paint.Cap.BUTT
                val pts = ensureGridCoords(totalLines * 4)
                var count = 0
                if (nV > 0) {
                    for (ix in vx0..vx1) {
                        val wx = ix * vStep
                        pts[count++] = camera.screenX(wx, vis.top)
                        pts[count++] = camera.screenY(wx, vis.top)
                        pts[count++] = camera.screenX(wx, vis.bottom)
                        pts[count++] = camera.screenY(wx, vis.bottom)
                    }
                }
                // Sloped lines: y - tan30 * x = k * spacing  and  y + tan30 * x = k * spacing
                if (n1 > 0) {
                    for (k in minC1..maxC1) {
                        val c = k * spacing
                        val yL = c + tan30 * vis.left
                        val yR = c + tan30 * vis.right
                        pts[count++] = camera.screenX(vis.left, yL)
                        pts[count++] = camera.screenY(vis.left, yL)
                        pts[count++] = camera.screenX(vis.right, yR)
                        pts[count++] = camera.screenY(vis.right, yR)
                    }
                }
                if (n2 > 0) {
                    for (k in minC2..maxC2) {
                        val c = k * spacing
                        val yL = c - tan30 * vis.left
                        val yR = c - tan30 * vis.right
                        pts[count++] = camera.screenX(vis.left, yL)
                        pts[count++] = camera.screenY(vis.left, yL)
                        pts[count++] = camera.screenX(vis.right, yR)
                        pts[count++] = camera.screenY(vis.right, yR)
                    }
                }
                if (count > 0) canvas.drawLines(pts, 0, count, gridPaint)
            }
        }
    }

    fun clearGeometryCache() {
        geometryCompiler.clear()
        fillBitmapCache.clear()
        cacheState = GeometryCacheState.Unbound
    }

    private fun syncCacheForObjects(docIdentity: Int, objects: List<CanvasObject>) {
        val bound = cacheState as? GeometryCacheState.Bound
        if (bound == null || bound.docIdentity != docIdentity) {
            clearGeometryCache()
            cacheState = GeometryCacheState.Bound(docIdentity)
        } else if (geometryCompiler.size > objects.size + 96 || fillBitmapCache.shouldPrune()) {
            // Prune deleted/undone entries lazily without ever evicting active strokes.
            val liveIds = HashSet<Long>(objects.size * 2)
            for (o in objects) liveIds.add(o.id)
            if (geometryCompiler.size > objects.size + 96) {
                geometryCompiler.pruneDead(liveIds)
            }
            fillBitmapCache.pruneDead(liveIds)
        }
    }

    private fun syncCacheForDocument(doc: SceneDocument) {
        syncCacheForObjects(System.identityHashCode(doc), doc.objects)
    }

    /** Rasterize all visible strokes as solid, pinhole-free opaque boundaries into an ALPHA_8 mask canvas for FloodFill. */
    fun drawFillBoundaries(canvas: Canvas, camera: Camera, doc: SceneDocument) {
        drawFillBoundaries(canvas, camera, doc.snapshot(), System.identityHashCode(doc))
    }

    /** Thread-safe snapshot overload used by the background fill worker's private [StrokeRenderer]. */
    fun drawFillBoundaries(canvas: Canvas, camera: Camera, snapshot: SceneDocument.Snapshot, docIdentity: Int) {
        syncCacheForObjects(docIdentity, snapshot.objects)
        val visibleLayers = snapshot.layers.filter { it.visible }.mapTo(HashSet()) { it.id }
        val vis = camera.visibleWorldBounds(canvas.width, canvas.height)
        val sc = camera.scale.toFloat()
        val minWorldStroke = if (sc > 1e-4f) 0.8f / sc else 0.8f
        val rotDeg = if (camera.angleRad != 0.0) Math.toDegrees(camera.angleRad).toFloat() else 0f
        val camLeft = camera.left
        val camTop = camera.top

        fillPaint.shader = null
        fillPaint.alpha = 255
        fillPaint.color = Color.BLACK
        strokePaint.color = Color.BLACK

        val camSaved = canvas.save()
        if (rotDeg != 0f) canvas.rotate(rotDeg)
        canvas.scale(sc, sc)
        try {
            for (obj in snapshot.objects) {
                if (obj !is StrokeObject || obj.layerId !in visibleLayers) continue
                if (!obj.bounds.intersects(vis)) continue
                val cached = geometryCompiler.getOrCompile(obj)
                canvas.save()
                canvas.translate((cached.originX - camLeft).toFloat(), (cached.originY - camTop).toFloat())
                try {
                    when (cached) {
                        is StrokeGeometryCompiler.CachedStroke.ConstantPath -> {
                            val w = maxOf(cached.strokeWidthWorld, minWorldStroke)
                            if (cached.path != null) {
                                strokePaint.strokeWidth = w
                                canvas.drawPath(cached.path, strokePaint)
                            } else {
                                canvas.drawCircle(0f, 0f, maxOf(cached.dotRadius, w * 0.5f), fillPaint)
                            }
                        }
                        is StrokeGeometryCompiler.CachedStroke.MarkerPasses -> {
                            val w = maxOf(cached.strokeWidthWorld, minWorldStroke)
                            strokePaint.strokeWidth = w
                            for (pass in cached.passes) {
                                if (pass.path != null) canvas.drawPath(pass.path, strokePaint)
                                else canvas.drawCircle(pass.dotX, pass.dotY, w * 0.5f, fillPaint)
                            }
                        }
                        is StrokeGeometryCompiler.CachedStroke.RibbonPath -> {
                            canvas.drawPath(cached.path, fillPaint)
                        }
                        is StrokeGeometryCompiler.CachedStroke.NativePencilTextures -> {
                            val w = maxOf(cached.avgWidthWorld, minWorldStroke)
                            if (cached.centerPath != null) {
                                strokePaint.strokeWidth = w
                                canvas.drawPath(cached.centerPath, strokePaint)
                            } else {
                                canvas.drawCircle(0f, 0f, w * 0.5f, fillPaint)
                            }
                        }
                        is StrokeGeometryCompiler.CachedStroke.PencilDabs -> {
                            val w = maxOf(cached.avgWidthWorld, minWorldStroke)
                            if (cached.centerPath != null) {
                                strokePaint.strokeWidth = w
                                canvas.drawPath(cached.centerPath, strokePaint)
                            } else {
                                canvas.drawCircle(0f, 0f, w * 0.5f, fillPaint)
                            }
                        }
                        is StrokeGeometryCompiler.CachedStroke.DashedPath -> {
                            val w = maxOf(cached.strokeWidthWorld, minWorldStroke)
                            if (cached.path != null) {
                                strokePaint.strokeWidth = w
                                canvas.drawPath(cached.path, strokePaint)
                            } else {
                                canvas.drawCircle(0f, 0f, maxOf(cached.dotRadius, w * 0.5f), fillPaint)
                            }
                        }
                        is StrokeGeometryCompiler.CachedStroke.DottedPath -> {
                            canvas.drawPath(cached.path, fillPaint)
                        }
                    }
                } finally {
                    canvas.restore()
                }
            }
        } finally {
            canvas.restoreToCount(camSaved)
        }
    }

    /**
     * Draw the entire committed scene directly onto the hardware-accelerated GPU Canvas using
     * world-space cached vector geometry. Zero CPU tile bitmaps, zero octaves, zero disappearing
     * strokes at any zoom or rotation!
     */
    /**
     * Draw the committed scene (or a z-order slice of it for cached multi-layer backdrops).
     * - [onlyBackdropBeforeTopStrokes]: draws paper + grid + all visible layers below the top
     *   visible layer + all [FillObject]s on the top visible layer.
     * - [onlyTopLayerNonFills]: skips paper/grid and draws only non-fill objects on the top
     *   visible layer (composited on top of a cached [onlyBackdropBeforeTopStrokes] bitmap).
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
        clipWorldBounds: WorldBounds? = null,
        onlyTopLayerNonFills: Boolean = false,
        onlyBackdropBeforeTopStrokes: Boolean = false,
    ) {
        syncCacheForDocument(doc)

        if (!onlyTopLayerNonFills) {
            canvas.drawColor(tone.bgArgb)
            drawPaperPattern(canvas, camera, viewW, viewH, tone, pattern)
        }
        val queryBounds = clipWorldBounds ?: camera.visibleWorldBounds(viewW, viewH)
        val visibleCandidates = doc.queryBounds(queryBounds)
        val topVisibleLayerId = doc.layers.lastOrNull { it.visible }?.id

        fun shouldDraw(layerId: Long, obj: CanvasObject): Boolean {
            if (obj.id in hiddenIds) return false
            if (onlyBackdropBeforeTopStrokes) {
                return layerId != topVisibleLayerId || obj is FillObject
            }
            if (onlyTopLayerNonFills) {
                return layerId == topVisibleLayerId && obj !is FillObject
            }
            return true
        }

        val layerL: Float
        val layerT: Float
        val layerR: Float
        val layerB: Float
        if (clipWorldBounds != null) {
            val x0 = camera.screenX(clipWorldBounds.left, clipWorldBounds.top)
            val y0 = camera.screenY(clipWorldBounds.left, clipWorldBounds.top)
            val x1 = camera.screenX(clipWorldBounds.right, clipWorldBounds.top)
            val y1 = camera.screenY(clipWorldBounds.right, clipWorldBounds.top)
            val x2 = camera.screenX(clipWorldBounds.left, clipWorldBounds.bottom)
            val y2 = camera.screenY(clipWorldBounds.left, clipWorldBounds.bottom)
            val x3 = camera.screenX(clipWorldBounds.right, clipWorldBounds.bottom)
            val y3 = camera.screenY(clipWorldBounds.right, clipWorldBounds.bottom)
            layerL = minOf(x0, x1, x2, x3).coerceIn(0f, viewW.toFloat())
            layerT = minOf(y0, y1, y2, y3).coerceIn(0f, viewH.toFloat())
            layerR = maxOf(x0, x1, x2, x3).coerceIn(layerL, viewW.toFloat())
            layerB = maxOf(y0, y1, y2, y3).coerceIn(layerT, viewH.toFloat())
        } else {
            layerL = 0f
            layerT = 0f
            layerR = viewW.toFloat()
            layerB = viewH.toFloat()
        }

        val sc = camera.scale.toFloat()
        val invSc = if (sc > 1e-6f) 1f / sc else 1f
        val rotDeg = if (camera.angleRad != 0.0) Math.toDegrees(camera.angleRad).toFloat() else 0f
        val camLeft = camera.left
        val camTop = camera.top

        if (doc.layers.size == 1) {
            val layer = doc.layers[0]
            if (!layer.visible) return
            val alpha = (layer.opacity * 255f).roundToInt().coerceIn(0, 255)
            val saved = if (alpha < 255) {
                if (layerR <= layerL || layerB <= layerT) return
                canvas.saveLayerAlpha(layerL, layerT, layerR, layerB, alpha)
            } else -1
            try {
                val camSaved = canvas.save()
                if (rotDeg != 0f) canvas.rotate(rotDeg)
                canvas.scale(sc, sc)
                try {
                    for (obj in visibleCandidates) {
                        if (!shouldDraw(layer.id, obj)) continue
                        drawHoistedObject(canvas, obj, camLeft, camTop, camera.scale, invSc, tone, useCache = true)
                    }
                } finally {
                    canvas.restoreToCount(camSaved)
                }
            } finally {
                if (saved >= 0) canvas.restoreToCount(saved)
            }
            return
        }

        val byLayer = visibleCandidates.groupBy { it.layerId }
        for (layer in doc.layers) {
            if (!layer.visible) continue
            if (onlyTopLayerNonFills && layer.id != topVisibleLayerId) continue
            val items = byLayer[layer.id] ?: continue
            val alpha = (layer.opacity * 255f).roundToInt().coerceIn(0, 255)
            val saved = if (alpha < 255) {
                if (layerR <= layerL || layerB <= layerT) continue
                canvas.saveLayerAlpha(layerL, layerT, layerR, layerB, alpha)
            } else -1
            try {
                val camSaved = canvas.save()
                if (rotDeg != 0f) canvas.rotate(rotDeg)
                canvas.scale(sc, sc)
                try {
                    for (obj in items) {
                        if (!shouldDraw(layer.id, obj)) continue
                        drawHoistedObject(canvas, obj, camLeft, camTop, camera.scale, invSc, tone, useCache = true)
                    }
                } finally {
                    canvas.restoreToCount(camSaved)
                }
            } finally {
                if (saved >= 0) canvas.restoreToCount(saved)
            }
        }
    }

    /** Draw a single committed object using cached stroke geometry (for incremental bitmap appends). */
    fun drawCommittedObject(canvas: Canvas, obj: CanvasObject, camera: Camera, tone: PaperTone) {
        drawCachedObject(canvas, obj, camera, tone)
    }

    private fun drawCachedObject(canvas: Canvas, obj: CanvasObject, camera: Camera, tone: PaperTone) {
        if (obj !is StrokeObject) {
            drawObject(canvas, obj, camera, tone)
            return
        }
        val argb = resolveArgb(obj.color, tone)
        drawCompiledStroke(canvas, geometryCompiler.getOrCompile(obj, argb), obj.color, camera, tone, strokeId = obj.id)
    }

    /**
     * Draw an object onto a [canvas] whose frame-constant camera rotation & scale have already
     * been hoisted once for the layer. Uses Double-precision origin subtraction (`origin - cam`)
     * before narrowing to Float so ±10^9+ infinite-canvas coordinates retain full precision.
     */
    private fun drawHoistedObject(
        canvas: Canvas,
        obj: CanvasObject,
        camLeft: Double,
        camTop: Double,
        camScale: Double,
        invSc: Float,
        tone: PaperTone,
        useCache: Boolean,
    ) {
        when (obj) {
            is StrokeObject -> {
                val argb = resolveArgb(obj.color, tone)
                val cached = if (useCache) {
                    geometryCompiler.getOrCompile(obj, argb)
                } else {
                    geometryCompiler.compile(obj.samples, obj.brush, obj.widthScale, flow = 1.0f, lineStyle = obj.lineStyle, argb = argb)
                }
                canvas.save()
                canvas.translate((cached.originX - camLeft).toFloat(), (cached.originY - camTop).toFloat())
                try {
                    drawCompiledStrokeGeometry(canvas, cached, obj.color, tone, fastLivePreview = false, strokeId = obj.id)
                } finally {
                    canvas.restore()
                }
            }
            is FillObject -> drawFillObjectHoisted(canvas, obj, camLeft, camTop, tone)
            is TextObject -> drawTextObjectHoisted(canvas, obj, camLeft, camTop, camScale, invSc, tone)
        }
    }

    private fun previewStrokeId(originX: Double, originY: Double): Long {
        var h = originX.toBits() * 31L + originY.toBits()
        h = h xor (h ushr 33)
        h *= -0xae502812aa7333L
        h = h xor (h ushr 33)
        return h
    }

    private fun drawCompiledStroke(
        canvas: Canvas,
        cached: StrokeGeometryCompiler.CachedStroke,
        color: PaletteColor,
        camera: Camera,
        tone: PaperTone,
        fastLivePreview: Boolean = false,
        strokeId: Long = previewStrokeId(cached.originX, cached.originY),
    ) {
        val sx = camera.screenX(cached.originX, cached.originY)
        val sy = camera.screenY(cached.originX, cached.originY)
        val sc = camera.scale.toFloat()

        canvas.save()
        canvas.translate(sx, sy)
        if (camera.angleRad != 0.0) canvas.rotate(Math.toDegrees(camera.angleRad).toFloat())
        canvas.scale(sc, sc)
        try {
            drawCompiledStrokeGeometry(canvas, cached, color, tone, fastLivePreview, strokeId)
        } finally {
            canvas.restore()
        }
    }

    private fun drawCompiledStrokeGeometry(
        canvas: Canvas,
        cached: StrokeGeometryCompiler.CachedStroke,
        color: PaletteColor,
        tone: PaperTone,
        fastLivePreview: Boolean,
        strokeId: Long = 0L,
    ) {
        val argb = resolveArgb(color, tone)
        when (cached) {
            is StrokeGeometryCompiler.CachedStroke.ConstantPath -> {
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
            is StrokeGeometryCompiler.CachedStroke.MarkerPasses -> {
                val isWhite = color == PaletteColor.WHITE
                val alpha = if (isWhite) StylusCalibration.WHITE_MARKER_ALPHA else StylusCalibration.MARKER_ALPHA
                // BlendMode.MULTIPLY forces full-screen GPU framebuffer readback per mirror pass
                // (~54 ms on Adreno in 4-way symmetry); use SRC_OVER during live preview and true
                // MULTIPLY when committed to the backdrop!
                val mode = if (isWhite || fastLivePreview) BlendMode.SRC_OVER else BlendMode.MULTIPLY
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
            is StrokeGeometryCompiler.CachedStroke.RibbonPath -> {
                fillPaint.shader = null
                fillPaint.alpha = 255
                fillPaint.color = argb
                canvas.drawPath(cached.path, fillPaint)
            }
            is StrokeGeometryCompiler.CachedStroke.NativePencilTextures -> {
                fillPaint.shader = null
                fillPaint.color = Color.WHITE
                fillPaint.alpha = 255
                fillPaint.isFilterBitmap = true
                fillPaint.blendMode = if (color == PaletteColor.WHITE || fastLivePreview) null else BlendMode.MULTIPLY
                try {
                    for (chunk in cached.chunks) {
                        canvas.drawBitmap(chunk.bitmap, chunk.x, chunk.y, fillPaint)
                    }
                } finally {
                    fillPaint.blendMode = null
                }
            }
            is StrokeGeometryCompiler.CachedStroke.PencilDabs -> {
                if (cached.count > 0) {
                    fillPaint.shader = charcoalDabShader
                    fillPaint.color = Color.WHITE
                    fillPaint.alpha = 255
                    fillPaint.isFilterBitmap = true
                    fillPaint.blendMode = if (color == PaletteColor.WHITE || fastLivePreview) null else BlendMode.MULTIPLY
                    try {
                        canvas.drawVertices(
                            Canvas.VertexMode.TRIANGLES,
                            cached.count * 8,
                            cached.verts,
                            0,
                            cached.texs,
                            0,
                            cached.colorsForArgb(argb),
                            0,
                            StrokeGeometryCompiler.pencilQuadIndices,
                            0,
                            cached.count * 6,
                            fillPaint,
                        )
                    } finally {
                        fillPaint.blendMode = null
                        fillPaint.shader = null
                    }
                }
            }
            is StrokeGeometryCompiler.CachedStroke.DashedPath -> {
                when (cached.brush) {
                    ProductBrush.MARKER -> {
                        val isWhite = color == PaletteColor.WHITE
                        val alpha = if (isWhite) StylusCalibration.WHITE_MARKER_ALPHA else StylusCalibration.MARKER_ALPHA
                        val mode = if (isWhite || fastLivePreview) BlendMode.SRC_OVER else BlendMode.MULTIPLY
                        markerStrokePaint.color = argb
                        markerStrokePaint.alpha = alpha
                        markerStrokePaint.blendMode = mode
                        markerStrokePaint.strokeWidth = cached.strokeWidthWorld
                        if (cached.path != null) {
                            canvas.drawPath(cached.path, markerStrokePaint)
                        } else {
                            markerFillPaint.color = argb
                            markerFillPaint.alpha = alpha
                            markerFillPaint.blendMode = mode
                            canvas.drawCircle(0f, 0f, cached.dotRadius, markerFillPaint)
                        }
                    }
                    ProductBrush.PENCIL -> {
                        val shader = pencilGrainShaders[cached.pencilBand][(strokeId and 3L).toInt()]
                        val bm = if (color == PaletteColor.WHITE || fastLivePreview) null else BlendMode.MULTIPLY
                        if (cached.path != null) {
                            strokePaint.color = argb
                            strokePaint.alpha = cached.pencilAlpha
                            strokePaint.shader = shader
                            strokePaint.blendMode = bm
                            strokePaint.strokeWidth = cached.strokeWidthWorld
                            try {
                                canvas.drawPath(cached.path, strokePaint)
                            } finally {
                                strokePaint.blendMode = null
                                strokePaint.shader = null
                                strokePaint.alpha = 255
                            }
                        } else {
                            fillPaint.color = argb
                            fillPaint.alpha = cached.pencilAlpha
                            fillPaint.shader = shader
                            fillPaint.blendMode = bm
                            try {
                                canvas.drawCircle(0f, 0f, cached.dotRadius, fillPaint)
                            } finally {
                                fillPaint.blendMode = null
                                fillPaint.shader = null
                                fillPaint.alpha = 255
                            }
                        }
                    }
                    else -> {
                        if (cached.path != null) {
                            strokePaint.shader = null
                            strokePaint.alpha = 255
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
                }
            }
            is StrokeGeometryCompiler.CachedStroke.DottedPath -> {
                when (cached.brush) {
                    ProductBrush.MARKER -> {
                        val isWhite = color == PaletteColor.WHITE
                        val alpha = if (isWhite) StylusCalibration.WHITE_MARKER_ALPHA else StylusCalibration.MARKER_ALPHA
                        val mode = if (isWhite || fastLivePreview) BlendMode.SRC_OVER else BlendMode.MULTIPLY
                        markerFillPaint.color = argb
                        markerFillPaint.alpha = alpha
                        markerFillPaint.blendMode = mode
                        canvas.drawPath(cached.path, markerFillPaint)
                    }
                    ProductBrush.PENCIL -> {
                        val shader = pencilGrainShaders[cached.pencilBand][(strokeId and 3L).toInt()]
                        fillPaint.color = argb
                        fillPaint.alpha = cached.pencilAlpha
                        fillPaint.shader = shader
                        fillPaint.blendMode = if (color == PaletteColor.WHITE || fastLivePreview) null else BlendMode.MULTIPLY
                        try {
                            canvas.drawPath(cached.path, fillPaint)
                        } finally {
                            fillPaint.blendMode = null
                            fillPaint.shader = null
                            fillPaint.alpha = 255
                        }
                    }
                    else -> {
                        fillPaint.shader = null
                        fillPaint.alpha = 255
                        fillPaint.color = argb
                        canvas.drawPath(cached.path, fillPaint)
                    }
                }
            }
        }
    }

    private fun drawFillObjectHoisted(
        canvas: Canvas,
        obj: FillObject,
        camLeft: Double,
        camTop: Double,
        tone: PaperTone,
    ) {
        val bmp = fillBitmapCache.getOrDecode(obj)
        val lb = obj.localBounds
        val cx = (lb.left + lb.right) * 0.5
        val cy = (lb.top + lb.bottom) * 0.5
        val hw = (lb.width * 0.5).toFloat()
        val hh = (lb.height * 0.5).toFloat()
        val objDeg = if (obj.angleRad != 0.0) Math.toDegrees(obj.angleRad).toFloat() else 0f

        fillPaint.shader = null
        fillPaint.alpha = 255
        fillPaint.color = resolveArgb(obj.color, tone)
        // Binary 0/255 ALPHA_8 fill masks sit behind strokes; skip costly CPU bilinear filtering
        // on software Canvas(sceneBitmap) (up to 10x faster at 100% zoom!).
        fillPaint.isFilterBitmap = canvas.isHardwareAccelerated
        fillDstRect.set(-hw, -hh, hw, hh)

        canvas.save()
        canvas.translate((cx - camLeft).toFloat(), (cy - camTop).toFloat())
        if (objDeg != 0f) canvas.rotate(objDeg)
        try {
            canvas.drawBitmap(bmp, null, fillDstRect, fillPaint)
        } finally {
            fillPaint.isFilterBitmap = true
            canvas.restore()
        }
    }

    private fun drawTextObjectHoisted(
        canvas: Canvas,
        obj: TextObject,
        camLeft: Double,
        camTop: Double,
        camScale: Double,
        invSc: Float,
        tone: PaperTone,
    ) {
        textPaint.color = resolveArgb(obj.color, tone)
        textPaint.textSize = (obj.fontSize * camScale).toFloat().coerceAtLeast(6f)
        val lineH = textPaint.textSize * 1.3f
        canvas.save()
        canvas.translate((obj.x - camLeft).toFloat(), (obj.y - camTop).toFloat())
        canvas.scale(invSc, invSc)
        try {
            obj.text.split('\n').forEachIndexed { idx, line ->
                canvas.drawText(line, 0f, textPaint.textSize + idx * lineH, textPaint)
            }
        } finally {
            canvas.restore()
        }
    }

    private fun drawFillObject(canvas: Canvas, obj: FillObject, camera: Camera, tone: PaperTone) {
        val sc = camera.scale.toFloat()
        val rotDeg = if (camera.angleRad != 0.0) Math.toDegrees(camera.angleRad).toFloat() else 0f
        canvas.save()
        if (rotDeg != 0f) canvas.rotate(rotDeg)
        canvas.scale(sc, sc)
        try {
            drawFillObjectHoisted(canvas, obj, camera.left, camera.top, tone)
        } finally {
            canvas.restore()
        }
    }

    fun drawObject(canvas: Canvas, obj: CanvasObject, camera: Camera, tone: PaperTone) {
        when (obj) {
            is StrokeObject -> drawStroke(
                canvas, obj.samples, obj.brush, obj.color, obj.widthScale, camera, tone,
                lineStyle = obj.lineStyle,
                strokeId = obj.id,
            )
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

    fun drawStroke(
        canvas: Canvas,
        samples: PackedSamples,
        brush: ProductBrush,
        color: PaletteColor,
        widthScale: Float,
        camera: Camera,
        tone: PaperTone,
        fastLivePreview: Boolean = false,
        lineStyle: LineStyle = LineStyle.SOLID,
        strokeId: Long? = null,
        drawMirrors: ((() -> Unit) -> Unit)? = null,
    ) {
        if (samples.size == 0) return
        val compiled = geometryCompiler.compile(
            samples, brush, widthScale,
            fastLivePreview = fastLivePreview,
            lineStyle = lineStyle,
            argb = resolveArgb(color, tone),
        )
        val sid = strokeId ?: previewStrokeId(compiled.originX, compiled.originY)
        if (drawMirrors != null) {
            drawMirrors { drawCompiledStroke(canvas, compiled, color, camera, tone, fastLivePreview = fastLivePreview, strokeId = sid) }
        } else {
            drawCompiledStroke(canvas, compiled, color, camera, tone, fastLivePreview = fastLivePreview, strokeId = sid)
        }
    }

    /** Render an immutable [SceneDocument.Snapshot] into a crisp standalone ARGB_8888 Bitmap for export or thumbnails. */
    fun renderSnapshotBitmap(
        snap: SceneDocument.Snapshot,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        paperTone: PaperTone,
        paperPattern: PaperPattern,
        maxDim: Int = 2400,
        docIdentity: Int = 0,
    ): Bitmap {
        if (docIdentity != 0) syncCacheForObjects(docIdentity, snap.objects)
        val b = snap.totalBounds()?.expand(28.0)
            ?: camera.visibleWorldBounds(viewW.coerceAtLeast(800), viewH.coerceAtLeast(600))
        val scale = minOf(maxDim / b.width.coerceAtLeast(1.0), maxDim / b.height.coerceAtLeast(1.0), 2.5).coerceAtLeast(0.05)
        val outW = (b.width * scale).roundToInt().coerceIn(80, maxDim)
        val outH = (b.height * scale).roundToInt().coerceIn(80, maxDim)
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val expCam = Camera(left = b.left, top = b.top, scale = scale)
        c.drawColor(paperTone.bgArgb)
        drawPaperPattern(c, expCam, outW, outH, paperTone, paperPattern)
        val byLayer = snap.objects.groupBy { it.layerId }
        val expSc = expCam.scale.toFloat()
        val expInvSc = if (expSc > 1e-6f) 1f / expSc else 1f
        val useCache = docIdentity != 0
        for (layer in snap.layers) {
            if (!layer.visible) continue
            val items = byLayer[layer.id] ?: continue
            val alpha = (layer.opacity * 255f).roundToInt().coerceIn(0, 255)
            val saved = if (alpha < 255) c.saveLayerAlpha(0f, 0f, outW.toFloat(), outH.toFloat(), alpha) else -1
            try {
                val camSaved = c.save()
                c.scale(expSc, expSc)
                try {
                    for (obj in items) {
                        drawHoistedObject(c, obj, expCam.left, expCam.top, expCam.scale, expInvSc, paperTone, useCache)
                    }
                } finally {
                    c.restoreToCount(camSaved)
                }
            } finally {
                if (saved >= 0) c.restoreToCount(saved)
            }
        }
        return bmp
    }

    private companion object {
        /**
         * 256x256 ARGB_8888 atlas containing a 2x2 grid of 4 organic 128x128 charcoal/graphite
         * brush dabs (white RGB with soft feathered charcoal-grain alpha). Rendered in a single
         * GPU drawAtlas() call per Pencil stroke for authentic soft edges and multi-pass shading
         * buildup matching BOOX STROKE_STYLE_CHARCOAL.
         */
        val charcoalDabAtlas: Bitmap by lazy {
            val cell = 128
            val atlasSize = cell * 2
            val bmp = Bitmap.createBitmap(atlasSize, atlasSize, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(atlasSize * atlasSize)
            for (cellIdx in 0 until 4) {
                val ox = (cellIdx and 1) * cell
                val oy = (cellIdx ushr 1) * cell
                var seed = 0x51A7F31D xor (cellIdx * 0x27D4EB2D)
                fun nextFloat(): Float {
                    seed = seed xor (seed shl 13)
                    seed = seed xor (seed ushr 17)
                    seed = seed xor (seed shl 5)
                    return ((seed ushr 8) and 0xFFFFFF) / 16777216f
                }

                // Multi-scale seamless value noise for organic charcoal clumps + crisp paper tooth.
                val coarseDim = 16
                val medDim = 32
                val coarse = FloatArray(coarseDim * coarseDim) { nextFloat() }
                val med = FloatArray(medDim * medDim) { nextFloat() }
                fun bilerp(grid: FloatArray, dim: Int, u: Float, v: Float): Float {
                    val fx = u * dim
                    val fy = v * dim
                    val x0 = fx.toInt().coerceIn(0, dim - 1)
                    val y0 = fy.toInt().coerceIn(0, dim - 1)
                    val x1 = (x0 + 1) % dim
                    val y1 = (y0 + 1) % dim
                    val tx = fx - x0
                    val ty = fy - y0
                    val a = grid[y0 * dim + x0] * (1f - tx) + grid[y0 * dim + x1] * tx
                    val b = grid[y1 * dim + x0] * (1f - tx) + grid[y1 * dim + x1] * tx
                    return a * (1f - ty) + b * ty
                }

                // Slight organic eccentricity per dab so rotated stamps feel like real charcoal.
                val sx = 0.94f + 0.12f * nextFloat()
                val sy = 0.94f + 0.12f * nextFloat()
                val half = (cell - 1) * 0.5f
                val invRad = 1f / (cell * 0.45f)

                for (y in 0 until cell) {
                    val dy = (y - half) * invRad * sy
                    val v = y.toFloat() / cell
                    for (x in 0 until cell) {
                        val dx = (x - half) * invRad * sx
                        val r = sqrt(dx * dx + dy * dy)
                        if (r >= 1.08f) continue
                        val u = x.toFloat() / cell
                        val nCoarse = bilerp(coarse, coarseDim, u, v)
                        val nMed = bilerp(med, medDim, u, v)
                        val nFine = nextFloat()

                        // Organic crumbled charcoal edge instead of a clean circle.
                        val edgeNoise = (nCoarse - 0.5f) * 0.28f + (nMed - 0.5f) * 0.16f
                        val er = r + edgeNoise
                        val radial = when {
                            er <= 0.62f -> 1f
                            er >= 1.00f -> 0f
                            else -> {
                                val t = (er - 0.62f) / 0.38f
                                (1f - t * t * (3f - 2f * t))
                            }
                        }
                        if (radial <= 0.005f) continue

                        // High-contrast charcoal granules + paper pores (matches BOOX charcoal tooth).
                        val tooth = nCoarse * 0.35f + nMed * 0.35f + nFine * 0.30f
                        val grain = when {
                            tooth < 0.36f -> tooth * 0.35f
                            tooth > 0.62f -> 0.78f + 0.22f * ((tooth - 0.62f) / 0.38f)
                            else -> 0.126f + 0.654f * ((tooth - 0.36f) / 0.26f)
                        }
                        val a = (radial * grain * 255f).roundToInt().coerceIn(0, 255)
                        if (a > 0) {
                            pixels[(oy + y) * atlasSize + (ox + x)] = (a shl 24) or 0x00FFFFFF
                        }
                    }
                }
            }
            bmp.setPixels(pixels, 0, atlasSize, 0, 0, atlasSize, atlasSize)
            bmp
        }

        val charcoalDabShader: BitmapShader by lazy {
            BitmapShader(charcoalDabAtlas, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }

        // 4 pressure bands x 4 immutable phase-shifted BitmapShaders sharing the same 4 ALPHA_8
        // bitmaps (64 KB total). Never mutating setLocalMatrix() during drawScene avoids Skia
        // SkShader native instance churn and RenderNode recording hazards on canvas move.
        val pencilGrainShaders: Array<Array<BitmapShader>> by lazy {
            val size = 128
            val total = size * size
            val tooth = IntArray(total)
            val hist = IntArray(256)
            var state = 0x5F3759DF
            fun nextByte(): Int {
                state = state xor (state shl 13)
                state = state xor (state ushr 17)
                state = state xor (state shl 5)
                return (state ushr 24) and 0xFF
            }

            // High-frequency seamless paper-tooth heightfield: 64x64 micro-fiber + 128x128 crisp
            // 1-2px graphite specks so thin strokes stay 100% continuous without 4x4 crater gaps.
            val medDim = size / 2
            val med = IntArray(medDim * medDim) { nextByte() }

            var maxTooth = 0
            for (y in 0 until size) {
                val my = y ushr 1
                for (x in 0 until size) {
                    val medVal = med[my * medDim + (x ushr 1)]
                    val fineVal = nextByte()
                    val h = ((fineVal * 7 + medVal * 3) / 10).coerceIn(0, 255)
                    tooth[y * size + x] = h
                    hist[h]++
                    if (h > maxTooth) maxTooth = h
                }
            }

            val floors = StylusCalibration.PENCIL_GRAIN_FLOORS
            val coverages = floatArrayOf(0.48f, 0.58f, 0.68f, 0.78f)
            val phaseOffsets = arrayOf(0f to 0f, 37f to 73f, 74f to 19f, 111f to 92f)
            Array(coverages.size) { band ->
                val targetPores = ((1f - coverages[band]) * total).roundToInt()
                var acc = 0
                var thresh = 0
                for (v in 0..255) {
                    acc += hist[v]
                    if (acc >= targetPores) {
                        thresh = v
                        break
                    }
                }
                val span = (maxTooth - thresh).coerceAtLeast(1).toFloat()
                val floorVal = floors[band].toFloat()
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
                val pixels = ByteArray(total)
                for (i in 0 until total) {
                    val t = tooth[i]
                    pixels[i] = if (t < thresh) {
                        val sub = (t.toFloat() / thresh.coerceAtLeast(1)).coerceIn(0f, 1f)
                        (floorVal * (0.75f + 0.25f * sub)).roundToInt().coerceIn(0, 255).toByte()
                    } else {
                        val norm = ((t - thresh) / span).coerceIn(0f, 1f)
                        (205f + 50f * sqrt(norm)).roundToInt().coerceIn(0, 255).toByte()
                    }
                }
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(pixels))
                Array(phaseOffsets.size) { p ->
                    val (tx, ty) = phaseOffsets[p]
                    BitmapShader(bmp, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply {
                        if (tx != 0f || ty != 0f) {
                            setLocalMatrix(Matrix().apply { setTranslate(tx, ty) })
                        }
                    }
                }
            }
        }
    }
}
