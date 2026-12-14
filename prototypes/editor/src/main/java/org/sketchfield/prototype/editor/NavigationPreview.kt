package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.widget.ImageView
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument

/**
 * Half-resolution RGB_565 viewport snapshot used while actively panning/pinching/rotating so
 * software SurfaceView blits stay under a few milliseconds. Replaced by one crisp vector redraw
 * as soon as the two-finger gesture settles.
 */
internal class NavigationPreview {
    private var snapshot: Bitmap? = null
    private var canvas: Canvas? = null
    private var active = false
    private var snapLeft = 0.0
    private var snapTop = 0.0
    private var snapScale = 1.0
    private var snapAngle = 0.0
    private var snapWidth = 0
    private var snapHeight = 0
    private val matrix = Matrix()
    // Nearest-neighbor blit avoids costly CPU bilinear filtering on 4.6M-pixel E Ink surfaces.
    private val blitPaint = Paint()
    private val whitePaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    val isActive get() = active
    val bitmap: Bitmap? get() = if (active) snapshot else null

    /** Hardware-accelerated zero-copy transform on an ImageView during pan/zoom/rotate. */
    fun applyToView(image: ImageView, width: Int, height: Int, camera: Viewport): Boolean {
        if (!active || snapshot == null || width != snapWidth || height != snapHeight) return false
        val ratio = (camera.scale / snapScale).toFloat()
        val deltaDeg = Math.toDegrees(camera.angle - snapAngle).toFloat()
        image.pivotX = 0f
        image.pivotY = 0f
        image.scaleX = ratio
        image.scaleY = ratio
        image.rotation = deltaDeg
        image.translationX = camera.viewX(snapLeft, snapTop)
        image.translationY = camera.viewY(snapTop, snapLeft)
        return true
    }

    fun begin(
        width: Int,
        height: Int,
        camera: Viewport,
        doc: StrokeDocument,
        grid: PaperGrid,
        copyCached: ((Canvas, Int, Int) -> Boolean)?,
        drawCommitted: (Canvas) -> Unit,
    ) {
        if (active || width <= 0 || height <= 0) return
        if (doc.strokeCount == 0 && !doc.hasImages && grid == PaperGrid.NONE) return
        if (width.toLong() * height > TranslucentDraft.MAX_PIXELS) return
        val bw = maxOf(1, (width + 1) / 2)
        val bh = maxOf(1, (height + 1) / 2)
        var bmp = snapshot
        if (bmp == null || bmp.width != bw || bmp.height != bh) {
            bmp?.recycle()
            bmp = try { Bitmap.createBitmap(bw, bh, Bitmap.Config.RGB_565) }
            catch (_: OutOfMemoryError) { snapshot = null; canvas = null; return }
            bmp.density = Bitmap.DENSITY_NONE
            snapshot = bmp
            canvas = Canvas(bmp)
        }
        val target = checkNotNull(canvas)
        if (copyCached?.invoke(target, bw, bh) != true) {
            target.drawColor(Color.WHITE)
            val saved = target.save()
            try {
                target.scale(bw.toFloat() / width, bh.toFloat() / height)
                drawCommitted(target)
            } finally {
                target.restoreToCount(saved)
            }
        }
        snapLeft = camera.worldX(0.0, 0.0)
        snapTop = camera.worldY(0.0, 0.0)
        snapScale = camera.scale
        snapAngle = camera.angle
        snapWidth = width
        snapHeight = height
        active = true
    }

    /** Returns true if a settle vector redraw is needed. */
    fun end(): Boolean {
        if (!active) return false
        active = false
        return true
    }

    fun draw(target: Canvas, width: Int, height: Int, camera: Viewport): Boolean {
        val bmp = snapshot ?: return false
        if (!active || width != snapWidth || height != snapHeight) return false
        val deltaDeg = Math.toDegrees(camera.angle - snapAngle).toFloat()
        val ratio = (camera.scale / snapScale).toFloat()
        val tx = camera.viewX(snapLeft, snapTop)
        val ty = camera.viewY(snapTop, snapLeft)
        val sx = (width.toFloat() / bmp.width) * ratio
        val sy = (height.toFloat() / bmp.height) * ratio
        val wf = width.toFloat()
        val hf = height.toFloat()
        if (deltaDeg == 0f) {
            // Paint only the newly exposed white margins instead of clearing the full 4.6M-pixel buffer.
            val right = tx + width * ratio
            val bottom = ty + height * ratio
            if (ty > 0f) target.drawRect(0f, 0f, wf, minOf(ty, hf), whitePaint)
            if (bottom < hf) target.drawRect(0f, maxOf(0f, bottom), wf, hf, whitePaint)
            val midTop = maxOf(0f, ty)
            val midBottom = minOf(hf, bottom)
            if (midTop < midBottom) {
                if (tx > 0f) target.drawRect(0f, midTop, minOf(tx, wf), midBottom, whitePaint)
                if (right < wf) target.drawRect(maxOf(0f, right), midTop, wf, midBottom, whitePaint)
            }
        } else {
            target.drawColor(Color.WHITE)
        }
        matrix.reset()
        matrix.postScale(sx, sy)
        if (deltaDeg != 0f) matrix.postRotate(deltaDeg)
        matrix.postTranslate(tx, ty)
        target.drawBitmap(bmp, matrix, blitPaint)
        return true
    }
}
