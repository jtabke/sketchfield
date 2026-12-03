package org.sketchfield.prototype.editor

import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.hardware.HardwareBuffer
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import androidx.graphics.surface.SurfaceControlCompat
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.StrokeSample

/** Transparent, sheet-sized preview only. EditorPage remains the sole input and edit owner. */
internal class LiveStrokeSurface(private val sheet: EditorSheet) : SurfaceHolder.Callback {
    private val layer = SurfaceView(sheet.context).apply {
        holder.setFormat(PixelFormat.TRANSLUCENT)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        holder.addCallback(this@LiveStrokeSurface)
    }

    private val cover = View(sheet.context).apply {
        setBackgroundColor(Color.WHITE)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        // Back to front: fixed SurfaceView under the window, white window paper, vector sheet.
        // The cover and vectors are in ONE window frame; neither moves the SurfaceView.
        val stack = sheet.parent as FrameLayout
        stack.addView(layer, 0, FrameLayout.LayoutParams(-1, -1))
        stack.addView(cover, 1, FrameLayout.LayoutParams(-1, -1))
        sheet.background = null
    }

    private enum class State { UNAVAILABLE, PREPARING, UNCOVERING, READY, CONTACT, HANDOFF }
    private var state = State.UNAVAILABLE
    val ready get() = state == State.READY
    val active get() = state == State.CONTACT
    private var renderer: CanvasFrontBufferedRenderer<Batch>? = null
    private var surfaceEpoch = 0L
    private var issued = 0L
    private var callbacks: Callbacks? = null
    val submitted get() = callbacks?.submitted ?: 0L // Pre-transaction, not pixels.
    private var expected = 0L
    private val watch = object : Runnable {
        override fun run() {
            if (!active) return
            if (submitted < expected) retire() else {
                expected = 0
                if (submitted < issued) watchBatch()
            }
        }
    }

    // Each object is written once on the UI thread. No document, camera, live list or event escapes.
    private data class Mark(val x0: Float, val y0: Float, val x: Float, val y: Float, val width: Float, val dot: Boolean, val argb: Int)
    private data class Batch(val sequence: Long, val marks: List<Mark>)

    fun begin() {
        if (ready && sheet.hasWindowFocus() && sheet.isShown && layer.holder.surface.isValid &&
            layer.width == sheet.width && layer.height == sheet.height && !sheet.isLayoutRequested) {
            state = State.CONTACT
        }
    }

    fun append(camera: Viewport, samples: List<StrokeSample>, start: Int, size: PenSize, style: InkStyle, color: InkColor) {
        if (!active) return
        val marks = ArrayList<Mark>(samples.size - start)
        val argb = 0xff000000.toInt() or color.rgb
        for (i in start until samples.size) {
            val to = samples[i]
            val from = samples[if (i == 0) 0 else i - 1]
            marks.add(Mark(camera.viewX(from.x, from.y), camera.viewY(from.y, from.x),
                camera.viewX(to.x, to.y), camera.viewY(to.y, to.x),
                camera.viewLength(BasicPen.width(to.pressure, size, style).toDouble()), i == 0, argb))
        }
        renderer?.renderFrontBufferedLayer(Batch(++issued, marks))
        if (expected == 0L) watchBatch()
    }

    private fun watchBatch() {
        expected = issued
        sheet.postDelayed(watch, STALL_MS)
    }

