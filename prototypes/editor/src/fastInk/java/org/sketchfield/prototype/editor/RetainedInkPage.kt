package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.DocumentImage
import org.sketchfield.core.document.DocumentText
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.prototype.editor.InkStageTimings.Stage.RETAINED_BUILD

/** Disposable RGB_565 opaque pixels beneath an append-only Android contact. Never document state. */
internal class RetainedInkPage(private val page: EditorPage, private val timings: InkStageTimings?) {
    private var raster: Bitmap? = null
    private var backing: Canvas? = null
    private var document: StrokeDocument? = null
    private var revision = -1L
    private var center: Viewport.Center? = null
    private var cachedGrid = PaperGrid.NONE
    private var prepared = false
    private var blocked = false
    private var clearedRows = 0
    private var gridDrawn = false
    private var plannedStrokes: List<Stroke> = emptyList()
    private var plannedImages: List<DocumentImage> = emptyList()
    private var plannedTexts: List<DocumentText> = emptyList()
    private var layerIndex = 0
    private var imageIndex = 0
    private var strokeIndex = 0
    private var sampleOffset = 0
    private var bounds: InkBounds? = null
    private val pen = CanvasPen(page.camera)
    private val images = CanvasImages(page.camera)
    private val texts = CanvasTexts(page.camera)
    private val grid = CanvasGrid(page.camera)
    var steps = 0L
        private set
    var builds = 0L
        private set
    var promotions = 0L
        private set
    var unchangedLifts = 0L
        private set

    fun clear() {
        document = null
        prepared = false
        plannedStrokes = emptyList()
        plannedImages = emptyList()
        plannedTexts = emptyList()
        raster?.recycle()
        raster = null
        backing = null
    }

    private var keyWidth = 0
    private var keyHeight = 0

    private fun sameKey(doc: StrokeDocument, rev: Long, width: Int, height: Int) =
        document === doc && revision == rev && keyWidth == width && keyHeight == height &&
            cachedGrid == page.paperGrid && center == page.camera.center(width, height)

    fun ready(width: Int, height: Int): Boolean = page.document?.let {
        !page.imageSelection.enabled && page.topDraft && prepared && sameKey(it, it.revision, width, height)
    } == true

    fun needsPreparation(width: Int, height: Int): Boolean {
        val doc = page.document ?: return false
        return !page.imageSelection.enabled && page.topDraft && width > 0 && height > 0 &&
            width.toLong() * height <= TranslucentDraft.MAX_PIXELS &&
            (!sameKey(doc, doc.revision, width, height) || (!prepared && !blocked))
    }

