package org.sketchfield.prototype.editor

import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver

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
    private var needsUp = false
    private var width = 0f
    private val visible = Rect()
    private val origin = IntArray(2)
    private val current = IntArray(2)
    private var observer: ViewTreeObserver? = null

    // A rapid recontact before the prior Android scene was submitted is entirely Android-owned.
    // No waiting on the input thread; this callback only acknowledges a window frame, never draws.
    private var generation = 0L
    private var submitted = -1L
    private var awaiting = -1L
    private val beforeDraw = ViewTreeObserver.OnPreDrawListener {
        if (active && !eligibleHost()) release("host-changed")
        if (!active && !androidOnly && sheet.isHardwareAccelerated && submitted != generation && awaiting != generation) {
            val token = generation
            awaiting = token
            sheet.viewTreeObserver.registerFrameCommitCallback {
                if (token == generation) submitted = token
            }
        }
        !active // Preserve the last committed display list, including paper, across unrelated invalidations.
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

    init { Log.i(TAG, diagnostics()) }

    override fun sceneChanged() { generation++ }
    override fun geometryChanged() {
        sceneChanged()
        release("host-changed") // Keep the Android samples; a layout is not a canceled pointer stream.
    }

    override fun attached(value: Boolean) {
        if (value && !androidOnly) {
            observer = sheet.viewTreeObserver.also { it.addOnPreDrawListener(beforeDraw) }
        } else {
            interrupt()
            observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(beforeDraw)
            observer = null
            sceneChanged()
        }
    }

    override fun resumed(value: Boolean) {
        resumed = value
        if (!value) interrupt()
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
        if (!resumed || menu || !sheet.isAttachedToWindow || !sheet.isShown || !sheet.hasWindowFocus() ||
            sheet.windowVisibility != View.VISIBLE || !sheet.isHardwareAccelerated || !sheet.isLaidOut ||
            sheet.isLayoutRequested || sheet.page.document == null || sheet.page.eraseWithNib) return false
        if (!sheet.getLocalVisibleRect(visible) || visible.left != 0 || visible.top != 0 ||
            visible.right != sheet.width || visible.bottom != sheet.height) return false
        sheet.getLocationOnScreen(current)
        return !active || origin.contentEquals(current)
    }

    private fun validBatch(e: MotionEvent): Boolean {
        if (e.pointerCount != 1 || e.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS ||
            e.buttonState != 0 || (Build.VERSION.SDK_INT >= 33 && e.flags and MotionEvent.FLAG_CANCELED != 0)) return false
        // The hardware tip has a radius too. Never issue even a historical cap across the toolbar.
        val inset = width * 0.5f
        fun inside(x: Float, y: Float, p: Float) = x >= inset && x < sheet.width - inset &&
            y >= inset && y < sheet.height - inset && p.isFinite()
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
            release("recontact")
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
            width = (4 * sheet.page.camera.scale).toFloat()
            if (!androidOnly && submitted == generation && eligibleHost() && validBatch(event)) {
                start(event)
            } else if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                fallbackTips++
                reason = when {
                    androidOnly -> "android-only"
                    submitted != generation -> "pending-scene"
                    else -> "ineligible-tip"
                }
            }
        } else if (active) {
            if ((!lift && action != MotionEvent.ACTION_MOVE) || !eligibleHost() ||
                event.getPointerId(0) != id || !validBatch(event)) {
                release(if (action == MotionEvent.ACTION_CANCEL) "cancel" else "interrupted-batch")
            } else {
                sendBatch(event)
                if (lift) release("lift") // Includes final point. Release before commit or replay.
            }
        }
        val doc = sheet.page.document
        val count = doc?.strokeCount
        val consumed = sheet.page.touch(event)
        if (lift) {
            if (count != null && doc.strokeCount == count + 1) androidLifts++
            if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) Log.i(TAG, diagnostics())
        }
        if (active && !sheet.page.hasPenContact) release("page-canceled")
        if (lift || action == MotionEvent.ACTION_CANCEL) stream = -1L
        return consumed
    }

    private fun start(e: MotionEvent) {
        val pen = edge ?: return
        sheet.requestUnbufferedDispatch(e)
        current.copyInto(origin)
        before = readState()
        active = true // Own cleanup even if START partially succeeds.
        id = e.getPointerId(0)
        starts++
        if (!request("start") { pen.start(sheet, width) }) { release("start-error"); return }
        during = readState()
        val x = if (e.historySize == 0) e.x else e.getHistoricalX(0, 0)
        val y = if (e.historySize == 0) e.y else e.getHistoricalY(0, 0)
        needsUp = true
        firsts++
        if (!request("moveTo") { pen.first(x, y, width) }) { release("first-error"); return }
        reason = "drawing-requested"
        if (e.historySize > 0) sendBatch(e, 1)
    }

    private fun sendBatch(e: MotionEvent, fromHistory: Int = 0) {
        val pen = edge ?: return
        if (!request("quadTo") {
            for (h in fromHistory until e.historySize) {
                points++
                pen.point(e.getHistoricalX(0, h), e.getHistoricalY(0, h))
            }
            points++
            pen.point(e.x, e.y)
        }) release("point-error")
    }

    private fun release(why: String) {
        if (!active) return
        val pen = checkNotNull(edge)
        // Each cleanup step is attempted even if its predecessor failed. Never synthesize a
        // coordinate on cancel, and never issue a second penUp, even after an exception.
        if (needsUp) { needsUp = false; ups++; request("up") { pen.up() } }
        request("pause") { pen.pause() }
        stops++
        request("stop") { pen.stop() }
        after = readState()
        active = false
        id = MotionEvent.INVALID_POINTER_ID
        reason = why
        if (sheet.isAttachedToWindow && sheet.isShown) request("repaint") { pen.repaint(sheet) }
        sceneChanged()
        if (failed != null) sheet.enableAndroidInk()
        sheet.invalidate()
        if (why != "lift") Log.i(TAG, diagnostics()) // Normal lift logs after the Android edit.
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
        " epoch=$epoch active=$active frameReady=${submitted == generation} reason=$reason failure=${failed ?: "none"}" +
        " startReq=$starts moveToReq=$firsts quadReq=$points upReq=$ups stopReq=$stops" +
        " sdkState(before/drawing/stopped)=$before/$during/$after fallbackTips=$fallbackTips" +
        " androidLifts=$androidLifts finalOwner=android panel=unverified"

    private companion object { const val TAG = "SketchfieldDirectPen" }
}