    fun finish() {
        if (!active) return
        state = State.HANDOFF
        expected = 0
        sheet.removeCallbacks(watch)
        val epoch = surfaceEpoch
        // Cover the entire live layer in the same window frame that shows the final vectors.
        // Do not clear the visible front before that frame, even on rapid recontact.
        cover.visibility = View.VISIBLE
        sheet.viewTreeObserver.registerFrameCommitCallback {
            if (surfaceEpoch == epoch && state == State.HANDOFF) {
                state = State.PREPARING
                // Our committed renderer is the View, not AndroidX's multi-buffer. Publish a
                // white paper buffer, hiding the old front, before admitting another pen.
                renderer?.renderMultiBufferedLayer(emptyList())
            }
        }
        sheet.invalidate()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit
    override fun surfaceDestroyed(holder: SurfaceHolder) = retire()

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        retire()
        if (width <= 0 || height <= 0 || !sheet.isHardwareAccelerated) return
        @Suppress("InlinedApi") // NDK compositor usage predates the Java name; isSupported is API 29.
        val base = HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT or
            HardwareBuffer.USAGE_COMPOSER_OVERLAY
        fun supports(w: Int, h: Int, flags: Long) = HardwareBuffer.isSupported(w, h, HardwareBuffer.RGBA_8888, 1, flags)
        if (!supports(width, height, base)) return
        if (Build.VERSION.SDK_INT >= 33) {
            // Match graphics-core 1.0.4's flag selection, then check it at the real buffer size.
            val extra = if (supports(1, 1, base or HardwareBuffer.USAGE_FRONT_BUFFER)) HardwareBuffer.USAGE_FRONT_BUFFER
                else HardwareBuffer.USAGE_CPU_WRITE_OFTEN
            if (!supports(width, height, base or extra)) return
        }
        val epoch = surfaceEpoch
        state = State.PREPARING
        try {
            val target = Callbacks(epoch)
            callbacks = target
            renderer = CanvasFrontBufferedRenderer(layer, target)
        } catch (_: RuntimeException) {
            retire()
        } catch (_: LinkageError) {
            retire()
        }
    }

    private fun retire() {
        surfaceEpoch++
        state = State.UNAVAILABLE
        expected = 0
        sheet.removeCallbacks(watch)
        cover.visibility = View.VISIBLE
        renderer?.release(true)
        renderer = null
        callbacks = null
        // If the surface alone was lost, draw the retained real draft until this pen lifts.
        sheet.invalidate()
    }

    private inner class Callbacks(private val epoch: Long) : CanvasFrontBufferedRenderer.Callback<Batch> {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; strokeCap = Paint.Cap.ROUND }
        private var last = 0L
        @Volatile var submitted = 0L
            private set
        override fun onDrawFrontBufferedLayer(canvas: Canvas, bufferWidth: Int, bufferHeight: Int, param: Batch) {
            param.marks.firstOrNull()?.let { if (paint.color != it.argb) paint.color = it.argb }
            for (m in param.marks) {
                if (m.dot) {
                    // A different contact must never inherit old paint, even if its previous
                    // pending draw was coalesced or canceled while that surface was covered.
                    canvas.drawColor(Color.TRANSPARENT, BlendMode.CLEAR)
                    canvas.drawCircle(m.x, m.y, m.width * 0.5f, paint)
                } else {
                    paint.strokeWidth = m.width
                    canvas.drawLine(m.x0, m.y0, m.x, m.y, paint)
                }
            }
            last = param.sequence
        }

        override fun onFrontBufferedLayerRenderComplete(frontBufferedLayerSurfaceControl: SurfaceControlCompat,
                transaction: SurfaceControlCompat.Transaction) { submitted = last }

        override fun onDrawMultiBufferedLayer(canvas: Canvas, bufferWidth: Int, bufferHeight: Int,
                params: Collection<Batch>) { canvas.drawColor(Color.WHITE, BlendMode.SRC) }

        override fun onMultiBufferedLayerRenderComplete(frontBufferedLayerSurfaceControl: SurfaceControlCompat,
                multiBufferedLayerSurfaceControl: SurfaceControlCompat, transaction: SurfaceControlCompat.Transaction) {
            val blank = Runnable {
                if (surfaceEpoch == epoch) {
                    if (state == State.PREPARING) {
                        state = State.UNCOVERING
                        cover.visibility = View.INVISIBLE
                        sheet.viewTreeObserver.registerFrameCommitCallback {
                            if (surfaceEpoch == epoch && state == State.UNCOVERING) state = State.READY
                        }
                    } else if (active) retire() // An unsolicited surface redraw interrupted this contact.
                }
            }
            if (Build.VERSION.SDK_INT >= 31) {
                transaction.addTransactionCommittedListener(sheet.context.mainExecutor,
                    object : SurfaceControlCompat.TransactionCommittedListener {
                        override fun onTransactionCommitted() = blank.run()
                    })
            } // No pre-commit acknowledgement on older systems; keep the View owner.
        }
    }

    private companion object { const val STALL_MS = 500L }
}
