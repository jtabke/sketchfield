package org.sketchfield.prototype.editor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.TextView
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.BasicPen

/** Optional W0 host. Only the SDK sees pen measurements while attached. The same EditorPage
 * handles Android fallback, navigation and every finalized replay. All access is on the UI thread. */
internal class BooxEditorSheet @JvmOverloads constructor(
    context: Context, attrs: AttributeSet, private val device: () -> PenPreview? = ::devicePreview,
) : SurfaceView(context, attrs), SurfaceHolder.Callback, EditorPane {
    override val page = EditorPage(this, ::requestReplay)
    private var preview: PenPreview? = null
    private var input: RawContact? = null
    private var ready = false
    private var menu = false
    private var navigating = false
    private var frameworkPen = false
    private var suppressFingers = true
    private var needDown = true
    private var fallback: String? = null
    private var stopped: String? = null
    private var pressureMax = 0f
    private var rawAdds = 0L
    private var rawErases = 0L
    private var listContacts = 0L
    private var requests = 0L
    private var posts = 0L
    private var replayPending = false
    private var queued = false
    private val frame = Runnable { queued = false; presentAndArm() }

    init {
        holder.addCallback(this)
        addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (ready && (l != ol || t != ot || r != or || b != ob)) cancelGesture()
        }
    }

    private fun visible() = ready && hasWindowFocus() && isShown && !menu && stopped == null
    private fun requestReplay() {
        requests++
        replayPending = true
        queueReplayIfIdle()
    }

    private fun queueReplayIfIdle() {
        if (replayPending && visible() && !queued && input?.holdsPost != true) { queued = true; post(frame) }
    }

    /** A complete W0 sheet post repairs even a firmware trail outside the corrected vector bounds.
     * Recheck at execution: another DOWN can beat the queued task. No settle timer. */
    private fun presentAndArm() {
        if (!visible() || input?.holdsPost == true) return
        replayPending = false
        val p = preview
        guarded({
            val c = checkNotNull(holder.lockCanvas()) { "no canvas" }
            try {
                c.drawColor(Color.WHITE)
                page.draw(c)
                p?.render(false) // release only the display track around the final post
            } finally { holder.unlockCanvasAndPost(c) }
            posts++
            p?.render(true)
        }) { stopped = "post-${it.javaClass.simpleName}"; release(); label() }
        if (visible() && page.document != null && !navigating && !frameworkPen && preview == null && fallback == null) attach()
    }

    private fun attach() {
        val limit = Rect()
        if (!getLocalVisibleRect(limit) ||
            !limit.intersect(paddingLeft, paddingTop, width - paddingRight, height - paddingBottom)) return
        guarded({
            val p = device()
            if (p == null) { useAndroid("not-BOOX"); return }
            preview = p // owns partial open too
            pressureMax = p.pressureMax
            val receiver = RawContact(page.camera, pressureMax,
                { x, y -> x >= limit.left && x < limit.right && y >= limit.top && y < limit.bottom },
                { suppressFingers = true }) { samples, radius, listed ->
                if (samples.isNotEmpty()) {
                    page.commitEdit { doc ->
                        if (radius == null) { doc.addStroke(samples); rawAdds++ }
                        else {
                            val sweep = StrokeEraser(doc, radius)
                            for (s in samples) sweep.moveTo(s.x, s.y)
                            if (sweep.commit()) rawErases++
                        }
                        if (listed) listContacts++
                    }
                }
                requestReplay() // also repair an invalid, empty or out-of-limit contact
            }
            input = receiver
            p.open(this, limit, page.camera.viewLength(BasicPen.width(0.5f).toDouble()), receiver)
            receiver.arm()
            label()
        }) { useAndroid("attach-${it.javaClass.simpleName}") }
    }

    private fun release() {
        input?.retire(); input = null // late SDK BEGIN/LIST/END cannot edit, even inside close()
        val old = preview
        preview = null
        if (old != null) {
            guarded(old::close) { stopped = "cleanup-${it.javaClass.simpleName}" }
            label()
        }
    }

    private fun useAndroid(reason: String) {
        fallback = reason
        cancelGesture() // never convert an interrupted SDK contact into a portable pen/erase gesture
        label()
    }

    private inline fun guarded(action: () -> Unit, fail: (Throwable) -> Unit) {
        try { action() } catch (e: RuntimeException) { fail(e) } catch (e: LinkageError) { fail(e) }
    }

    private fun label() {
        val title = rootView.findViewById<TextView>(R.id.sheet_title) ?: return
        val text = resources.getText(when {
            stopped != null -> R.string.raw_stopped
            fallback != null -> R.string.raw_fallback
            preview != null -> R.string.raw_attached
            else -> R.string.temporary_sketch
        })
        if (title.text != text) title.text = text // never update the toolbar on raw MOVEs
    }

    override fun display(document: StrokeDocument?) {
        if (page.document !== document) { cancelGesture(); page.display(document) }
    }

    override fun cancelGesture() {
        removeCallbacks(frame); queued = false
        release()
        navigating = false; frameworkPen = false; suppressFingers = true; needDown = true
        page.cancelGesture()
        requestReplay()
    }

    override fun overview() {
        if (input?.down == true || frameworkPen) return
        release()
        page.overview()
        requestReplay() // rearm with the new width/limit even if fitting was a no-op
    }

    override fun menuVisible(visible: Boolean) { menu = visible; cancelGesture() }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        cancelGesture()
    }
    override fun surfaceCreated(holder: SurfaceHolder) = Unit
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        ready = width > 0 && height > 0
        cancelGesture()
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { ready = false; cancelGesture() }
    override fun onDetachedFromWindow() { ready = false; cancelGesture(); super.onDetachedFromWindow() }

    // Recontact may arrive before a posted task (a4ad4fa). Establish ownership synchronously.
    private fun flush() {
        removeCallbacks(frame); queued = false
        presentAndArm()
    }
    private fun afterInterruption() { cancelGesture(); flush() }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!visible() || page.document == null) return true
        val action = e.actionMasked
        val idx = e.actionIndex
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        val up = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
        fun isPen(i: Int) = e.getToolType(i) == MotionEvent.TOOL_TYPE_STYLUS || e.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER
        val hasPen = (0 until e.pointerCount).any(::isPen)
        if (action == MotionEvent.ACTION_CANCEL || (up && Build.VERSION.SDK_INT >= 33 && isPen(idx) &&
                e.flags and MotionEvent.FLAG_CANCELED != 0)) {
            // A canceled purely Android palm stream need not cancel the SDK-owned pen.
            if (hasPen || frameworkPen || input?.down != true) afterInterruption()
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) {
            if (preview == null && fallback == null && !navigating) {
                flush() // initialization after layout/lifecycle has not posted yet
                if (preview == null) return true // do not turn this failed attach into an Android edit
            }
            needDown = false
            suppressFingers = input?.down == true
        }
        if (needDown) return true
        if (fallback != null) {
            page.touch(e)
        } else if (hasPen) {
            suppressFingers = true
            if (isPen(idx)) {
                if (down) input?.contactDown()
                if (up) { input?.contactUp(); queueReplayIfIdle() } // B may have no SDK callbacks.
            }
            frameworkPen = !(up && isPen(idx))
            if (down && isPen(idx) && (e.getToolType(idx) == MotionEvent.TOOL_TYPE_ERASER ||
                    e.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0)) {
                // Android knows this is erase. Never guess whether a simultaneous raw nib is an
                // eraser. Consume THIS contact. Only the NEXT clean DOWN uses the portable eraser.
                useAndroid("framework-eraser")
            } else if (navigating) page.cancelGesture() // lift all before writing after a pinch
        } else if (!suppressFingers && input?.down != true) {
            if (!navigating && e.pointerCount == 2 && (0..1).all { e.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER }) {
                release() // before any pair can change the viewport; keep it closed across a third finger
                navigating = true
                if (stopped != null) { label(); return true }
            }
            page.touch(e)
        }
        if (action == MotionEvent.ACTION_UP) {
            needDown = true
            frameworkPen = false
            if (navigating) afterInterruption()
        }
        return true
    }

    override fun penDiagnostics() = "requested=raw-on reader=${when {
        stopped != null -> "none"
        preview != null -> "sdk"
        fallback != null -> "android"
        else -> "suspended"
    }} editable=${visible() && page.document != null} fallback=${fallback ?: "none"} stopped=${stopped ?: "none"} down=${input?.down == true} " +
        "rawAdds=$rawAdds rawErases=$rawErases listContacts=$listContacts pressureMax=$pressureMax " +
        "scale=${page.camera.scale} requests=$requests surfacePosts=$posts"
}
