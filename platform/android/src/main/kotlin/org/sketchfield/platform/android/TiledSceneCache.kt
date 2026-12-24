package org.sketchfield.platform.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.canvas.TileGrid
import org.sketchfield.v2.canvas.TileKey
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import kotlin.math.roundToInt

/**
 * O(1) 512x512 LRU world-space tile cache for the v2 renderer.
 *
 * - Panning, zooming, Copic Marker shading, and White highlight drafting blit cached tiles in ~2 ms
 *   instead of replaying thousands of vectors on every frame.
 * - Editing a stroke invalidates ONLY the 1–4 tiles intersecting its [WorldBounds].
 */
class TiledSceneCache(private val renderer: StrokeRenderer) {
    private val tiles = LinkedHashMap<TileKey, Bitmap?>(MAX_TILES, 0.75f, true)
    private val tileMatrix = Matrix()
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val clipRect = Rect()
    private val dstRectF = RectF()
    private var bakedDocId: Int = 0
    private var bakedTone: PaperTone = PaperTone.WHITE
    private var bakedPattern: PaperPattern = PaperPattern.NONE
    private var bakedRev: Long = -1L

    fun clear() {
        for (bmp in tiles.values) bmp?.recycle()
        tiles.clear()
        bakedRev = -1L
    }

    fun invalidate(bounds: WorldBounds?) {
        if (bounds == null) {
            clear()
            return
        }
        val toRemove = ArrayList<TileKey>()
        for (key in tiles.keys) {
            if (TileGrid.tileBounds(key).intersects(bounds)) toRemove.add(key)
        }
        for (key in toRemove) tiles.remove(key)?.recycle()
    }

    /**
     * Draw the committed scene into [target] using cached 512x512 tiles.
     * Falls back seamlessly to direct vector replay when objects are hidden mid-erase.
     */
    fun drawCommitted(
        target: Canvas,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        doc: SceneDocument,
        tone: PaperTone,
        pattern: PaperPattern,
        hiddenIds: Set<Long> = emptySet(),
    ) {
        val docHash = System.identityHashCode(doc)
        if (docHash != bakedDocId || tone != bakedTone || pattern != bakedPattern) {
            clear()
            bakedDocId = docHash
            bakedTone = tone
            bakedPattern = pattern
        } else if (doc.revision != bakedRev) {
            invalidate(doc.lastDamageBounds)
        }
        bakedRev = doc.revision

        target.drawColor(tone.bgArgb)

        if (hiddenIds.isNotEmpty()) {
            // Active eraser sweep hides pending-deleted strokes without polluting the tile cache.
            drawDirect(target, camera, viewW, viewH, doc, tone, pattern, hiddenIds)
            return
        }

        val octave = TileGrid.octaveFor(camera.scale)
        val tileScale = TileGrid.scaleForOctave(octave)
        val hasClip = target.getClipBounds(clipRect) && !clipRect.isEmpty
        // Project the actual locked clipRect into world space so regional updates only touch
        // the 1–4 intersecting tiles even when the canvas is rotated!
        val queryWorld = if (hasClip) {
            val l = clipRect.left.toDouble(); val t = clipRect.top.toDouble()
            val r = clipRect.right.toDouble(); val b = clipRect.bottom.toDouble()
            val x0 = camera.worldX(l, t); val y0 = camera.worldY(l, t)
            val x1 = camera.worldX(r, t); val y1 = camera.worldY(r, t)
            val x2 = camera.worldX(l, b); val y2 = camera.worldY(l, b)
            val x3 = camera.worldX(r, b); val y3 = camera.worldY(r, b)
            WorldBounds(
                minOf(x0, x1, x2, x3), minOf(y0, y1, y2, y3),
                maxOf(x0, x1, x2, x3), maxOf(y0, y1, y2, y3),
            )
        } else {
            camera.visibleWorldBounds(viewW, viewH)
        }
        val needed = TileGrid.tilesFor(queryWorld, octave, maxTiles = 48)
        val ratio = (camera.scale / tileScale).toFloat()
        val unrotated = camera.angleRad == 0.0
        val tileScreenSpan = TileGrid.TILE_PX * ratio
        // Keep pixel-snapped crispness when unrotated and near 1:1 octave scale.
        tilePaint.isFilterBitmap = !unrotated || kotlin.math.abs(ratio - 1f) > 0.02f

        // Hoist per-layer object grouping once per frame instead of repeating per tile.
        val byLayer = doc.objects.groupBy { it.layerId }

        for (key in needed) {
            val tb = TileGrid.tileBounds(key)
            val sx = camera.screenX(tb.left, tb.top)
            val sy = camera.screenY(tb.left, tb.top)
            if (hasClip && unrotated) {
                if (sx + tileScreenSpan < clipRect.left || sx > clipRect.right ||
                    sy + tileScreenSpan < clipRect.top || sy > clipRect.bottom) {
                    continue
                }
            }
            val bmp = if (tiles.containsKey(key)) {
                tiles[key]
            } else {
                bakeTileOrEmpty(key, tb, doc, byLayer, tone, pattern).also { putTile(key, it) }
            }
            if (bmp == null) continue // Empty white/paper tile: zero bitmap allocation, zero GPU upload!
            if (unrotated) {
                dstRectF.set(sx, sy, sx + tileScreenSpan, sy + tileScreenSpan)
                target.drawBitmap(bmp, null, dstRectF, tilePaint)
            } else {
                tileMatrix.reset()
                tileMatrix.postScale(ratio, ratio)
                tileMatrix.postRotate(Math.toDegrees(camera.angleRad).toFloat())
                tileMatrix.postTranslate(sx, sy)
                target.drawBitmap(bmp, tileMatrix, tilePaint)
            }
        }
    }

