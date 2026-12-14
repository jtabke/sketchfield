package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.util.LruCache
import java.util.UUID
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument

/** Frame the saved drawing, independent of the last pan and zoom in the editor. */
internal object SketchPreview {
    fun render(document: StrokeDocument): Bitmap {
        val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            val bounds = document.sceneBounds() ?: return bitmap
            val scale = minOf(5.0, (WIDTH - 20.0) / (bounds.right - bounds.left),
                (HEIGHT - 20.0) / (bounds.bottom - bounds.top))
            val cameraScale = maxOf(.125, scale)
            val shrink = (scale / cameraScale).toFloat()
            check(shrink > 0f) { "Drawing does not fit a preview" }
            val camera = Viewport(bounds.left * .5 + bounds.right * .5,
                bounds.top * .5 + bounds.bottom * .5, cameraScale)
            val pen = CanvasPen(camera)
            val canvas = Canvas(bitmap)
            canvas.translate(WIDTH * .5f, HEIGHT * .5f)
            canvas.scale(shrink, shrink)
            val images = document.images
            val strokes = document.visibleStrokes()
            val docTexts = document.texts()
            val raster = CanvasImages(camera)
            val texts = CanvasTexts(camera)
            var strokeIndex = 0
            for (layer in document.layers) {
                if (!layer.visible) continue
                var save = -1
                fun beginLayer() {
                    if (save < 0 && layer.opacity < 1f) {
                        save = canvas.saveLayerAlpha(null, (layer.opacity * 255f).roundToInt().coerceIn(0, 255))
                    }
                }
                try {
                    for (image in images) {
                        if (image.layerId == layer.id) {
                            beginLayer()
                            raster.drawForOutput(canvas, image)
                        }
                    }
                    while (strokeIndex < strokes.size && strokes[strokeIndex].layerId == layer.id) {
                        beginLayer()
                        pen.draw(canvas, strokes[strokeIndex++])
                    }
                    if (docTexts.any { it.layerId == layer.id }) {
                        beginLayer()
                        texts.draw(canvas, docTexts, layer.id)
                    }
                } finally {
                    if (save >= 0) canvas.restoreToCount(save)
                }
            }
            return bitmap
        } catch (e: Throwable) {
            bitmap.recycle()
            throw e
        }
    }

    private const val WIDTH = 256
    private const val HEIGHT = 176
}

/** UI-owned bounded queue and cache. At most one preview job waits on the sketchbook worker. */
internal class SketchPreviews(private val book: Sketchbook) {
    private class Request(val entry: Sketchbook.Entry, var done: (Bitmap?) -> Unit) {
        var obsolete = false
    }

    private val cache = LruCache<Sketchbook.Entry, Result<Bitmap>>(24)
    private val queue = LinkedHashMap<UUID, Request>()
    private var running: Request? = null

    fun request(entry: Sketchbook.Entry, done: (Bitmap?) -> Unit) {
        cache.get(entry)?.let { done(it.getOrNull()); return }
        val current = running
        if (current?.entry == entry && !current.obsolete) {
            current.done = done
            return
        }
        queue.remove(entry.id)
        if (queue.size >= 12) queue.remove(queue.keys.first())
        queue[entry.id] = Request(entry, done)
        next()
    }

    fun invalidate(entry: Sketchbook.Entry) {
        cache.remove(entry)
        queue.remove(entry.id)
        running?.takeIf { it.entry.id == entry.id }?.obsolete = true
    }

    fun dropWaiting() { queue.clear() }

    private fun next() {
        if (running != null || queue.isEmpty()) return
        val request = checkNotNull(queue.remove(queue.keys.first()))
        running = request
        book.preview(request.entry) { result ->
            if (!request.obsolete) {
                cache.put(request.entry, result)
                request.done(result.getOrNull())
            }
            running = null
            next()
        }
    }
}
