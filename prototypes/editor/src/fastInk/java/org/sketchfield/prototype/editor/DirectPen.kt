package org.sketchfield.prototype.editor

import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.InkStyle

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
    private data class Brush(val width: Float, val argb: Int, val fixedPressure: Boolean)
    private var sessionBrush: Brush? = null
    private var capInset = 0f
    private val visible = Rect()
    private val origin = IntArray(2)
    private val current = IntArray(2)
    private var repaintAfterPost = false
    private val scene = edge?.let {
        BooxSceneSurface(sheet, { resumed && !active && !androidOnly },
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
    private var before: Int? = null
    private var during: Int? = null
    private var after: Int? = null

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
        if (!value) interrupt() else scene?.schedule()
    }

    private fun scenePosted() {
        if (!repaintAfterPost) return
        repaintAfterPost = false
        if (!request("repaint") { checkNotNull(edge).repaint(checkNotNull(scene)) }) enableFallback()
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
        if (menu) sheet.cancelGesture()
    }

    override fun interrupt() {
        stream = -1L
        release("interrupted")
    }

    private fun eligibleHost(): Boolean {
        val host = scene ?: return false
        if (!resumed || menu || !host.isAttachedToWindow || !host.isShown || !host.hasWindowFocus() ||
            host.windowVisibility != View.VISIBLE || !host.isLaidOut || sheet.isLayoutRequested ||
            host.width != sheet.width || host.height != sheet.height ||
            sheet.page.document == null || sheet.page.eraseWithNib || sheet.page.partialErase || sheet.page.needsShapePreview ||
            sheet.page.penStyle.isTranslucent) return false
        if (!host.getLocalVisibleRect(visible) || visible.left != 0 || visible.top != 0 ||
            visible.right != host.width || visible.bottom != host.height) return false
        host.getLocationOnScreen(current)
        return !active || origin.contentEquals(current)
    }

    private fun validBatch(e: MotionEvent): Boolean {
        if (e.pointerCount != 1 || e.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS ||
            e.buttonState != 0 || (Build.VERSION.SDK_INT >= 33 && e.flags and MotionEvent.FLAG_CANCELED != 0)) return false
        // Use the widest replay cap for every sample, including those in a batched MOVE.
        fun inside(x: Float, y: Float, p: Float) = x >= capInset && x < sheet.width - capInset &&
            y >= capInset && y < sheet.height - capInset && p.isFinite()
        for (h in 0 until e.historySize) {
            if (!inside(e.getHistoricalX(0, h), e.getHistoricalY(0, h), e.getHistoricalPressure(0, h))) return false
        }
        return inside(e.x, e.y, e.pressure)
    }

    override fun touch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val down = action == MotionEvent.ACTION_DOWN
        val lift = action == MotionEvent.ACTION_UP
        if (down) {
            cancelIdleHandoff()
            if (contact) release("missed-lift") // Never join separate contacts.
            // A missing Android UP can also leave an ordinary draft on the paper.
            if (sheet.page.hasPenContact) sheet.page.cancelGesture()
            stream = event.downTime
        }
        if (!resumed || menu || !sheet.hasWindowFocus() || stream != event.downTime) return true
        if (down) {
            if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                epoch++
                starts = 0; firsts = 0; points = 0; ups = 0; stops = 0
                before = null; during = null; after = null
            }
            val scale = sheet.page.camera.scale
            val size = sheet.page.penSize
            val style = sheet.page.penStyle
            val width = (BasicPen.width(0.5f, size, style) * scale).toFloat()
            val color = 0xff000000.toInt() or sheet.page.inkColor.rgb
            val fixed = style == InkStyle.FINELINER
            capInset = (BasicPen.width(1f, size, style) * scale / 2).toFloat()
            val compatible = sessionBrush?.let { it.width == width && it.argb == color && it.fixedPressure == fixed } == true
            if (active && !compatible) release("brush-changed")
            if (!androidOnly && (active || scene?.ready == true) && eligibleHost() && validBatch(event)) {
                start(event, width, color, fixed)
            } else {
                release("handoff-for-input") // Pan, eraser, or an ineligible stylus.
                if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                    fallbackTips++
                    reason = when {
                        androidOnly -> "android-only"
                        scene?.ready != true -> "pending-scene"
                        else -> "ineligible-tip"
                    }
                }
            }
        } else if (contact) {
            if ((!lift && action != MotionEvent.ACTION_MOVE) || !eligibleHost() ||
                event.getPointerId(0) != id || !validBatch(event)) {
                release(if (action == MotionEvent.ACTION_CANCEL) "cancel" else "interrupted-batch")
            } else {
                sendBatch(event)
                if (lift && contact) finishContact() // Keep display ownership for a fast recontact.
            }
        }
        val doc = sheet.page.document
        val count = doc?.strokeCount
        val consumed = sheet.page.touch(event)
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
        if (lift || action == MotionEvent.ACTION_CANCEL) stream = -1L
        return consumed
    }

    private fun start(e: MotionEvent, width: Float, color: Int, fixedPressure: Boolean) {
        val pen = edge ?: return
        val host = checkNotNull(scene)
        sheet.requestUnbufferedDispatch(e)
        id = e.getPointerId(0)
        if (!active) {
            current.copyInto(origin)
            before = readState()
            active = true // Own cleanup even if START partially succeeds.
            sessionBrush = Brush(width, color, fixedPressure)
            starts++
            if (!request("start") { pen.start(host, width, color) }) { release("start-error"); return }
            during = readState()
        }
        val x = if (e.historySize == 0) e.x else e.getHistoricalX(0, 0)
        val y = if (e.historySize == 0) e.y else e.getHistoricalY(0, 0)
        val pressure = if (e.historySize == 0) e.pressure else e.getHistoricalPressure(0, 0)
        needsUp = true
        firsts++
        if (!request("moveTo") { pen.first(host, x, y, width, previewPressure(pressure)) }) {
            release("first-error")
            return
        }
        lastSentX = x
        lastSentY = y
        reason = "drawing-requested"
        if (e.historySize > 0) sendBatch(e, 1)
    }

    private fun previewPressure(input: Float) =
        if (sessionBrush?.fixedPressure == true) .5f else input.coerceIn(0f, 1f)

    private fun sendBatch(e: MotionEvent, fromHistory: Int = 0) {
        val pen = edge ?: return
        val host = checkNotNull(scene)
        if (!request("quadTo") {
            for (h in fromHistory until e.historySize) {
                lastSentX = e.getHistoricalX(0, h)
                lastSentY = e.getHistoricalY(0, h)
                points++
                pen.point(host, lastSentX, lastSentY, previewPressure(e.getHistoricalPressure(0, h)))
            }
            val x = e.x
            val y = e.y
            // A stationary lift adds no segment. Skip that extra firmware command, but keep
            // the raw UP sample for the editable stroke and send genuine terminal movement.
            if (e.actionMasked != MotionEvent.ACTION_UP || x != lastSentX || y != lastSentY) {
                points++
                pen.point(host, x, y, previewPressure(e.pressure))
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
        // Attempt every cleanup step after failure. Never send another point or penUp on cancel.
        endTrack()
        request("pause") { pen.pause() }
        stops++
        request("stop") { pen.stop() }
        after = readState()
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
                if (repaintAfterPost && scene?.ready == true) scenePosted()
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

    // The SDK can return zero for unavailable firmware queries. Never use this value as a gate.
    private fun readState(): Int? = try { edge?.state() }
        catch (_: Exception) { null } catch (_: LinkageError) { null }

    override fun diagnostics() = "sf-direct-pen capability=${selection.capability} backend=" +
        (if (androidOnly) "android-fallback" else "boox-direct") +
        " epoch=$epoch active=$active contact=$contact frameReady=${scene?.ready == true} reason=$reason failure=${failed ?: "none"}" +
        " scenePosts=${scene?.posts ?: 0} partialPosts=${scene?.partialRequests ?: 0}" +
        " startReq=$starts moveToReq=$firsts quadReq=$points upReq=$ups stopReq=$stops" +
        " sdkState(before/drawing/stopped)=$before/$during/$after fallbackTips=$fallbackTips" +
        " androidLifts=$androidLifts finalOwner=android panel=unverified"

    private companion object {
        const val TAG = "SketchfieldDirectPen"
        // Keep firmware ownership through short pauses in handwriting. This is a tuning
        // candidate, not a measured pen or panel latency.
        const val IDLE_HANDOFF_MS = 350L
    }
}
