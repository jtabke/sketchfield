package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import kotlin.math.ceil
import kotlin.math.floor
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.editor.InkStageTimings.Stage.DRAFT_RASTER

/** Reuse one bounded software buffer for the active append-only translucent contact. */
internal class TranslucentDraft(
    private val pen: CanvasPen,
    private val camera: Viewport,
    private val timings: () -> InkStageTimings?,
) {
    private var raster: Bitmap? = null
    private var target: Canvas? = null
    private var applied = 0
    private val dirty = Rect()
    private val projected = FloatArray(4)
    private val opacity = Paint()
    internal var renderedSamples = 0L
        private set

    fun reset() { applied = 0 }

    // Only compare small terminal batches. For larger ones a conservative post is cheaper.
    private val beforePixels by lazy { IntArray(MAX_COMPARE_PIXELS) }
    private val afterPixels by lazy { IntArray(MAX_COMPARE_PIXELS) }

    fun appendChanges(width: Int, height: Int, samples: List<StrokeSample>, start: Int, size: PenSize,
        style: InkStyle, color: InkColor, terminal: Rect, widthScale: Float = 1f): Boolean {
        if (terminal.isEmpty) return false
        val bitmap = raster ?: return true
        if (applied == start && start > 0 && start == samples.size - 1) {
            val prev = samples[start - 1]
            val last = samples[start]
            if (prev.x == last.x && prev.y == last.y &&
                (style == InkStyle.HIGHLIGHTER || prev.pressure == last.pressure)) {
                applied = samples.size
                return false
            }
        }
        val w = terminal.width()
        val h = terminal.height()
        if (applied != start || bitmap.width != width || bitmap.height != height ||
            w.toLong() * h > MAX_COMPARE_PIXELS) return true
        fun read(pixels: IntArray) = bitmap.getPixels(pixels, 0, w, terminal.left, terminal.top, w, h)
        read(beforePixels)
        update(width, height, samples, size, style, color, widthScale)
        read(afterPixels)
        return (0 until w * h).any { beforePixels[it] != afterPixels[it] }
    }

    fun draw(canvas: Canvas, width: Int, height: Int, samples: List<StrokeSample>, size: PenSize,
        style: InkStyle, color: InkColor, widthScale: Float = 1f): Boolean {
        val bitmap = update(width, height, samples, size, style, color, widthScale) ?: return false
        if (dirty.isEmpty) return true
        opacity.alpha = when {
            style != InkStyle.HIGHLIGHTER -> 255
            color == InkColor.WHITE -> WHITE_MARKER_ALPHA
            else -> HIGHLIGHTER_ALPHA
        }
        opacity.blendMode = if (style == InkStyle.HIGHLIGHTER && color != InkColor.WHITE) BlendMode.MULTIPLY else null
        canvas.drawBitmap(bitmap, dirty, dirty, opacity)
        return true
    }

    private fun update(width: Int, height: Int, samples: List<StrokeSample>, size: PenSize,
        style: InkStyle, color: InkColor, widthScale: Float): Bitmap? {
        val existing = raster
        if (existing != null && existing.width == width && existing.height == height && applied == samples.size &&
            applied != 0) return existing
        return timings().measure(DRAFT_RASTER) { rasterize(width, height, samples, size, style, color, widthScale) }
    }

    private fun rasterize(width: Int, height: Int, samples: List<StrokeSample>, size: PenSize,
        style: InkStyle, color: InkColor, widthScale: Float): Bitmap? {
        if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS || samples.isEmpty()) return null
        var bitmap = raster
        var fresh = false
        if (bitmap == null || bitmap.width != width || bitmap.height != height) {
            bitmap = try { Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }
            catch (_: OutOfMemoryError) { return null }
            bitmap.density = Bitmap.DENSITY_NONE
            raster = bitmap
            target = Canvas(bitmap)
            dirty.setEmpty()
            reset()
            fresh = true
        }
        val canvas = checkNotNull(target)
        if (applied == 0 && !fresh && !dirty.isEmpty) {
            val save = canvas.save()
            try {
                canvas.clipRect(dirty)
                canvas.drawColor(Color.TRANSPARENT, BlendMode.CLEAR)
            } finally { canvas.restoreToCount(save) }
            dirty.setEmpty()
        }
        if (applied < samples.size) {
            val deltaStart = maxOf(0, applied - 1)
            pen.drawDraftDelta(canvas, samples, applied, size, style, color, widthScale)
            renderedSamples += samples.size - applied
            applied = samples.size
            val b = BasicPen.bounds(samples.subList(deltaStart, samples.size), size, style, widthScale)
            camera.projectBounds(b, projected)
            val l = floor(projected[0] - 2f).toInt().coerceIn(0, width)
            val t = floor(projected[1] - 2f).toInt().coerceIn(0, height)
            val r = ceil(projected[2] + 2f).toInt().coerceIn(0, width)
            val bot = ceil(projected[3] + 2f).toInt().coerceIn(0, height)
            if (l < r && t < bot) dirty.union(l, t, r, bot)
        }
        return bitmap
    }

    companion object {
        // About 20 MiB, including the target Note Air 3 C screen. Larger surfaces replay directly.
        const val MAX_PIXELS = 5_242_880L
        private const val MAX_COMPARE_PIXELS = 4096
    }
}
