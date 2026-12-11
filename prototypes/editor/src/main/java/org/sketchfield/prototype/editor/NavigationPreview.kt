package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument

/**
 * Lightweight RGB_565 viewport snapshot used only while actively panning/pinching/rotating a dense
 * scene. Replaced by one crisp vector redraw as soon as the two-finger gesture settles.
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
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    val isActive get() = active

    fun begin(width: Int, height: Int, camera: Viewport, doc: StrokeDocument, drawCommitted: (Canvas) -> Unit) {
        if (active || width <= 0 || height <= 0) return
        if (doc.strokeCount < DENSE_STROKE_THRESHOLD && !doc.hasImages) return
        if (width.toLong() * height > TranslucentDraft.MAX_PIXELS) return
        var bmp = snapshot
        if (bmp == null || bmp.width != width || bmp.height != height) {
            bmp?.recycle()
            bmp = try { Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565) }
            catch (_: OutOfMemoryError) { snapshot = null; canvas = null; return }
            bmp.density = Bitmap.DENSITY_NONE
            snapshot = bmp
            canvas = Canvas(bmp)
        }
        val target = checkNotNull(canvas)
        target.drawColor(Color.WHITE)
        drawCommitted(target)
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
        matrix.reset()
        val deltaDeg = Math.toDegrees(camera.angle - snapAngle).toFloat()
        if (deltaDeg != 0f) matrix.postRotate(deltaDeg)
        val ratio = (camera.scale / snapScale).toFloat()
        if (ratio != 1f) matrix.postScale(ratio, ratio)
        matrix.postTranslate(camera.viewX(snapLeft, snapTop), camera.viewY(snapTop, snapLeft))
        target.drawBitmap(bmp, matrix, paint)
        return true
    }

    private companion object {
        const val DENSE_STROKE_THRESHOLD = 64
    }
}
