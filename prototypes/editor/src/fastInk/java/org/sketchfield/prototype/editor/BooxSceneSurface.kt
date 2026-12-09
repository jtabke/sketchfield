package org.sketchfield.prototype.editor

import android.graphics.Color
import android.graphics.Rect
import android.view.SurfaceHolder
import android.view.SurfaceView
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.prototype.editor.InkStageTimings.Stage.FRAME_DRAW
import org.sketchfield.prototype.editor.InkStageTimings.Stage.FRAME_WAIT
import org.sketchfield.prototype.editor.InkStageTimings.Stage.HOLDER_LOCK
import org.sketchfield.prototype.editor.InkStageTimings.Stage.HOLDER_POST
import org.sketchfield.prototype.editor.InkStageTimings.Stage.RETAINED_LIFT
import kotlin.math.ceil
import kotlin.math.floor

/** Only this sheet posts to its buffer. Toolbar traversals do not paint into it. */
internal class BooxSceneSurface(
    private val sheet: EditorSheet,
    private val allowed: () -> Boolean,
    private val preparationAllowed: () -> Boolean,
    private val lost: () -> Unit,
    private val failed: (Exception) -> Unit,
    private val posted: (Rect?) -> Unit,
) : SurfaceView(sheet.context), SurfaceHolder.Callback {
    private var available = false
    private var full = true
    private val dirty = Rect()
    private val submittedDamage = Rect()
    private val lockArea = Rect()
    private var queued = false
    private var disabled = false
    val timings = if (BuildConfig.BOOX_INK_TIMINGS) InkStageTimings() else null
    val retained = if (BuildConfig.BOOX_RETAINED_INK) RetainedInkPage(sheet.page, timings) else null
    private var scheduledAt = 0L
    private var preparationQueued = false
    val retainedReady get() = retained?.ready(width, height) == true

    private val prepareFrame = Runnable {
        preparationQueued = false
        if (canPrepare()) {
            retained?.prepare(width, height)
            schedulePreparation()
        }
    }

    private fun canPrepare(): Boolean {
        val page = sheet.page
        return ready && matchesSheetSize && allowed() && preparationAllowed() &&
            hasWindowFocus() && isShown && page.document?.flatVisible == true && page.topDraft &&
            page.penStyle.isTranslucent && !page.hasPenContact &&
            !page.needsShapePreview && !page.eraseWithNib && !page.partialErase
    }

    fun schedulePreparation() {
        val cache = retained ?: return
        if (!preparationQueued && canPrepare() && cache.needsPreparation(width, height)) {
            preparationQueued = true
            postOnAnimation(prepareFrame)
        }
    }

    fun cancelPreparation() {
        if (preparationQueued) removeCallbacks(prepareFrame)
        preparationQueued = false
    }
    var posts = 0L
        private set
    var partialRequests = 0L
        private set
    val ready get() = available && !full && dirty.isEmpty && posts > 0 && !disabled

    private val frame = Runnable {
        queued = false
        timings?.record(FRAME_WAIT, System.nanoTime() - scheduledAt)
        submit()
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        holder.addCallback(this)
        sheet.page.inkTimings = timings
        if (retained != null) sheet.page.retainTranslucentLift = ::promote
    }

    private fun pixels(bounds: InkBounds): Rect {
        val camera = sheet.page.camera
        val l = bounds.left; val t = bounds.top; val r = bounds.right; val b = bounds.bottom
        val x = floatArrayOf(camera.viewX(l, t), camera.viewX(l, b), camera.viewX(r, t), camera.viewX(r, b))
        val y = floatArrayOf(camera.viewY(t, l), camera.viewY(t, r), camera.viewY(b, l), camera.viewY(b, r))
        return Rect(floor(x.min() - 2).toInt(), floor(y.min() - 2).toInt(),
            ceil(x.max() + 2).toInt(), ceil(y.max() + 2).toInt()).also {
            if (!it.intersect(0, 0, width, height)) it.setEmpty()
        }
    }

    fun change(bounds: InkBounds? = null) {
        if (bounds == null) full = true
        else if (!full) dirty.union(pixels(bounds))
        schedule()
    }

    private val matchesSheetSize get() = width == sheet.width && height == sheet.height

    private fun promote(before: Long, start: Int): Boolean {
        if (disabled || !available || !allowed() || !matchesSheetSize) return false
        val page = sheet.page
        return timings.measure(RETAINED_LIFT) {
            checkNotNull(retained).promote(before, start, width, height,
                pixels(page.translucentBounds()), pixels(page.translucentBounds(start))) {
                if (!full) dirty.union(it)
                schedule()
            }
        }
    }

    fun schedule() {
        if (!disabled && !queued && available && allowed() && (full || !dirty.isEmpty)) {
            queued = true
            if (timings != null) scheduledAt = System.nanoTime()
            postOnAnimation(frame)
        }
    }

    private fun cancelFrame() {
        removeCallbacks(frame)
        queued = false
        cancelPreparation()
    }

    fun disable() {
        disabled = true
        sheet.page.inkTimings = null
        if (retained != null) sheet.page.retainTranslucentLift = null
        retained?.clear()
        cancelFrame()
        holder.removeCallback(this)
        visibility = GONE
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        cancelFrame()
        available = false
        retained?.clear()
        lost()
        available = width > 0 && height > 0
        change()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        available = false
        cancelFrame()
        full = true
        retained?.clear()
        lost()
    }

    /** Called in an animation callback immediately after the firmware session stops. */
    fun submitPending() {
        cancelFrame()
        submit()
    }

    private fun submit() {
        if (disabled || !available || !allowed() || (!full && dirty.isEmpty)) return
        val request = if (full) null else submittedDamage.apply { set(dirty) }
        try {
            val canvas = timings.measure(HOLDER_LOCK) {
                // SurfaceHolder may expand its input rect. Preserve the actual ink damage for E Ink.
                checkNotNull(holder.lockCanvas(request?.let { lockArea.apply { set(it) } })) { "No ink surface canvas" }
            }
            try {
                timings.measure(FRAME_DRAW) {
                    if (!matchesSheetSize || retained?.draw(canvas, width, height) != true) {
                        canvas.drawColor(Color.WHITE) // Applies only to the clip actually returned by the holder.
                        sheet.drawScene(canvas)
                    }
                }
            } finally { timings.measure(HOLDER_POST) { holder.unlockCanvasAndPost(canvas) } }
            if (request != null) partialRequests++
            full = false
            dirty.setEmpty()
            posts++
            posted(request)
            schedulePreparation()
        } catch (e: Exception) { failed(e) }
    }
}
