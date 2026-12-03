package org.sketchfield.prototype.editor

import android.graphics.Color
import android.graphics.Rect
import android.view.SurfaceHolder
import android.view.SurfaceView
import org.sketchfield.core.ink.InkBounds
import kotlin.math.ceil
import kotlin.math.floor

/** Only this sheet posts to its buffer. Toolbar traversals do not paint into it. */
internal class BooxSceneSurface(
    private val sheet: EditorSheet,
    private val allowed: () -> Boolean,
    private val lost: () -> Unit,
    private val failed: (Exception) -> Unit,
    private val posted: () -> Unit,
) : SurfaceView(sheet.context), SurfaceHolder.Callback {
    private var available = false
    private var full = true
    private val dirty = Rect()
    private var queued = false
    private var disabled = false
    var posts = 0L
        private set
    var partialRequests = 0L
        private set
    val ready get() = available && !full && dirty.isEmpty && posts > 0 && !disabled

    private val frame = Runnable { queued = false; submit() }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        holder.addCallback(this)
    }

    fun change(bounds: InkBounds? = null) {
        if (bounds == null) full = true
        else if (!full) {
            val camera = sheet.page.camera
            val l = bounds.left; val t = bounds.top; val r = bounds.right; val b = bounds.bottom
            val x = floatArrayOf(camera.viewX(l, t), camera.viewX(l, b), camera.viewX(r, t), camera.viewX(r, b))
            val y = floatArrayOf(camera.viewY(t, l), camera.viewY(t, r), camera.viewY(b, l), camera.viewY(b, r))
            val pixels = Rect(floor(x.min() - 2).toInt(), floor(y.min() - 2).toInt(),
                ceil(x.max() + 2).toInt(), ceil(y.max() + 2).toInt())
            if (pixels.intersect(0, 0, width, height)) dirty.union(pixels)
        }
        schedule()
    }

    fun schedule() {
        if (!disabled && !queued && available && allowed() && (full || !dirty.isEmpty)) {
            queued = true
            postOnAnimation(frame)
        }
    }

    private fun cancelFrame() { removeCallbacks(frame); queued = false }

    fun disable() {
        disabled = true
        cancelFrame()
        holder.removeCallback(this)
        visibility = GONE
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        cancelFrame()
        available = false
        lost()
        available = width > 0 && height > 0
        change()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        available = false
        cancelFrame()
        full = true
        lost()
    }

    /** Called in an animation callback immediately after the firmware session stops. */
    fun submitPending() {
        cancelFrame()
        submit()
    }

    private fun submit() {
        if (disabled || !available || !allowed() || (!full && dirty.isEmpty)) return
        val request = if (full) null else Rect(dirty)
        try {
            val canvas = checkNotNull(holder.lockCanvas(request)) { "No ink surface canvas" }
            try {
                canvas.drawColor(Color.WHITE) // Applies only to the clip actually returned by the holder.
                sheet.drawScene(canvas)
            } finally { holder.unlockCanvasAndPost(canvas) }
            if (request != null) partialRequests++
            full = false
            dirty.setEmpty()
            posts++
            posted()
        } catch (e: Exception) { failed(e) }
    }
}
