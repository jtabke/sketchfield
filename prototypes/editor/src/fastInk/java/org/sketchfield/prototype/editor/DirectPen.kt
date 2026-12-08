package org.sketchfield.prototype.editor

import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.prototype.editor.InkStageTimings.Stage.INPUT_CURRENT_AGE
import org.sketchfield.prototype.editor.InkStageTimings.Stage.INPUT_OLDEST_AGE
import org.sketchfield.prototype.editor.InkStageTimings.Stage.PAGE_INPUT

internal fun editorFastInk(sheet: EditorSheet): EditorFastInk {
    val selection = try { selectDirectPen() }
    catch (e: Exception) { DirectSelection("init-" + e.javaClass.simpleName) }
    catch (e: LinkageError) { DirectSelection("init-" + e.javaClass.simpleName) }
    return DirectPen(sheet, selection)
}

/** All state and SDK commands belong to the sheet's UI thread. No queued point or SDK callback. */
private class DirectPen(private val sheet: EditorSheet, private val selection: DirectSelection) : EditorFastInk {
    private val edge = selection.edge
    private var failed: String? = null
    override val androidOnly get() = edge == null || failed != null
    override var active = false
        private set
    private var resumed = false
    private var menu = false
    private var stream = -1L
    private var id = MotionEvent.INVALID_POINTER_ID
    private val contact get() = id != MotionEvent.INVALID_POINTER_ID
    private val idleFrame = Runnable { if (active && !contact) release("idle", submitNow = true) }
    private val idleHandoff = Runnable { sheet.postOnAnimation(idleFrame) }
    private fun cancelIdleHandoff() {
        sheet.removeCallbacks(idleHandoff)
        sheet.removeCallbacks(idleFrame)
    }
    private var lastSentX = 0f
    private var lastSentY = 0f
    private var needsUp = false
    private data class Brush(val width: Float, val argb: Int, val style: InkStyle)
    private var sessionBrush: Brush? = null
    private var capInset = 0f
    private val visible = Rect()
    private val origin = IntArray(2)
    private val current = IntArray(2)
    private var repaintAfterPost = false
    private var preferRegionalRepaint = false
    private val scene = edge?.let {
        BooxSceneSurface(sheet, { resumed && !active && !androidOnly }, { !menu && stream == -1L },
            { release("surface-lost") }, ::surfaceFailed, ::scenePosted)
    }

    private var epoch = 0L
    private var starts = 0
    private var firsts = 0
    private var points = 0
    private var ups = 0
    private var stops = 0
    private var androidLifts = 0L
    private var fallbackTips = 0L
    private var reason = if (androidOnly) "unavailable" else "ready"
    private val batch = StylusSampleBatch()

