package org.sketchfield.prototype.editor

import android.graphics.Color
import android.graphics.pdf.PdfDocument
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.prototype.backup.PortableBackup

/** Vector PDF export of the current view on the transfer worker. */
internal object ViewPdf {
    const val MIME = "application/pdf"
    private const val MAX_EDGE_PT = 1440

    fun write(
        region: ViewPng.Region,
        snapshot: StrokeDocument.Snapshot,
        readCreated: () -> InputStream,
        writeCreated: () -> OutputStream,
    ) {
        if (region.width <= 0 || region.height <= 0) throw ViewPng.UnusableRegion()
        val camera = try {
            Viewport(region.left, region.top, region.scale, region.angle)
        } catch (_: IllegalArgumentException) {
            throw ViewPng.UnusableRegion()
        }
        val bounds = camera.worldBounds(0.0, 0.0, region.width.toDouble(), region.height.toDouble())
        if (!bounds.left.isFinite() || !bounds.top.isFinite() || !bounds.right.isFinite() ||
            !bounds.bottom.isFinite() || bounds.left >= bounds.right || bounds.top >= bounds.bottom) {
            throw ViewPng.UnusableRegion()
        }
        val shrink = minOf(0.75, MAX_EDGE_PT.toDouble() / maxOf(region.width, region.height))
        val pageWidth = (region.width * shrink).roundToInt().coerceAtLeast(1)
        val pageHeight = (region.height * shrink).roundToInt().coerceAtLeast(1)

        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, 1).create())
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)
            canvas.scale(pageWidth.toFloat() / region.width, pageHeight.toFloat() / region.height)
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
            pdf.finishPage(page)
            if (readCreated().use { it.read() } != -1) throw PortableBackup.NotEmpty()
            writeCreated().use { pdf.writeTo(it) }
        } catch (e: OutOfMemoryError) {
            throw IOException("Could not allocate PDF", e)
        } finally {
            pdf.close()
        }
    }
}
