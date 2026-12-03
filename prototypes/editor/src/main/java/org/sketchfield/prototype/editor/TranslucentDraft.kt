package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

/** Reuse one bounded software buffer for the active append-only translucent contact. */
internal class TranslucentDraft(private val pen: CanvasPen) {
    private var raster: Bitmap? = null
    private var target: Canvas? = null
    private var applied = 0
    private val opacity = Paint()
    internal var renderedSamples = 0L
        private set

    fun reset() { applied = 0 }

    fun draw(canvas: Canvas, width: Int, height: Int, samples: List<StrokeSample>, size: PenSize,
        style: InkStyle, color: InkColor): Boolean {
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS || samples.isEmpty()) return false
        var bitmap = raster
        if (bitmap == null || bitmap.width != width || bitmap.height != height) {
            bitmap = try { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }
            catch (_: OutOfMemoryError) { return false }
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
        opacity.alpha = if (style == InkStyle.HIGHLIGHTER) 80 else 255
        canvas.drawBitmap(bitmap, 0f, 0f, opacity)
        return true
    }

    // About 20 MiB, including the target Note Air 3 C screen. Larger surfaces can replay directly.
    private companion object { const val MAX_PIXELS = 5_242_880L }
}
