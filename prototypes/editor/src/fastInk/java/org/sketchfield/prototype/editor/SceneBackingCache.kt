package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.DocumentLayer
import org.sketchfield.core.document.StrokeDocument

/**
 * O(1) ARGB_8888 viewport backing cache for BooxSceneSurface.
 * On append-only top-layer commits (TouchHelper / DirectPen lift handoffs), stamps only the
 * newly added strokes onto the cached bitmap instead of replaying every intersecting stroke,
 * preserving neutral Kaleido 3 grays and keeping handoff time constant on huge notebooks.
 */
internal class SceneBackingCache(private val sheet: EditorSheet) {
    private var bitmap: Bitmap? = null
    private var backing: Canvas? = null
    private var valid = false
    private var blocked = false
    private var cachedDoc: StrokeDocument? = null
    private var cachedRevision = -1L
    private var cachedStrokeCount = 0
    private var cachedLastStrokeId = -1L
    private var cachedImageCount = 0
    private var cachedTextCount = 0
    private var cachedLayers: List<DocumentLayer>? = null
    private var cachedCenter: Viewport.Center? = null
    private var cachedGrid = PaperGrid.NONE
    private var cachedFrames: List<org.sketchfield.core.canvas.PageFrame> = emptyList()
    private var cachedW = 0
    private var cachedH = 0
    private val pen = CanvasPen(sheet.page.camera)
    private val clipRect = Rect()
    var stamps = 0L
        private set
    var rebuilds = 0L
        private set

    fun invalidate() {
        valid = false
    }

    fun clear() {
        valid = false
        cachedDoc = null
        cachedLayers = null
        cachedCenter = null
        bitmap?.recycle()
        bitmap = null
        backing = null
        cachedW = 0
        cachedH = 0
    }

    private fun eligible(width: Int, height: Int): StrokeDocument? {
        if (blocked || width <= 0 || height <= 0 || width != sheet.width || height != sheet.height) return null
        if (width.toLong() * height > MAX_PIXELS) return null
        val page = sheet.page
        val doc = page.document ?: return null
        if (!page.topDraft || page.isNavigating || page.hasEraser ||
            page.imageSelection.enabled || page.strokeSelection.enabled ||
            page.selectedTextId != null || page.ruler.visible || page.symmetry.active ||
            page.paperTone != org.sketchfield.core.canvas.PaperTone.WHITE) return null
        val topLayer = doc.layers.lastOrNull { it.visible } ?: return null
        if (topLayer.opacity < 1f) return null
        return doc
    }

    private fun ensureBitmap(width: Int, height: Int): Canvas? {
        val existing = bitmap
        if (existing != null && existing.width == width && existing.height == height) return backing
        clear()
        return try {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bmp.density = Bitmap.DENSITY_NONE
            bitmap = bmp
            Canvas(bmp).also { backing = it }
        } catch (_: OutOfMemoryError) {
            blocked = true
            null
        }
    }

    private fun recordKey(doc: StrokeDocument, width: Int, height: Int) {
        cachedDoc = doc
        cachedRevision = doc.revision
        cachedStrokeCount = doc.strokeCount
        cachedLastStrokeId = if (doc.strokeCount > 0) doc[doc.strokeCount - 1].id else -1L
        cachedImageCount = doc.images.size
        cachedTextCount = doc.textCount
        cachedLayers = doc.layers
        cachedCenter = sheet.page.camera.center(width, height)
        cachedGrid = sheet.page.paperGrid
        cachedFrames = sheet.page.pageFrames
        cachedW = width
        cachedH = height
        valid = true
    }

    /**
     * Draw the current scene into [target] using the O(1) backing cache when eligible.
     * Returns true when handled; false falls back to direct vector replay.
     */
    fun draw(target: Canvas, width: Int, height: Int, fullDamage: Boolean): Boolean {
        val doc = eligible(width, height) ?: run {
            valid = false
            return false
        }
        val page = sheet.page
        val center = page.camera.center(width, height)
        val sameBase = valid && bitmap != null && cachedW == width && cachedH == height &&
            cachedDoc === doc && cachedLayers === doc.layers &&
            cachedCenter == center && cachedGrid == page.paperGrid &&
            cachedFrames == page.pageFrames &&
            cachedImageCount == doc.images.size && cachedTextCount == doc.textCount

        if (sameBase && doc.revision == cachedRevision && doc.strokeCount == cachedStrokeCount) {
            blit(target, width, height)
            if (page.hasPenContact) page.drawActiveDraft(target)
            sheet.recordCachedSceneDraw()
            return true
        }

        // Never bake an in-progress draft into the committed scene cache.
        if (page.hasPenContact) return false

        if (sameBase && canStampAppends(doc)) {
            val canvas = checkNotNull(backing)
            for (i in cachedStrokeCount until doc.strokeCount) {
                pen.draw(canvas, doc[i])
            }
            recordKey(doc, width, height)
            stamps++
            blit(target, width, height)
            sheet.recordCachedSceneDraw()
            return true
        }

        if (!fullDamage) {
            // Partial repaint after an erase/undo/non-append edit: invalidate cache and let direct
            // clipped vector replay stay fast without forcing a full-viewport cache rebuild here.
            valid = false
            return false
        }

        val canvas = ensureBitmap(width, height) ?: return false
        canvas.drawColor(Color.WHITE)
        sheet.drawScene(canvas)
        recordKey(doc, width, height)
        rebuilds++
        blit(target, width, height)
        return true
    }

    private fun canStampAppends(doc: StrokeDocument): Boolean {
        val added = doc.strokeCount - cachedStrokeCount
        if (added !in 1..MAX_STAMP_BATCH) return false
        if (doc.revision - cachedRevision != added.toLong()) return false
        if (cachedStrokeCount > 0 && doc[cachedStrokeCount - 1].id != cachedLastStrokeId) return false
        val activeLayer = doc.activeLayerId
        for (i in cachedStrokeCount until doc.strokeCount) {
            if (doc[i].layerId != activeLayer) return false
        }
        return true
    }

    private fun blit(target: Canvas, width: Int, height: Int) {
        val bmp = checkNotNull(bitmap)
        if (target.getClipBounds(clipRect) && clipRect.intersect(0, 0, width, height)) {
            target.drawBitmap(bmp, clipRect, clipRect, null)
        } else {
            target.drawBitmap(bmp, 0f, 0f, null)
        }
    }

    /** Instant snapshot copy for two-finger navigation preview without replaying the vector scene. */
    fun copyPreview(target: Canvas, previewW: Int, previewH: Int): Boolean {
        val doc = eligible(cachedW, cachedH) ?: return false
        if (!valid) return false
        val bmp = bitmap ?: return false
        val page = sheet.page
        if (cachedDoc !== doc || cachedRevision != doc.revision || cachedLayers !== doc.layers ||
            cachedGrid != page.paperGrid || cachedCenter != page.camera.center(cachedW, cachedH)) {
            return false
        }
        target.drawBitmap(bmp, Rect(0, 0, cachedW, cachedH), Rect(0, 0, previewW, previewH), null)
        return true
    }

    private companion object {
        const val MAX_PIXELS = 6_000_000L // Covers 1860x2480 Note Air 3 C (4.6M px) with headroom.
        const val MAX_STAMP_BATCH = 24
    }
}