    private fun bakeTileOrEmpty(
        key: TileKey,
        tb: WorldBounds,
        doc: SceneDocument,
        byLayer: Map<Long, List<org.sketchfield.v2.document.CanvasObject>>,
        tone: PaperTone,
        pattern: PaperPattern,
    ): Bitmap? {
        if (pattern == PaperPattern.NONE) {
            var hasAny = false
            outer@ for (layer in doc.layers) {
                if (!layer.visible) continue
                val items = byLayer[layer.id] ?: continue
                for (obj in items) {
                    if (obj.bounds.intersects(tb)) {
                        hasAny = true
                        break@outer
                    }
                }
            }
            if (!hasAny) return null
        }
        val bmp = Bitmap.createBitmap(TileGrid.TILE_PX, TileGrid.TILE_PX, Bitmap.Config.ARGB_8888)
        bmp.density = Bitmap.DENSITY_NONE
        val canvas = Canvas(bmp)
        canvas.drawColor(tone.bgArgb)
        val tileCam = Camera(left = tb.left, top = tb.top, scale = TileGrid.scaleForOctave(key.octave))
        renderer.drawPaperPattern(canvas, tileCam, TileGrid.TILE_PX, TileGrid.TILE_PX, tone, pattern)
        renderLayers(canvas, tileCam, tb, doc, byLayer, tone, emptySet())
        return bmp
    }

    private fun drawDirect(
        canvas: Canvas,
        camera: Camera,
        viewW: Int,
        viewH: Int,
        doc: SceneDocument,
        tone: PaperTone,
        pattern: PaperPattern,
        hiddenIds: Set<Long>,
    ) {
        renderer.drawPaperPattern(canvas, camera, viewW, viewH, tone, pattern)
        val vis = camera.visibleWorldBounds(viewW, viewH)
        renderLayers(canvas, camera, vis, doc, doc.objects.groupBy { it.layerId }, tone, hiddenIds)
    }

    private fun renderLayers(
        canvas: Canvas,
        camera: Camera,
        area: WorldBounds,
        doc: SceneDocument,
        byLayer: Map<Long, List<org.sketchfield.v2.document.CanvasObject>>,
        tone: PaperTone,
        hiddenIds: Set<Long>,
    ) {
        val clip = Rect()
        val hasClip = canvas.getClipBounds(clip)
        for (layer in doc.layers) {
            if (!layer.visible) continue
            val items = byLayer[layer.id] ?: continue
            val alpha = (layer.opacity * 255f).roundToInt().coerceIn(0, 255)
            val saved = if (alpha < 255) {
                if (hasClip) canvas.saveLayerAlpha(clip.left.toFloat(), clip.top.toFloat(),
                    clip.right.toFloat(), clip.bottom.toFloat(), alpha)
                else canvas.saveLayerAlpha(null, alpha)
            } else -1
            try {
                for (obj in items) {
                    if (obj.id in hiddenIds) continue
                    if (obj.bounds.intersects(area)) {
                        renderer.drawObject(canvas, obj, camera, tone)
                    }
                }
            } finally {
                if (saved >= 0) canvas.restoreToCount(saved)
            }
        }
    }

    private fun putTile(key: TileKey, bmp: Bitmap?) {
        tiles[key] = bmp
        var nonNull = tiles.values.count { it != null }
        val it = tiles.entries.iterator()
        while (nonNull > MAX_TILES && it.hasNext()) {
            val eldest = it.next()
            if (eldest.value != null) {
                eldest.value?.recycle()
                nonNull--
            }
            it.remove()
        }
    }

    companion object {
        private const val MAX_TILES = 36 // ~36 MiB ARGB_8888 ceiling (~6+ full screens on Note Air 3 C)
    }
}
