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
import android.view.View
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot

/** Exactly one target below the toolbar: the original holder, OR a normal window View. */
@SuppressLint("ClickableViewAccessibility")
internal class TrialSheet(context: Context, private val mode: TrialMode, private val status: (String) -> Unit) :
    SurfaceHolder.Callback {
    private val ink = TrialInk()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; strokeCap = Paint.Cap.ROUND }
    private val counts = SdkCounts()
    private val reference = mode == TrialMode.Reference
    private var windowFrame: SheetFrame? = null // last published vectors; never an in-flight stroke
    val view: View = if (reference) object : View(context) {
        override fun onTouchEvent(event: MotionEvent) = touch(event)
        override fun onDraw(canvas: Canvas) {
            val frame = windowFrame
            if (frame == null) canvas.drawColor(Color.WHITE) else guarded({
                drawFrame(canvas, frame)
                drawnThrough = frame.committed
            }) { e -> windowFrame = null; revoke(); stop("window draw failed", e) }
        }
        override fun onDetachedFromWindow() { interrupt(); super.onDetachedFromWindow() }
    } else object : SurfaceView(context) {
        override fun onTouchEvent(event: MotionEvent) = touch(event)
    }
    private val holder = (view as? SurfaceView)?.holder
    private val queued = AtomicBoolean()
    private val frameTask = Runnable { queued.set(false); if (writable()) submit() }
    private val lift = ReferenceLift()
    private val settle = Runnable { lift.refreshOrTimeout(); submitLiftIfIdle() }
    private var raw: RawPen? = null
    private var epoch = 0L
    private var resumed = false
    private var surfaceReady = false
    private var active = false
    private var rawFailure: String? = null
    private var stopped = false
    private var stopReason = "none"
    private var posts = 0L
    private var drawnThrough = 0
    private var postedThrough = 0
    private var finalPosts = 0L
    private var tipDowns = 0L; private var tipMoves = 0L; private var tipUps = 0L
    private var eraserDowns = 0L; private var cancels = 0L
    private var androidDownTime: Long? = null // distinguish the pen's CANCEL from a separate palm stream
    private var penId = -1
    @Volatile private var suppressFingers = false
    private data class Pinch(val x: Double, val y: Double, val span: Double)
    private var navigating = false
    private var anchor: Pinch? = null

    init {
        view.contentDescription = context.getString(R.string.boox_sheet)
        holder?.addCallback(this)
        status("${mode.arg} · waiting")
        view.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (active && (l != ol || t != ot || (reference && (r != or || b != ob)))) revoke()
            activate()
        }
    }

    private fun writable() = resumed && view.hasWindowFocus() && !stopped &&
        (if (reference) view.isAttachedToWindow && view.width > 0 && view.height > 0 else surfaceReady)

    fun foreground(on: Boolean) { resumed = on; if (on) activate() else interrupt() }
    fun windowFocus(on: Boolean) { if (on) activate() else interrupt() }
    override fun surfaceCreated(holder: SurfaceHolder) = Unit // wait for final dimensions
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        interrupt()
        surfaceReady = width > 0 && height > 0
        activate()
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceReady = false; interrupt() }

    private fun interrupt(cancel: MotionEvent? = null) {
        navigating = false; anchor = null; suppressFingers = true
        view.removeCallbacks(frameTask); queued.set(false)
        revoke(cancel)
    }
    private fun revoke(cancel: MotionEvent? = null) {
        active = false; penId = -1; androidDownTime = null
        epoch = ink.newSession() // retire the callback before asking the SDK to release the display
        lift.reset(); view.removeCallbacks(settle)
        val old = raw ?: return
        raw = null
        guarded({
            // The APP branch treats CANCEL as UP. Retire the draft FIRST; still end its feed.
            try { if (reference && cancel != null) old.feed(cancel) } finally { old.close() }
        }) { e -> stop("raw cleanup failed", e) }
    }
    private fun activate() {
        if (!writable() || navigating || active) return
        val limit = Rect()
        if (!view.getLocalVisibleRect(limit) || limit.isEmpty) return
        active = true
        submit() // initialize/recover the app target before enabling the firmware track
        if (stopped) return
        if (mode == TrialMode.Surface) { status("surface"); return }
        if (rawFailure != null) return
        val boox = listOf(Build.MANUFACTURER, Build.BRAND).any {
            it.contains("onyx", ignoreCase = true) || it.contains("boox", ignoreCase = true)
        }
        if (!boox) { unavailable("not-BOOX"); return }
        guarded({
            val session = RawPen(view, ink, epoch, mode, counts, { suppressFingers = true }, ::sdkFrame, ::submitLiftIfIdle) {
                if (reference && lift.pending) { view.removeCallbacks(settle); settle.run() }
            }
            raw = session // also owns cleanup if open() only partly succeeds
            session.open(limit)
            status("${mode.arg} · SDK · pen tip")
        }) { e -> unavailable("attach-${e.javaClass.simpleName}") }
    }

    private fun unavailable(why: String) {
        if (!reference) rawFailure = why // only the legacy arms have an Android fallback
        revoke()
        if (stopped) return
        if (reference) {
            stopped = true // no Android sample substitution in the reference arm
            stopReason = why
            status("reference · unavailable · $why")
        } else {
            active = writable()
            status("surface · ${mode.arg} unavailable")
            requestFrame(true)
        }
        Log.w(TAG, "unscored ${mode.arg}: $why")
    }
    private fun stop(why: String, e: Throwable) {
        stopped = true
        stopReason = "${why.replace(' ', '-')}-${e.javaClass.simpleName}"
        status("${mode.arg} · stopped · $why")
        Log.e(TAG, "$why: ${e.javaClass.simpleName}")
    }
    private inline fun guarded(work: () -> Unit, failed: (Throwable) -> Unit) {
        try { work() } catch (e: RuntimeException) { failed(e) } catch (e: LinkageError) { failed(e) }
    }

    private fun requestFrame(immediate: Boolean) {
        if (queued.compareAndSet(false, true)) {
            if (immediate) view.post(frameTask) else view.postOnAnimation(frameTask)
        }
    }
    private fun sdkFrame(immediate: Boolean) {
        if (!reference) { requestFrame(immediate); return }
        // Reference never requests a frame on MOVE. END committed, but the track can still be live.
        lift.committed(ink.recontactBeforeBegin)
        view.removeCallbacks(settle)
        view.postDelayed(settle, 120L) // once, as in Draw 0.0.1, if onPenUpRefresh doesn't arrive
    }
    private fun submitLiftIfIdle() {
        if (writable() && lift.takeIfIdle(ink.down)) submit()
    }

    private fun Box.pixels(p: Pose): Rect {
        val pad = PEN_WIDTH * p.scale / 2 + 2 // round cap and antialias fringe, in sheet pixels
        return Rect(floor(p.x(left) - pad).toInt(), floor(p.y(top) - pad).toInt(),
            ceil(p.x(right) + pad).toInt(), ceil(p.y(bottom) + pad).toInt())
    }

    private fun submit() {
        val session = raw
        val hardware = mode.hardwarePreview && session != null
        if (reference && lift.pending) return
        val frame = ink.takeFrame(hardware) ?: return
        val dirty = frame.damage?.pixels(frame.pose)
        if (dirty != null && !dirty.intersect(0, 0, view.width, view.height)) return
        guarded({
            val surface = holder
            if (surface == null) {
                windowFrame = frame
                if (frame.committed > postedThrough) {
                    if (view.isHardwareAccelerated) {
                        val through = frame.committed
                        view.viewTreeObserver.registerFrameCommitCallback {
                            if (drawnThrough == through) notePost(through) // coalesced frames count once
                        }
                    }
                    session?.requestWindowRepaint() // sheet-scoped; never call this from onDraw
                }
                view.invalidate() // schedule normal View drawing even if the OEM request is a no-op
            } else {
                var release = false
                try {
                    val canvas = checkNotNull(surface.lockCanvas(dirty)) { "no canvas" }
                    try {
                        drawFrame(canvas, frame)
                        if (hardware) {
                            if (!ink.down) { release = true; session!!.preview(false) } else ink.repaint()
                        }
                    } finally { surface.unlockCanvasAndPost(canvas) }
                    posts++
                    drawnThrough = frame.committed
                    notePost(frame.committed)
                } finally { if (release && raw === session) session?.preview(true) }
            }
        }) { e -> revoke(); stop("frame submission failed", e) }
    }

    private fun notePost(through: Int) {
        if (through > postedThrough) { postedThrough = through; finalPosts++ }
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

    private fun touch(e: MotionEvent): Boolean {
        val action = e.actionMasked
        val idx = e.actionIndex
        val down = action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_DOWN
        val up = action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_UP
        val tool = e.getToolType(idx)
        val tip = (0 until e.pointerCount).any { e.getToolType(it) == MotionEvent.TOOL_TYPE_STYLUS }
        val pen = tip || (0 until e.pointerCount).any { e.getToolType(it) == MotionEvent.TOOL_TYPE_ERASER }
        val penAction = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER
        if (down && tool == MotionEvent.TOOL_TYPE_STYLUS) tipDowns++
        if (up && tool == MotionEvent.TOOL_TYPE_STYLUS) tipUps++
        if (action == MotionEvent.ACTION_MOVE && tip) tipMoves++
        if (down && tool == MotionEvent.TOOL_TYPE_ERASER) eraserDowns++
        if (!writable()) return true
        if (action == MotionEvent.ACTION_CANCEL || (up && Build.VERSION.SDK_INT >= 33 &&
                e.flags and MotionEvent.FLAG_CANCELED != 0 && penAction)) {
            // Android can cancel a palm stream when the pen arrives. It does not own the raw stroke.
            if (pen || androidDownTime == e.downTime) {
                cancels++
                interrupt(e)
                activate() // the next DOWN can be in the same input batch
            } else if (navigating) endNavigation()
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) suppressFingers = ink.down
        if (pen) {
            if (navigating && reference) { // keep the helper closed until the pinch ends
                if (action == MotionEvent.ACTION_UP) endNavigation()
                return true
            }
            suppressFingers = true
            if (navigating) endNavigation()
            if (!active) return true
            if (down && penAction) { androidDownTime = e.downTime; lift.androidDown() }
            if (up && penAction) { androidDownTime = null; lift.androidUp() }
            val session = raw
            if (session == null && !reference && tip) {
                if (down) view.requestUnbufferedDispatch(e)
                androidPen(e, up)
            } else if (reference && session != null) {
                guarded({ session.feed(e, contactDown = down && penAction, contactUp = up && penAction) }) { error ->
                    revoke(); stop("SDK feed failed", error)
                }
                if (up) submitLiftIfIdle()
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

    fun diagnostics() = "epoch=$epoch resumed=$resumed focus=${view.hasWindowFocus()} requested=${mode.arg} " +
        "target=${if (reference) "window" else "holder"} reader=${if (raw != null) "sdk" else if (active) "android" else "none"} " +
        "active=$active stopped=$stopped reason=$stopReason fallback=${rawFailure ?: "none"} ${raw?.diagnostics() ?: "helper=none"} " +
        "androidTipDown=$tipDowns androidTipMove=$tipMoves androidTipUp=$tipUps androidEraserDown=$eraserDowns " +
        "${counts.report()} cancels=$cancels discardedDrafts=${ink.discardedDrafts} " +
        "strokes=${ink.count} listStrokes=${ink.listCount} samples=${ink.sampleCount} down=${ink.down} " +
        "scale=${ink.pose.scale} surfacePosts=$posts finalDrawnThrough=$drawnThrough finalPostedThrough=$postedThrough " +
        "finalPosts=$finalPosts hwui=${view.isHardwareAccelerated} awaitingLiftPost=${lift.pending}"

    private companion object { const val TAG = "SketchfieldPenLab" }
}
