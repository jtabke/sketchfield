package org.sketchfield.probe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

/** One opaque surface and one vector renderer in all modes. No panel-wide refresh requests. */
internal class TrialSheet(context: Context, private val mode: String, private val status: (String) -> Unit) :
    SurfaceView(context), SurfaceHolder.Callback {
    private val ink = TrialInk()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; strokeCap = Paint.Cap.ROUND }
    private val queued = AtomicBoolean()
    private val frameTask = Runnable { queued.set(false); if (writable()) submit() }
    private var raw: RawPen? = null
    private var epoch = 0L
    private var resumed = false
    private var surfaceReady = false
    private var active = false
    private var rawFailure: String? = null
    private var stopped = false
    private var posts = 0L
    private var penId = -1
    @Volatile private var suppressFingers = false
    private data class Pinch(val x: Double, val y: Double, val span: Double)
    private var navigating = false
    private var anchor: Pinch? = null

    init {
        contentDescription = resources.getString(R.string.boox_sheet)
        holder.addCallback(this)
        status(mode)
        addOnLayoutChangeListener { _, left, top, _, _, oldLeft, oldTop, _, _ ->
            if (active && (left != oldLeft || top != oldTop)) revoke()
            activate()
        }
    }

    private fun writable() = resumed && hasWindowFocus() && surfaceReady && !stopped

    fun foreground(on: Boolean) { resumed = on; if (on) activate() else interrupt() }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) activate() else interrupt()
    }
    override fun surfaceCreated(holder: SurfaceHolder) = Unit // wait for final dimensions
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        interrupt()
        surfaceReady = width > 0 && height > 0
        activate()
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceReady = false; interrupt() }
    override fun onDetachedFromWindow() { surfaceReady = false; interrupt(); super.onDetachedFromWindow() }

    private fun interrupt() {
        navigating = false; anchor = null; suppressFingers = true
        removeCallbacks(frameTask); queued.set(false)
        revoke()
    }
    private fun revoke() {
        active = false; penId = -1
        epoch = ink.newSession() // retire the callback before asking the SDK to release the display
        val old = raw ?: return
        raw = null
        guarded({ old.close() }) { e -> stop("raw cleanup failed", e) }
    }
    private fun activate() {
        if (!writable() || navigating || active) return
        val limit = Rect()
        if (!getLocalVisibleRect(limit) || limit.isEmpty) return
        active = true
        submit() // initialize/recover the Android surface before enabling the firmware track
        if (stopped || mode == "surface" || rawFailure != null) return
        val boox = listOf(Build.MANUFACTURER, Build.BRAND).any {
            it.contains("onyx", ignoreCase = true) || it.contains("boox", ignoreCase = true)
        }
        if (!boox) { fallback("not a BOOX device"); return }
        guarded({
            val session = RawPen(this, ink, epoch, mode == "raw-on", { suppressFingers = true }, ::requestFrame)
            raw = session // also owns cleanup if open() only partly succeeds
            session.open(limit)
            status(mode)
        }) { e -> Log.w(TAG, "raw attach: ${e.javaClass.simpleName}"); fallback("attach ${e.javaClass.simpleName}") }
    }

    private fun fallback(why: String) {
        rawFailure = why
        revoke()
        if (!stopped) {
            active = writable()
            status("surface · $mode unavailable")
            Log.w(TAG, "unscored surface fallback: $why")
            requestFrame(true)
        }
    }
    private fun stop(why: String, e: Throwable) {
        stopped = true
        status("stopped · $why")
        Log.e(TAG, "$why: ${e.javaClass.simpleName}")
    }
    private inline fun guarded(work: () -> Unit, failed: (Throwable) -> Unit) {
        try { work() } catch (e: RuntimeException) { failed(e) } catch (e: LinkageError) { failed(e) }
    }

    private fun requestFrame(immediate: Boolean) {
        if (queued.compareAndSet(false, true)) {
            if (immediate) post(frameTask) else postOnAnimation(frameTask)
        }
    }

    private fun Box.pixels(p: Pose): Rect {
        val pad = PEN_WIDTH * p.scale / 2 + 2 // round cap and antialias fringe, in sheet pixels
        return Rect(floor(p.x(left) - pad).toInt(), floor(p.y(top) - pad).toInt(),
            ceil(p.x(right) + pad).toInt(), ceil(p.y(bottom) + pad).toInt())
    }

    private fun submit() {
        val session = raw
        val hardware = mode == "raw-on" && session != null
        val frame = ink.takeFrame(hardware) ?: return
        val dirty = frame.damage?.pixels(frame.pose)
        if (dirty != null && !dirty.intersect(0, 0, width, height)) return
        guarded({
            var release = false
            try {
                val canvas = checkNotNull(holder.lockCanvas(dirty)) { "no canvas" }
                try {
                    drawFrame(canvas, frame)
                    // Only the renderer is suspended for the final post, not the input reader.
                    // Do not lock out a new stroke to paint an older one.
                    if (hardware) {
                        if (!ink.down) { release = true; session!!.preview(false) } else ink.repaint()
                    }
                } finally { holder.unlockCanvasAndPost(canvas) }
                posts++
            } finally { if (release && raw === session) session?.preview(true) }
        }) { e ->
            // No spin if a surface dies; preserve the page and release the SDK before stopping.
            revoke(); stop("surface post failed", e)
        }
    }

    private fun drawFrame(canvas: Canvas, frame: SheetFrame) {
        // A SurfaceHolder may expand the requested damage. Repair its ACTUAL clip.
        val clip = canvas.clipBounds
        canvas.drawColor(Color.WHITE)
        val pose = frame.pose
        pen.strokeWidth = (PEN_WIDTH * pose.scale).toFloat()
        for (stroke in frame.strokes) {
            if (!Rect.intersects(clip, stroke.bounds.pixels(pose))) continue
            var prev = stroke.points.first()
            canvas.drawCircle(pose.x(prev.x), pose.y(prev.y), pen.strokeWidth / 2, pen)
            for (i in 1 until stroke.points.size) {
                val p = stroke.points[i]
                canvas.drawLine(pose.x(prev.x), pose.y(prev.y), pose.x(p.x), pose.y(p.y), pen)
                prev = p
            }
        }
    }

    // In raw modes the SDK reader owns all pen samples. Framework events only arbitrate
    // fingers vs pen; they are NOT fed to a second render/input path.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!writable()) return true
        val action = e.actionMasked
        val idx = e.actionIndex
        val up = action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP
        val stylus = (0 until e.pointerCount).any { e.getToolType(it) == MotionEvent.TOOL_TYPE_STYLUS }
        if (action == MotionEvent.ACTION_CANCEL || (up && Build.VERSION.SDK_INT >= 33 &&
                e.flags and MotionEvent.FLAG_CANCELED != 0 && e.getToolType(idx) == MotionEvent.TOOL_TYPE_STYLUS)) {
            // Android can cancel a palm stream when the pen arrives. It does not own the raw stroke.
            if (stylus || penId != -1) {
                interrupt() // discard the draft and revoke its callback epoch first
                // The next DOWN can be in the same input batch, before any posted task runs.
                activate()
            } else if (navigating) endNavigation()
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) suppressFingers = ink.down
        if (stylus) {
            suppressFingers = true
            if (navigating) endNavigation()
            if (!active) return true
            if (raw == null) {
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) requestUnbufferedDispatch(e)
                androidPen(e, up)
            }
            return true
        }
        if (ink.down) suppressFingers = true
        if (suppressFingers || (0 until e.pointerCount).any { e.getToolType(it) != MotionEvent.TOOL_TYPE_FINGER }) return true
        if (e.pointerCount == 2 && (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_MOVE)) {
            if (!navigating) { navigating = true; revoke() }
            val x0 = e.getX(0).toDouble(); val y0 = e.getY(0).toDouble()
            val x1 = e.getX(1).toDouble(); val y1 = e.getY(1).toDouble()
            val now = Pinch((x0 + x1) / 2, (y0 + y1) / 2, hypot(x1 - x0, y1 - y0))
            anchor?.let { old -> if (old.span > 1 && now.span > 1) {
                ink.navigate(old.x, old.y, now.x, now.y, now.span / old.span); requestFrame(false)
            } }
            anchor = now
        } else {
            anchor = null
            if (action == MotionEvent.ACTION_UP && navigating) endNavigation()
        }
        return true
    }
    private fun endNavigation() { navigating = false; anchor = null; activate() }

    private fun androidPen(e: MotionEvent, up: Boolean) {
        val idx = e.actionIndex
        fun p(i: Int) = Nib(e.getX(i), e.getY(i), e.getPressure(i), e.eventTime)
        if ((e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) &&
            e.getToolType(idx) == MotionEvent.TOOL_TYPE_STYLUS && penId == -1) {
            penId = e.getPointerId(idx); ink.begin(epoch, p(idx), true); requestFrame(false); return
        }
        if (penId == -1) return
        val i = e.findPointerIndex(penId)
        if (i < 0 || !(e.actionMasked == MotionEvent.ACTION_MOVE || (up && i == idx))) return
        for (h in 0 until e.historySize) ink.move(epoch, Nib(e.getHistoricalX(i, h), e.getHistoricalY(i, h),
            e.getHistoricalPressure(i, h), e.getHistoricalEventTime(h)), true)
        if (up) { ink.end(epoch, p(i), true); penId = -1 } else ink.move(epoch, p(i), true)
        requestFrame(up)
    }

    fun diagnostics() = "requested=$mode reader=${if (raw != null) "sdk" else "android"} " +
        "active=$active stopped=$stopped fallback=${rawFailure ?: "none"} " +
        "strokes=${ink.count} listStrokes=${ink.listCount} samples=${ink.sampleCount} " +
        "down=${ink.down} scale=${ink.pose.scale} surfacePosts=$posts"

    private companion object { const val TAG = "SketchfieldPenLab" }
}
