package org.sketchfield.platform.android

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import java.util.concurrent.Executors
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.canvas.TileGrid
import org.sketchfield.v2.canvas.TileKey
import org.sketchfield.v2.document.CanvasObject
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import kotlin.math.roundToInt

/**
 * O(1) 512x512 LRU world-space tile cache with silent background async pre-baking & streaming.
 *
 * - After each BOOX raw stroke commits, [prebakeAsync] quietly bakes the 1–4 touched tiles on a
 *   dedicated background thread (zero UI-thread cost, zero E Ink flash) so tiles are already warm
 *   when the user pans, zooms, or switches brushes.
 * - During active 2-finger pan/zoom/spin (`allowSyncBake = false`), cached tiles draw immediately
 *   across the infinite canvas while newly-revealed offscreen tiles stream in asynchronously.
 * - Empty paper tiles allocate zero Bitmaps and upload zero GPU textures.
 */
class TiledSceneCache(private val renderer: StrokeRenderer) {
    private val lock = Any()
    private val tiles = LinkedHashMap<TileKey, Bitmap?>(MAX_TILES, 0.75f, true)
    private val inFlight = HashSet<TileKey>()
    private val bgRenderer = StrokeRenderer()
    private val baker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sketchfield-tile-baker").apply { isDaemon = true }
    }

    private val tileMatrix = Matrix()
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val clipRect = Rect()
    private val dstRectF = RectF()
    private var bakedDocId: Int = 0
    private var bakedTone: PaperTone = PaperTone.WHITE
    private var bakedPattern: PaperPattern = PaperPattern.NONE
    private var bakedRev: Long = -1L
    private var generation: Long = 0L

    fun clear() {
        synchronized(lock) {
            generation++
            for (bmp in tiles.values) bmp?.recycle()
            tiles.clear()
            inFlight.clear()
            bakedRev = -1L
        }
    }

    fun shutdown() {
        clear()
        baker.shutdownNow()
    }

    fun invalidate(bounds: WorldBounds?) {
        if (bounds == null) {
            clear()
            return
        }
        synchronized(lock) {
            val toRemove = ArrayList<TileKey>()
            for (key in tiles.keys) {
                if (TileGrid.tileBounds(key).intersects(bounds)) toRemove.add(key)
            }
            for (key in toRemove) {
                tiles.remove(key)?.recycle()
                inFlight.remove(key)
            }
        }
    }

    /**
     * Silently pre-bake the 1–4 tiles intersecting [bounds] on a background thread using an
     * immutable [SceneDocument.Snapshot] so pan/zoom/tool-switch hits warm cache immediately
     * with zero UI-thread stall and zero E Ink lift flash.
     */
    fun prebakeAsync(
        doc: SceneDocument,
        bounds: WorldBounds,
        camera: Camera,
        tone: PaperTone,
        pattern: PaperPattern,
        onTileReady: (() -> Unit)? = null,
    ) {
        val docHash = System.identityHashCode(doc)
        val snap = doc.snapshot()
        val octave = TileGrid.octaveFor(camera.scale)
        val touched = TileGrid.tilesFor(bounds, octave, maxTiles = 8)
        if (touched.isEmpty()) return

        val gen: Long
        val toBake = ArrayList<TileKey>(touched.size)
        synchronized(lock) {
            if (docHash != bakedDocId || tone != bakedTone || pattern != bakedPattern) return
            bakedRev = snap.revision
            gen = generation
            for (k in touched) {
                if (inFlight.add(k)) toBake.add(k)
            }
        }
        if (toBake.isEmpty()) return

        runCatching {
            baker.execute {
                val byLayer = snap.objects.groupBy { it.layerId }
                var anyInserted = false
                for (key in toBake) {
                    val stale = synchronized(lock) { generation != gen }
                    if (stale) break
                    val tb = TileGrid.tileBounds(key)
                    val bmp = bakeTileOrEmpty(bgRenderer, key, tb, snap.layers, byLayer, tone, pattern)
                    synchronized(lock) {
                        inFlight.remove(key)
                        if (generation == gen) {
                            putTileLocked(key, bmp)
                            anyInserted = true
                        } else {
                            bmp?.recycle()
                        }
                    }
                }
                if (anyInserted) onTileReady?.invoke()
            }
        }
    }

    /**
     * Draw the committed scene into [target] using cached 512x512 tiles.
     * When [allowSyncBake] is false (active pan/zoom/spin), cached tiles draw immediately across
     * the full infinite canvas while newly-revealed tiles stream in asynchronously via [onTileReady].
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
        allowSyncBake: Boolean = true,
        preferredOctave: Int? = null,
        onTileReady: (() -> Unit)? = null,
    ) {
        val docHash = System.identityHashCode(doc)
        synchronized(lock) {
            if (docHash != bakedDocId || tone != bakedTone || pattern != bakedPattern) {
                generation++
                for (bmp in tiles.values) bmp?.recycle()
                tiles.clear()
                inFlight.clear()
                bakedDocId = docHash
                bakedTone = tone
                bakedPattern = pattern
            } else if (doc.revision != bakedRev) {
                val dmg = doc.lastDamageBounds
                if (dmg == null) {
                    generation++
                    for (bmp in tiles.values) bmp?.recycle()
                    tiles.clear()
                    inFlight.clear()
                } else {
                    val toRemove = ArrayList<TileKey>()
                    for (key in tiles.keys) {
                        if (TileGrid.tileBounds(key).intersects(dmg)) toRemove.add(key)
                    }
                    for (key in toRemove) {
                        tiles.remove(key)?.recycle()
                        inFlight.remove(key)
                    }
                }
            }
            bakedRev = doc.revision
        }

        target.drawColor(tone.bgArgb)

        if (hiddenIds.isNotEmpty()) {
            // Active eraser sweep or selection drag hides pending objects without polluting the tile cache.
            drawDirect(target, camera, viewW, viewH, doc, tone, pattern, hiddenIds)
            return
        }

        val octave = preferredOctave ?: TileGrid.octaveFor(camera.scale)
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
        tilePaint.isFilterBitmap = !unrotated || kotlin.math.abs(ratio - 1f) > 0.02f

        var byLayer: Map<Long, List<CanvasObject>>? = null
        val asyncMissing = if (!allowSyncBake) ArrayList<TileKey>() else null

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
            var hasEntry = false
            var bmp: Bitmap? = null
            synchronized(lock) {
                if (tiles.containsKey(key)) {
                    hasEntry = true
                    bmp = tiles[key]
                }
            }
            if (!hasEntry) {
                if (allowSyncBake) {
                    val grouped = byLayer ?: doc.objects.groupBy { it.layerId }.also { byLayer = it }
                    val created = bakeTileOrEmpty(renderer, key, tb, doc.layers, grouped, tone, pattern)
                    synchronized(lock) { putTileLocked(key, created) }
                    bmp = created
                } else {
                    asyncMissing?.add(key)
                    continue
                }
            }
            val safeBmp = bmp ?: continue // Empty white/paper tile: zero bitmap allocation, zero GPU upload!
            if (safeBmp.isRecycled) continue
            if (unrotated) {
                dstRectF.set(sx, sy, sx + tileScreenSpan, sy + tileScreenSpan)
                target.drawBitmap(safeBmp, null, dstRectF, tilePaint)
            } else {
                tileMatrix.reset()
                tileMatrix.postScale(ratio, ratio)
                tileMatrix.postRotate(Math.toDegrees(camera.angleRad).toFloat())
                tileMatrix.postTranslate(sx, sy)
                target.drawBitmap(safeBmp, tileMatrix, tilePaint)
            }
        }

        if (!asyncMissing.isNullOrEmpty()) {
            streamMissingAsync(doc, asyncMissing, tone, pattern, onTileReady)
        }
    }

    private fun streamMissingAsync(
        doc: SceneDocument,
        missing: List<TileKey>,
        tone: PaperTone,
        pattern: PaperPattern,
        onTileReady: (() -> Unit)?,
    ) {
        val snap = doc.snapshot()
        val gen: Long
        val queued = ArrayList<TileKey>(missing.size)
        synchronized(lock) {
            gen = generation
            for (k in missing) {
                if (!tiles.containsKey(k) && inFlight.add(k)) queued.add(k)
            }
        }
        if (queued.isEmpty()) return

        runCatching {
            baker.execute {
                val byLayer = snap.objects.groupBy { it.layerId }
                for (key in queued) {
                    val stale = synchronized(lock) { generation != gen }
                    if (stale) break
                    val tb = TileGrid.tileBounds(key)
                    val bmp = bakeTileOrEmpty(bgRenderer, key, tb, snap.layers, byLayer, tone, pattern)
                    var inserted = false
                    synchronized(lock) {
                        inFlight.remove(key)
                        if (generation == gen) {
                            putTileLocked(key, bmp)
                            inserted = bmp != null
                        } else {
                            bmp?.recycle()
                        }
                    }
                    if (inserted) onTileReady?.invoke()
                }
            }
        }
    }

    private fun bakeTileOrEmpty(
        r: StrokeRenderer,
        key: TileKey,
        tb: WorldBounds,
        layers: List<org.sketchfield.v2.document.Layer>,
        byLayer: Map<Long, List<CanvasObject>>,
        tone: PaperTone,
        pattern: PaperPattern,
    ): Bitmap? {
        if (pattern == PaperPattern.NONE) {
            var hasAny = false
            outer@ for (layer in layers) {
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
        r.drawPaperPattern(canvas, tileCam, TileGrid.TILE_PX, TileGrid.TILE_PX, tone, pattern)
        renderLayers(r, canvas, tileCam, tb, layers, byLayer, tone, emptySet())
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
        renderLayers(renderer, canvas, camera, vis, doc.layers, doc.objects.groupBy { it.layerId }, tone, hiddenIds)
    }

    private fun renderLayers(
        r: StrokeRenderer,
        canvas: Canvas,
        camera: Camera,
        area: WorldBounds,
        layers: List<org.sketchfield.v2.document.Layer>,
        byLayer: Map<Long, List<CanvasObject>>,
        tone: PaperTone,
        hiddenIds: Set<Long>,
    ) {
        val clip = Rect()
        val hasClip = canvas.getClipBounds(clip)
        for (layer in layers) {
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
                        r.drawObject(canvas, obj, camera, tone)
                    }
                }
            } finally {
                if (saved >= 0) canvas.restoreToCount(saved)
            }
        }
    }

    private fun putTileLocked(key: TileKey, bmp: Bitmap?) {
        tiles.remove(key)?.recycle()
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
        private const val MAX_TILES = 48 // ~48 MiB ceiling covering ~8+ screens for seamless infinite pan/zoom
    }
}
