package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.prototype.backup.PortableBackup

/** Render committed content on the transfer worker, with no dependency on a live pane. */
internal object ViewPng {
    const val MIME = "image/png"
    private const val MAX_EDGE = 2048

    class UnusableRegion : IOException("No usable drawing area")

    data class Region(val width: Int, val height: Int, val left: Double, val top: Double, val scale: Double, val angle: Double = 0.0) {
        fun outputSize(): Pair<Int, Int>? {
            if (width <= 0 || height <= 0) return null
            val shrink = minOf(1.0, MAX_EDGE.toDouble() / maxOf(width, height))
            val w = (width * shrink).roundToInt()
            val h = (height * shrink).roundToInt()
            return if (w > 0 && h > 0) w to h else null
        }
    }

    fun write(
        region: Region,
        snapshot: StrokeDocument.Snapshot,
        readCreated: () -> InputStream,
        writeCreated: () -> OutputStream,
    ) {
        val (width, height) = region.outputSize() ?: throw UnusableRegion()
        val camera = try {
            Viewport(region.left, region.top, region.scale, region.angle)
        } catch (_: IllegalArgumentException) {
            throw UnusableRegion()
        }
        val bounds = camera.worldBounds(0.0, 0.0, region.width.toDouble(), region.height.toDouble())
        if (!bounds.left.isFinite() || !bounds.top.isFinite() || !bounds.right.isFinite() ||
            !bounds.bottom.isFinite() || bounds.left >= bounds.right || bounds.top >= bounds.bottom) {
            throw UnusableRegion()
        }

        try {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, false)
            try {
                bitmap.eraseColor(Color.WHITE)
                val canvas = Canvas(bitmap)
                // Map the entire sheet rectangle onto the raster, to the nearest output pixel.
                canvas.scale(width.toFloat() / region.width, height.toFloat() / region.height)
                canvas.clipRect(0f, 0f, region.width.toFloat(), region.height.toFloat())
                val pen = CanvasPen(camera)
                val raster = CanvasImages(camera)
                val texts = CanvasTexts(camera)
                val strokes = snapshot.visibleStrokes()
                val images = snapshot.images
                val docTexts = snapshot.texts
                var strokeIndex = 0
                for (layer in snapshot.layers) {
                    if (!layer.visible) continue
                    var save = -1
                    fun beginLayer() {
                        if (save < 0 && layer.opacity < 1f) {
                            save = canvas.saveLayerAlpha(null, (layer.opacity * 255f).roundToInt().coerceIn(0, 255))
                        }
                    }
                    try {
                        for (image in images) {
                            if (image.layerId == layer.id && image.bounds.intersects(bounds)) {
                                beginLayer()
                                raster.drawForOutput(canvas, image)
                            }
                        }
                        while (strokeIndex < strokes.size && strokes[strokeIndex].layerId == layer.id) {
                            val stroke = strokes[strokeIndex++]
                            if (stroke.inkBounds.intersects(bounds.left, bounds.top, bounds.right, bounds.bottom)) {
                                beginLayer()
                                pen.draw(canvas, stroke)
                            }
                        }
                        val layerTexts = docTexts.filter {
                            it.layerId == layer.id && it.inkBounds.intersects(bounds.left, bounds.top, bounds.right, bounds.bottom)
                        }
                        if (layerTexts.isNotEmpty()) {
                            beginLayer()
                            texts.draw(canvas, layerTexts, layer.id)
                        }
                    } finally {
                        if (save >= 0) canvas.restoreToCount(save)
                    }
                }
                if (readCreated().use { it.read() } != -1) throw PortableBackup.NotEmpty()
                writeCreated().use {
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("PNG encoding failed")
                }
            } finally {
                bitmap.recycle()
            }
        } catch (e: OutOfMemoryError) {
            throw IOException("Could not allocate PNG", e)
        }
    }
}