    init {
        scene?.let { sheet.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        Log.i(TAG, diagnostics())
    }

    override fun sceneChanged(bounds: InkBounds?) { scene?.change(bounds) }
    override fun geometryChanged() {
        release("host-changed") // Keep the Android samples; a layout is not a canceled pointer stream.
        sceneChanged()
    }

    override fun attached(value: Boolean) {
        if (!value) interrupt() else scene?.schedule()
    }

    override fun resumed(value: Boolean) {
        resumed = value
        if (!value) interrupt() else scene?.let { it.schedule(); it.schedulePreparation() }
    }

    private fun scenePosted(damage: Rect?) {
        if (!repaintAfterPost) return
        repaintAfterPost = false
        val region = damage?.takeIf { preferRegionalRepaint && !it.isEmpty }
        if (!request("repaint") { checkNotNull(edge).repaint(checkNotNull(scene), region) }) enableFallback()
    }

    private fun surfaceFailed(error: Exception) {
        noteFailure("surface", error)
        release("surface-error")
        enableFallback()
    }

    private fun enableFallback() {
        scene?.disable()
        sheet.enableAndroidInk()
        sheet.invalidate()
    }

    override fun menuVisible(value: Boolean) {
        menu = value
        if (menu) sheet.cancelGesture() else windowFocusRestored()
    }

    override fun windowFocusRestored() {
        // Popup focus does not invalidate a submitted buffer. Geometry, surface replacement,
        // and canceled drafts already mark their own damage; resubmit only if they did.
        if (androidOnly) sheet.invalidate()
        else scene?.let { it.schedule(); it.schedulePreparation() }
    }

    override fun interrupt() {
        stream = -1L
        scene?.cancelPreparation()
        release("interrupted")
    }

    private fun eligibleHost(): Boolean {
        val host = scene ?: return false
        if (!resumed || menu || !host.isAttachedToWindow || !host.isShown || !host.hasWindowFocus() ||
            host.windowVisibility != View.VISIBLE || !host.isLaidOut || sheet.isLayoutRequested ||
            host.width != sheet.width || host.height != sheet.height ||
            sheet.page.document == null || sheet.page.eraseWithNib || sheet.page.partialErase || sheet.page.needsShapePreview ||
            (sheet.page.penStyle.isTranslucent && edge?.supportsDryMediaPreview != true)) return false
        if (!host.getLocalVisibleRect(visible) || visible.left != 0 || visible.top != 0 ||
            visible.right != host.width || visible.bottom != host.height) return false
        host.getLocationOnScreen(current)
        return !active || origin.contentEquals(current)
    }

    private fun canForward(e: MotionEvent): Boolean =
        e.pointerCount == 1 && e.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS &&
            e.buttonState == 0 && (Build.VERSION.SDK_INT < 33 || e.flags and MotionEvent.FLAG_CANCELED == 0)

    private fun prepareForFirmware(event: MotionEvent): Boolean =
        canForward(event) && batch.capture(event, capInset, sheet.width, sheet.height)

    override fun touch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val down = action == MotionEvent.ACTION_DOWN
        val lift = action == MotionEvent.ACTION_UP
        if (down) {
            scene?.cancelPreparation()
            cancelIdleHandoff()
            if (contact) release("missed-lift") // Never join separate contacts.
            // A missing Android UP can also leave an ordinary draft on the paper.
            if (sheet.page.hasPenContact) sheet.page.cancelGesture()
            stream = event.downTime
        }
        if (!resumed || menu || !sheet.hasWindowFocus() || stream != event.downTime) return true
        batch.clear()
        if (down) {
            if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                epoch++
                starts = 0; firsts = 0; points = 0; ups = 0; stops = 0
            }
            val scale = sheet.page.camera.scale
            val size = sheet.page.penSize
            val style = sheet.page.penStyle
            val width = (BasicPen.width(0.5f, size, style) * scale).toFloat()
            val color = firmwarePreviewColor(sheet.page.inkColor.rgb, style)
            val brush = Brush(width, color, style)
            capInset = (BasicPen.width(1f, size, style) * scale / 2).toFloat()
            if (active && sessionBrush != brush) release("brush-changed")
            val rejection = when {
                androidOnly -> "android-only"
                sheet.page.eraseWithNib || sheet.page.partialErase || sheet.page.needsShapePreview -> "editing-tool"
                !canForward(event) -> "pointer-or-button"
                !eligibleHost() -> "host-unavailable"
                !active && scene?.ready != true -> "pending-scene"
                !batch.capture(event, capInset, sheet.width, sheet.height) -> "sample-outside-host-or-invalid"
                else -> null
            }
            if (rejection == null) {
                start(event, brush)
            } else {
                release("handoff-for-input")
                if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                    fallbackTips++
                    reason = rejection
                }
            }
        } else if (contact) {
            if ((!lift && action != MotionEvent.ACTION_MOVE) || !eligibleHost() ||
                event.getPointerId(0) != id || !prepareForFirmware(event)) {
                release(if (action == MotionEvent.ACTION_CANCEL) "cancel" else "interrupted-batch")
            } else {
                sendBatch(lift)
                if (lift && contact) finishContact() // Keep display ownership for a fast recontact.
            }
        }
        val page = sheet.page
        val doc = page.document
        val count = doc?.strokeCount
        val timings = scene?.timings?.takeIf {
            !active && (page.hasTranslucentDraft || (down && event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS &&
                page.penStyle.isTranslucent && !page.needsShapePreview && !page.partialErase && !page.eraseWithNib))
        }
        if (timings != null) {
            val now = SystemClock.uptimeMillis()
            val oldest = if (event.historySize == 0) event.eventTime else event.getHistoricalEventTime(0)
            timings.record(INPUT_CURRENT_AGE, (now - event.eventTime) * 1_000_000)
            timings.record(INPUT_OLDEST_AGE, (now - oldest) * 1_000_000)
        }
        val consumed = timings.measure(PAGE_INPUT) { page.touch(event, batch.takeIf { it.size != 0 }) }
        if (lift) {
            val committed = count != null && doc.strokeCount == count + 1
            if (committed) androidLifts++
            if (active) {
                if (committed) sheet.postDelayed(idleHandoff, IDLE_HANDOFF_MS)
                else release("lift-not-committed") // Remove firmware-only ink the page refused.
            }
            // Edge requests and fallback counts remain readable via dumpsys. Do not format and
            // emit a log line on every normal lift, including every letter of a rapid burst.
        }
        if (contact && !sheet.page.hasPenContact) release("page-canceled")
        if (lift || action == MotionEvent.ACTION_CANCEL) {
            stream = -1L
            scene?.schedulePreparation()
        }
        return consumed
    }

    private fun start(e: MotionEvent, brush: Brush) {
        val width = brush.width
        val pen = edge ?: return
        val host = checkNotNull(scene)
        sheet.requestUnbufferedDispatch(e)
        id = e.getPointerId(0)
        if (!active) {
            current.copyInto(origin)
            active = true // Own cleanup even if START partially succeeds.
            sessionBrush = brush
            starts++
            if (!request("start") { pen.start(host, width, brush.argb) }) { release("start-error"); return }
        }
        val x = batch.x(0)
        val y = batch.y(0)
        val pressure = batch.pressure(0)
        needsUp = true
        firsts++
        if (!request("moveTo") { pen.first(host, x, y, width, previewPressure(pressure)) }) {
            release("first-error")
            return
        }
        lastSentX = x
        lastSentY = y
        reason = "drawing-requested"
        if (batch.size > 1) sendBatch(lift = false, start = 1)
    }

    private fun previewPressure(input: Float) =
        if (sessionBrush?.style == InkStyle.PEN) input.coerceIn(0f, 1f) else .5f

    private fun sendBatch(lift: Boolean, start: Int = 0) {
        val pen = edge ?: return
        val host = checkNotNull(scene)
        if (!request("quadTo") {
            for (i in start until batch.size) {
                val x = batch.x(i)
                val y = batch.y(i)
                // Skip a stationary terminal point only in firmware. Keep it in the document.
                if (lift && i == batch.size - 1 && x == lastSentX && y == lastSentY) continue
                points++
                pen.point(host, x, y, previewPressure(batch.pressure(i)))
                lastSentX = x
                lastSentY = y
            }
        }) release("point-error")
    }

    private fun endTrack(): Boolean {
        id = MotionEvent.INVALID_POINTER_ID
        if (!needsUp) return true
        needsUp = false
        ups++
        return request("up") { checkNotNull(edge).up() }
    }

    private fun finishContact() {
        if (endTrack()) reason = "lift-held" else release("up-error")
    }

    private fun release(why: String, submitNow: Boolean = false) {
        cancelIdleHandoff()
        if (!active) return
        val pen = checkNotNull(edge)
        val interruptedTrack = contact || why == "lift-not-committed"
        // A normal highlighter handoff repairs only the committed stroke. Layout changes and
        // interrupted contacts still require the whole-sheet recovery path.
        preferRegionalRepaint = !interruptedTrack && why == "idle" && sessionBrush?.style == InkStyle.HIGHLIGHTER
        // Attempt every cleanup step after failure. Never send another point or penUp on cancel.
        endTrack()
        request("pause") { pen.pause() }
        stops++
        request("stop") { pen.stop() }
        active = false
        sessionBrush = null
        id = MotionEvent.INVALID_POINTER_ID
        reason = why
        if (failed != null) enableFallback() else {
            repaintAfterPost = true
            if (interruptedTrack) sceneChanged() else {
                // At normal idle, do not leave an event-loop gap between STOP and the Android
                // buffer post. Until this frame begins, a new DOWN can still cancel the handoff.
                if (submitNow) scene?.submitPending() else scene?.schedule()
                // A completely clipped mark has no pending buffer damage but still needs a handoff.
                if (repaintAfterPost && scene?.ready == true) scenePosted(null)
            }
        }
        if (why != "idle") Log.i(TAG, diagnostics())
    }

    private inline fun request(name: String, action: () -> Unit): Boolean {
        try { action(); return true }
        catch (e: Exception) { noteFailure(name, e) }
        catch (e: LinkageError) { noteFailure(name, e) }
        return false
    }

    private fun noteFailure(name: String, cause: Throwable) {
        val detail = "$name-${cause.javaClass.simpleName}"
        failed = failed?.let { "$it,$detail" } ?: detail
    }

    override fun timingDiagnostics() = scene?.timings?.report()

    override fun diagnostics() = "sf-direct-pen capability=${selection.capability} backend=" +
        (if (androidOnly) "android-fallback" else "boox-direct") +
        " epoch=$epoch active=$active contact=$contact frameReady=${scene?.ready == true} reason=$reason failure=${failed ?: "none"}" +
        " scenePosts=${scene?.posts ?: 0} partialPosts=${scene?.partialRequests ?: 0}" +
        " startReq=$starts moveToReq=$firsts quadReq=$points upReq=$ups stopReq=$stops" +
        " fallbackTips=$fallbackTips" +
        " androidLifts=$androidLifts finalOwner=android panel=unverified" +
        (scene?.retained?.let {
            " retainedReady=${scene.retainedReady} retainedSteps=${it.steps} retainedBuilds=${it.builds}" +
                " retainedLifts=${it.promotions} unchangedLifts=${it.unchangedLifts}"
        } ?: "")

    private companion object {
        const val TAG = "SketchfieldDirectPen"

        // The firmware brush is opaque. Approximate the live tint on white paper; the document
        // still saves the requested color, opacity behavior and raw samples for exact replay.
        fun firmwarePreviewColor(rgb: Int, style: InkStyle): Int {
            val alpha = when (style) {
                InkStyle.HIGHLIGHTER -> HIGHLIGHTER_ALPHA
                InkStyle.PENCIL -> pencilAlpha(.5f)
                else -> 255
            }
            fun paper(channel: Int) = (channel * alpha + 255 * (255 - alpha) + 127) / 255
            return 0xff000000.toInt() or (paper(rgb shr 16 and 255) shl 16) or
                (paper(rgb shr 8 and 255) shl 8) or paper(rgb and 255)
        }
        // Keep firmware ownership through short pauses in handwriting. This is a tuning
        // candidate, not a measured pen or panel latency.
        const val IDLE_HANDOFF_MS = 350L
    }
}
