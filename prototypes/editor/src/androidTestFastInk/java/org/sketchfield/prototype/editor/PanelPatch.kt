package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** Test-only writer. Deliberately bypasses the sheet's normal firmware ownership guard. */
internal class PanelPatch(private val sheet: EditorSheet, separate: Boolean) : AutoCloseable {
    private val scene = sheet.getChildAt(0) as BooxSceneSurface
    private val side = (48 * sheet.resources.displayMetrics.density).roundToInt()
    private val inset = (16 * sheet.resources.displayMetrics.density).roundToInt()
    private val outer = Rect(inset, inset, inset + side, inset + side)
    private val overlay = if (separate) SurfaceView(sheet.context).apply {
        setZOrderMediaOverlay(true)
        sheet.addView(this, FrameLayout.LayoutParams(side, side).apply {
            leftMargin = inset
            topMargin = inset
        })
    } else null
    private val source = overlay ?: scene
    private val area = if (separate) Rect(0, 0, side, side) else outer
    private val shades = intArrayOf(Color.rgb(235, 235, 235), Color.rgb(32, 32, 32))
    private val hues = intArrayOf(Color.rgb(25, 85, 215), Color.rgb(215, 55, 30))
    private val frames = Array(2) { i ->
        Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply {
            eraseColor(shades[i])
            val paint = android.graphics.Paint().apply { color = hues[i] }
            Canvas(this).drawRect(side / 2f, 0f, side.toFloat(), side.toFloat(), paint)
        }
    }
    val ready get() = source.holder.surface.isValid && source.width >= area.right && source.height >= area.bottom

    /** Returns app timestamps, not compositor or panel timestamps. Call on the UI thread. */
    fun post(index: Int): Pair<Long, Long> {
        check(ready)
        val start = SystemClock.uptimeMillis()
        val canvas = checkNotNull(source.holder.lockCanvas(Rect(area))) { "No patch canvas" }
        val clip = canvas.clipBounds
        try {
            // If the holder expands damage, restore dry pixels rather than treating a wider
            // repaint as a valid patch experiment (or accidentally drawing the wet ink in Android).
            if (clip != area && overlay == null) {
                canvas.drawColor(Color.WHITE)
                sheet.page.draw(canvas, showDraft = false)
            }
            canvas.drawBitmap(frames[index], null, area, null)
        } finally { source.holder.unlockCanvasAndPost(canvas) }
        check(clip == area) { "Patch clip expanded: wanted $area, got $clip; discard this trial" }
        return start to SystemClock.uptimeMillis()
    }

    /** PixelCopy samples the submitted Android surface, not the physical panel. */
    fun copy(bitmap: Bitmap, complete: (Boolean) -> Unit) =
        PixelCopy.request(source, Rect(area), bitmap, { complete(it == PixelCopy.SUCCESS) }, Handler(Looper.getMainLooper()))

    fun matches(bitmap: Bitmap, index: Int): Boolean {
        // The opaque holder may quantize to RGB565. The two frames are far apart in color.
        fun near(actual: Int, expected: Int) = Color.alpha(actual) == 255 &&
            kotlin.math.abs(Color.red(actual) - Color.red(expected)) <= 8 &&
            kotlin.math.abs(Color.green(actual) - Color.green(expected)) <= 8 &&
            kotlin.math.abs(Color.blue(actual) - Color.blue(expected)) <= 8
        return near(bitmap.getPixel(bitmap.width / 4, bitmap.height / 2), shades[index]) &&
            near(bitmap.getPixel(3 * bitmap.width / 4, bitmap.height / 2), hues[index])
    }

    override fun close() {
        if (overlay == null) scene.change() else sheet.removeView(overlay)
        frames.forEach { it.recycle() }
    }
}
