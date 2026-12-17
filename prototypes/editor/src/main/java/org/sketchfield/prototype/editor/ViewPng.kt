package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkBounds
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

        companion object {
            /** Build a crisp unrotated Region fitting the entire visible content of [snapshot]. */
            fun forEntireCanvas(snapshot: StrokeDocument.Snapshot, margin: Double = 32.0): Region? {
                val visibleIds = snapshot.layers.filter { it.visible }.mapTo(HashSet()) { it.id }
                var acc: InkBounds? = null
                for (s in snapshot.visibleStrokes()) acc = acc?.union(s.inkBounds) ?: s.inkBounds
                for (img in snapshot.images) if (img.layerId in visibleIds) {
                    val ib = InkBounds.of(img.bounds.left, img.bounds.top, img.bounds.right, img.bounds.bottom)
                    acc = acc?.union(ib) ?: ib
                }
                for (txt in snapshot.texts) if (txt.layerId in visibleIds) acc = acc?.union(txt.inkBounds) ?: txt.inkBounds
                val b = acc ?: return null
                val worldW = (b.right - b.left + margin * 2.0).coerceAtLeast(1.0)
                val worldH = (b.bottom - b.top + margin * 2.0).coerceAtLeast(1.0)
                val scale = (MAX_EDGE.toDouble() / maxOf(worldW, worldH)).coerceIn(0.125, 4.0)
                val pxW = (worldW * scale).roundToInt().coerceIn(1, MAX_EDGE)
                val pxH = (worldH * scale).roundToInt().coerceIn(1, MAX_EDGE)
                return Region(pxW, pxH, b.left - margin, b.top - margin, scale, 0.0)
            }
        }
    }

    fun write(
        region: Region,
        snapshot: StrokeDocument.Snapshot,
        readCreated: () -> InputStream,
        writeCreated: () -> OutputStream,
        transparentBackground: Boolean = false,
        paperGrid: PaperGrid = PaperGrid.NONE,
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
                bitmap.eraseColor(if (transparentBackground) Color.TRANSPARENT else Color.WHITE)
                val canvas = Canvas(bitmap)
                // Map the entire sheet rectangle onto the raster, to the nearest output pixel.
                canvas.scale(width.toFloat() / region.width, height.toFloat() / region.height)
                canvas.clipRect(0f, 0f, region.width.toFloat(), region.height.toFloat())
                if (paperGrid != PaperGrid.NONE) {
                    CanvasGrid(camera).draw(canvas, paperGrid)
                }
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