    /** A preparation step never posts pixels or runs inside touch or surface drawing. */
    fun prepare(width: Int, height: Int) {
        if (!needsPreparation(width, height)) return
        val doc = checkNotNull(page.document)
        timings.measure(RETAINED_BUILD) {
            steps++
            if (!sameKey(doc, doc.revision, width, height)) {
                if (raster?.width != width || raster?.height != height) clear()
                document = doc
                revision = doc.revision
                keyWidth = width
                keyHeight = height
                cachedGrid = page.paperGrid
                center = page.camera.center(width, height)
                val visible = page.camera.worldBounds(-1.0, -1.0, width + 1.0, height + 1.0)
                bounds = visible
                plannedStrokes = doc.visibleStrokesIn(visible.left, visible.top, visible.right, visible.bottom)
                plannedImages = if (doc.hasImages) doc.images else emptyList()
                plannedTexts = if (doc.textCount > 0) doc.visibleTexts(visible.left, visible.top, visible.right, visible.bottom) else emptyList()
                clearedRows = 0
                gridDrawn = false
                layerIndex = 0
                imageIndex = 0
                strokeIndex = 0
                sampleOffset = 0
                prepared = false
                blocked = false
            }
            if (raster == null) {
                val bitmap = try { Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565) }
                catch (_: OutOfMemoryError) { blocked = true; return }
                bitmap.density = Bitmap.DENSITY_NONE
                raster = bitmap
                backing = Canvas(bitmap)
                return // Do not combine the allocation with replay in the same callback.
            }
            val canvas = checkNotNull(backing)
            val deadline = System.nanoTime() + SLICE_NS
            if (clearedRows < height) {
                val bottom = minOf(height, clearedRows + maxOf(1, CLEAR_PIXELS / width))
                val save = canvas.save()
                try {
                    canvas.clipRect(0, clearedRows, width, bottom)
                    canvas.drawColor(Color.WHITE)
                } finally { canvas.restoreToCount(save) }
                clearedRows = bottom
                if (bottom < height || System.nanoTime() >= deadline) return
            }
            if (!gridDrawn) {
                grid.draw(canvas, cachedGrid)
                gridDrawn = true
                if (cachedGrid != PaperGrid.NONE && System.nanoTime() >= deadline) return
            }
            val visible = checkNotNull(bounds)
            val layers = doc.layers
            var visits = 0
            while (layerIndex < layers.size && visits < MAX_VISITS && System.nanoTime() < deadline) {
                val layer = layers[layerIndex]
                if (!layer.visible) {
                    layerIndex++; imageIndex = 0; continue
                }
                if (layer.opacity < 1f) {
                    var layerSamples = 0
                    var endStroke = strokeIndex
                    while (endStroke < plannedStrokes.size && plannedStrokes[endStroke].layerId == layer.id) {
                        layerSamples += plannedStrokes[endStroke].samples.size
                        endStroke++
                    }
                    if (layerSamples > MAX_TRANSLUCENT_SAMPLES) {
                        blocked = true
                        return
                    }
                    val hasImages = plannedImages.any { it.layerId == layer.id && it.bounds.intersects(visible) }
                    val hasTexts = plannedTexts.any { it.layerId == layer.id }
                    if (hasImages || endStroke > strokeIndex || hasTexts) {
                        val save = canvas.saveLayerAlpha(null, (layer.opacity * 255f).roundToInt().coerceIn(0, 255))
                        try {
                            for (img in plannedImages) {
                                if (img.layerId == layer.id && img.bounds.intersects(visible)) {
                                    images.draw(canvas, img)
                                    visits += 8
                                }
                            }
                            while (strokeIndex < endStroke) {
                                pen.draw(canvas, plannedStrokes[strokeIndex++])
                                visits++
                            }
                            if (hasTexts) {
                                texts.draw(canvas, plannedTexts, layer.id)
                                visits += 4
                            }
                        } finally {
                            canvas.restoreToCount(save)
                        }
                    }
                    layerIndex++
                    imageIndex = 0
                    continue
                }
                while (imageIndex < plannedImages.size && visits < MAX_VISITS && System.nanoTime() < deadline) {
                    val img = plannedImages[imageIndex++]
                    if (img.layerId == layer.id && img.bounds.intersects(visible)) {
                        images.draw(canvas, img)
                        visits += 8
                    }
                }
                if (imageIndex < plannedImages.size) break

                while (strokeIndex < plannedStrokes.size && plannedStrokes[strokeIndex].layerId == layer.id &&
                    visits < MAX_VISITS && System.nanoTime() < deadline) {
                    val stroke = plannedStrokes[strokeIndex]
                    val total = stroke.samples.size
                    if (!stroke.style.isTranslucent && total > MAX_SLICE_SAMPLES) {
                        val end = minOf(total, sampleOffset + MAX_SLICE_SAMPLES)
                        pen.drawOpaqueSlice(canvas, stroke, sampleOffset, end)
                        visits += 16
                        if (end < total) {
                            sampleOffset = end
                            break
                        }
                        sampleOffset = 0
                        strokeIndex++
                    } else if (total > MAX_TRANSLUCENT_SAMPLES) {
                        blocked = true
                        return
                    } else {
                        pen.draw(canvas, stroke)
                        strokeIndex++
                        visits++
                    }
                }
                if (strokeIndex >= plannedStrokes.size || plannedStrokes[strokeIndex].layerId != layer.id) {
                    if (plannedTexts.isNotEmpty()) texts.draw(canvas, plannedTexts, layer.id)
                    layerIndex++
                    imageIndex = 0
                }
            }
            if (layerIndex >= layers.size) {
                plannedStrokes = emptyList()
                plannedImages = emptyList()
                plannedTexts = emptyList()
                prepared = true
                builds++
            }
        }
    }

    /** Fast half-res copy of an already-prepared underlay for zero-hitch pan/zoom startup. */
    fun copyPreview(target: Canvas, targetWidth: Int, targetHeight: Int): Boolean {
        val src = raster ?: return false
        if (!ready(keyWidth, keyHeight) || keyWidth <= 0 || keyHeight <= 0) return false
        val saved = target.save()
        try {
            target.scale(targetWidth.toFloat() / src.width, targetHeight.toFloat() / src.height)
            target.drawBitmap(src, 0f, 0f, null)
        } finally {
            target.restoreToCount(saved)
        }
        return true
    }

    /** The holder may enlarge damage, so only a fully prepared underlay can be used. */
    fun draw(target: Canvas, width: Int, height: Int): Boolean {
        if (page.isNavigating || page.hasEraser || !ready(width, height)) return false
        target.drawBitmap(checkNotNull(raster), 0f, 0f, null)
        return page.drawTopDraftOnly(target)
    }

    /** Fold the complete stroke into the already-current underlay. Only changed UP pixels need posting. */
    fun promote(before: Long, start: Int, width: Int, height: Int, total: Rect, terminal: Rect,
        damage: (Rect) -> Unit): Boolean {
        val doc = page.document ?: return false
        if (!prepared || doc.activeLayer.opacity < 1f || !sameKey(doc, before, width, height)) return false
        val changed = page.translucentTerminalChanges(start, terminal)
        if (!total.isEmpty) {
            val canvas = checkNotNull(backing)
            val save = canvas.save()
            val drawn = try {
                canvas.clipRect(total)
                page.drawTranslucentDraft(canvas)
            } finally { canvas.restoreToCount(save) }
            if (!drawn) return false
        }
        revision = doc.revision
        promotions++
        if (changed) damage(terminal) else unchangedLifts++
        return true
    }

    private companion object {
        const val SLICE_NS = 2_000_000L // Soft budget: cannot preempt allocator or one Canvas stroke.
        const val CLEAR_PIXELS = 512 * 1024
        const val MAX_VISITS = 64
        const val MAX_SLICE_SAMPLES = 512
        const val MAX_TRANSLUCENT_SAMPLES = 4096
    }
}
