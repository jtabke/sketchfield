package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import org.sketchfield.prototype.editor.InkStageTimings.Stage.DRAFT_RASTER
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

/** Reuse one bounded software buffer for the active append-only translucent contact. */
internal class TranslucentDraft(private val pen: CanvasPen, private val timings: () -> InkStageTimings?) {
    private var raster: Bitmap? = null
    private var target: Canvas? = null
    private var applied = 0
    private val opacity = Paint()
    internal var renderedSamples = 0L
        private set

    fun reset() { applied = 0 }

    // Only compare small terminal batches. For larger ones a conservative post is cheaper.
    private val beforePixels by lazy { IntArray(MAX_COMPARE_PIXELS) }
    private val afterPixels by lazy { IntArray(MAX_COMPARE_PIXELS) }

    fun appendChanges(width: Int, height: Int, samples: List<StrokeSample>, start: Int, size: PenSize,
        style: InkStyle, color: InkColor, terminal: Rect): Boolean {
        if (terminal.isEmpty) return false
        val bitmap = raster ?: return true
        val w = terminal.width()
        val h = terminal.height()
        if (applied != start || bitmap.width != width || bitmap.height != height ||
            w.toLong() * h > MAX_COMPARE_PIXELS) return true
        fun read(pixels: IntArray) = bitmap.getPixels(pixels, 0, w, terminal.left, terminal.top, w, h)
        read(beforePixels)
        update(width, height, samples, size, style, color)
        read(afterPixels)
        return (0 until w * h).any { beforePixels[it] != afterPixels[it] }
    }

    fun draw(canvas: Canvas, width: Int, height: Int, samples: List<StrokeSample>, size: PenSize,
        style: InkStyle, color: InkColor): Boolean {
        val bitmap = update(width, height, samples, size, style, color) ?: return false
        opacity.alpha = if (style == InkStyle.HIGHLIGHTER) HIGHLIGHTER_ALPHA else 255
        canvas.drawBitmap(bitmap, 0f, 0f, opacity)
        return true
    }

    private fun update(width: Int, height: Int, samples: List<StrokeSample>, size: PenSize,
        style: InkStyle, color: InkColor): Bitmap? {
        val existing = raster
        if (existing != null && existing.width == width && existing.height == height && applied == samples.size &&
            applied != 0) return existing
        return timings().measure(DRAFT_RASTER) { rasterize(width, height, samples, size, style, color) }
    }

    private fun rasterize(width: Int, height: Int, samples: List<StrokeSample>, size: PenSize,
        style: InkStyle, color: InkColor): Bitmap? {
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS || samples.isEmpty()) return null
        var bitmap = raster
        if (bitmap == null || bitmap.width != width || bitmap.height != height) {
            bitmap = try { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }
            catch (_: OutOfMemoryError) { return null }
            bitmap.density = Bitmap.DENSITY_NONE
            raster = bitmap
            target = Canvas(bitmap)
            reset()
        }
        if (applied == 0) bitmap.eraseColor(Color.TRANSPARENT)
        if (applied < samples.size) {
            pen.drawDraftDelta(checkNotNull(target), samples, applied, size, style, color)
            renderedSamples += samples.size - applied
            applied = samples.size
        }
        return bitmap
    }

    companion object {
        // About 20 MiB, including the target Note Air 3 C screen. Larger surfaces replay directly.
        const val MAX_PIXELS = 5_242_880L
        private const val MAX_COMPARE_PIXELS = 4096
    }
}
