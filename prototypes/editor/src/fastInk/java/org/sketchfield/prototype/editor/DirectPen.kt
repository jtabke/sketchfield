package org.sketchfield.prototype.editor

import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.PaperTone
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.prototype.editor.InkStageTimings.Stage.INPUT_CURRENT_AGE
import org.sketchfield.prototype.editor.InkStageTimings.Stage.INPUT_OLDEST_AGE
import org.sketchfield.prototype.editor.InkStageTimings.Stage.PAGE_INPUT

internal fun editorFastInk(sheet: EditorSheet): EditorFastInk {
    if (BuildConfig.BOOX_TOUCH_HELPER) {
        createTouchHelperFastInk(sheet)?.let { return it }
    }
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
    private var liftedAt = 0L
    private val idleFrame = Runnable { if (active && !contact) release("idle", submitNow = true) }
    private val idleHandoff = Runnable { sheet.postOnAnimation(idleFrame) }
    private fun cancelIdleHandoff() {
        sheet.removeCallbacks(idleHandoff)
        sheet.removeCallbacks(idleFrame)
    }
    private fun scheduleIdleHandoff(delayMs: Long = IDLE_HANDOFF_MS) {
        cancelIdleHandoff()
        sheet.postDelayed(idleHandoff, delayMs.coerceAtLeast(0L))
    }
    private var lastSentX = 0f
    private var lastSentY = 0f
    private var needsUp = false
    private var lassoTrack = false
    private data class Brush(val width: Float, val argb: Int, val style: BooxStrokeStyle)
    private var sessionBrush: Brush? = null
    private var lastNativeBrush: BooxStrokeStyle? = null
    private var insetLeft = 0f
    private var insetTop = 0f
    private var insetRight = 0f
    private var insetBottom = 0f
    private val visible = Rect()
    private val origin = IntArray(2)
    private val current = IntArray(2)
    private var repaintAfterPost = false
    private var preferRegionalRepaint = false
    private var inFastNav = false
    private var fastNavTarget: View? = null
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
        if (inFastNav) {
            edge?.repaintFast(checkNotNull(scene))
            return
        }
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
        if (inFastNav) {
            inFastNav = false
            val target = fastNavTarget ?: scene
            fastNavTarget = null
            target?.let { edge?.setFastNavigation(it, false) }
        }
        scene?.cancelPreparation()
        release("interrupted")
    }

    override fun navigating(active: Boolean, overlay: View?) {
        val host = scene ?: return
        val pen = edge ?: return
        if (androidOnly) return
        if (active) {
            if (this.active) release("handoff-for-nav", submitNow = true)
            if (!inFastNav) {
                val target = overlay ?: host
                fastNavTarget = target
                inFastNav = true
                pen.setFastNavigation(target, true)
                pen.repaintFast(target)
            }
        } else if (inFastNav) {
            inFastNav = false
            val target = fastNavTarget ?: overlay ?: host
            fastNavTarget = null
            pen.setFastNavigation(target, false)
            preferRegionalRepaint = false
            repaintAfterPost = false
            // Synchronously render crisp full-res vector scene underneath before overlay hides.
            host.change()
            host.submitPending()
            // Settle crisp E Ink waveform on the next animation frame once overlay is GONE.
            host.postOnAnimation {
                if (!inFastNav && !this.active && !androidOnly) {
                    if (!request("repaint") { pen.repaint(host, null) }) enableFallback()
                }
            }
        }
    }

    override fun onNavigationFrame(overlay: View) {
        if (!inFastNav || androidOnly) return
        edge?.repaintFast(overlay)
    }

    override fun releaseForShape() {
        // Keep stream active so the user can finish lifting the recognized shape cleanly,
        // and synchronously post the snapped vector shape to wipe the crooked firmware mark.
        release("shape-recognized", submitNow = true)
    }

    override fun fullRefresh() {
        if (androidOnly) {
            sheet.invalidate()
            return
        }
        val host = scene ?: return
        val pen = edge ?: return
        if (inFastNav) {
            inFastNav = false
            val target = fastNavTarget ?: host
            fastNavTarget = null
            pen.setFastNavigation(target, false)
        }
        cancelIdleHandoff()
        if (active) release("manual-refresh", submitNow = false)
        if (androidOnly) return
        preferRegionalRepaint = false
        repaintAfterPost = false
        reason = "manual-refresh"
        host.change()
        host.submitPending()
        if (!androidOnly) pen.fullRefresh(host)
    }

    override fun hover(event: MotionEvent) {
        if (!active || contact || event.actionMasked != MotionEvent.ACTION_HOVER_MOVE) return
        if (event.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS) return
        val elapsed = SystemClock.uptimeMillis() - liftedAt
        if (elapsed >= MAX_HOVER_HOLD_MS) return
        val remaining = minOf(IDLE_HANDOFF_MS, MAX_HOVER_HOLD_MS - elapsed)
        if (remaining > 0L) scheduleIdleHandoff(remaining)
    }

    private fun eligibleHostMove(forLasso: Boolean = lassoTrack): Boolean {
        val host = scene ?: return false
        val page = sheet.page
        val toolOk = if (forLasso) page.strokeSelection.enabled && !page.imageSelection.enabled && page.document?.canEditActive == true
        else page.topDraft && !page.eraseWithNib && !page.partialErase && !page.lineTool && !page.textTool &&
            !page.eyedropperMode && !page.ruler.visible && !page.symmetry.active &&
            page.paperTone == PaperTone.WHITE &&
            page.inkColor != org.sketchfield.core.ink.InkColor.WHITE &&
            !(page.calligraphyNib && (page.penStyle == InkStyle.PEN || page.penStyle == InkStyle.BRUSH)) &&
            !(page.gridSnap && page.paperGrid != PaperGrid.NONE) &&
            (!page.penStyle.isTranslucent || edge?.supportsDryMediaPreview == true)
        return resumed && !menu && host.isAttachedToWindow && host.isShown && host.hasWindowFocus() &&
            host.windowVisibility == View.VISIBLE && host.isLaidOut && !sheet.isLayoutRequested &&
            host.width == sheet.width && host.height == sheet.height && toolOk
    }

    private fun eligibleHostDown(forLasso: Boolean = false): Boolean {
        val host = scene ?: return false
        if (!eligibleHostMove(forLasso)) return false
        if (!host.getLocalVisibleRect(visible) || visible.left != 0 || visible.top != 0 ||
            visible.right != host.width || visible.bottom != host.height) return false
        host.getLocationOnScreen(current)
        return !active || origin.contentEquals(current)
    }

    private fun computeEdgeInsets(capInset: Float) {
        val host = scene ?: return
        val metrics = host.resources.displayMetrics
        // Enforce cap inset on any edge bordering chrome or a split-screen neighbor; physical
        // screen boundaries clip firmware ink natively without risking bleed into the toolbar.
        insetLeft = if (current[0] > 0) capInset else 0f
        insetTop = if (current[1] > 0) capInset else 0f
        insetRight = if (current[0] + host.width < metrics.widthPixels) capInset else 0f
        insetBottom = if (current[1] + host.height < metrics.heightPixels) capInset else 0f
    }

    private fun canForwardPointer(e: MotionEvent, index: Int): Boolean =
        index in 0 until e.pointerCount && e.getToolType(index) == MotionEvent.TOOL_TYPE_STYLUS &&
            e.buttonState == 0 && (Build.VERSION.SDK_INT < 33 || e.flags and MotionEvent.FLAG_CANCELED == 0)

    private fun prepareForFirmware(event: MotionEvent, index: Int): Boolean =
        canForwardPointer(event, index) &&
            batch.capture(event, index, insetLeft, insetTop, insetRight, insetBottom, sheet.width, sheet.height)

    override fun touch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val actionIndex = event.actionIndex
        val firstDown = action == MotionEvent.ACTION_DOWN
        val pointerDown = action == MotionEvent.ACTION_POINTER_DOWN
        val finalUp = action == MotionEvent.ACTION_UP
        val pointerUp = action == MotionEvent.ACTION_POINTER_UP
        if (firstDown) {
            scene?.cancelPreparation()
            cancelIdleHandoff()
            if (contact) release("missed-lift") // Never join separate contacts.
            // A missing Android UP can also leave an ordinary draft on the paper.
            if (sheet.page.hasPenContact) sheet.page.cancelGesture()
            stream = event.downTime
        }
        if (!resumed || menu || !sheet.hasWindowFocus() || stream != event.downTime) return true
        batch.clear()

        val stylusDown = !contact && (firstDown || pointerDown) &&
            event.getToolType(actionIndex) == MotionEvent.TOOL_TYPE_STYLUS
        var stylusLift = false
        if (stylusDown) {
            scene?.cancelPreparation()
            cancelIdleHandoff()
            epoch++
            starts = 0; firsts = 0; points = 0; ups = 0; stops = 0
            val page = sheet.page
            val doc = page.document
            // Dismiss ephemeral finger quick-selection on stylus down outside its box so the very
            // first drawing stroke runs on zero-lag BOOX firmware ink.
            if (doc != null && page.strokeSelection.quickSelect &&
                !page.strokeSelection.hitsSelectionOrHandles(event, actionIndex, doc)) {
                page.strokeSelection.setEnabled(false)
                page.onToolModeChanged?.invoke()
            }
            if (doc != null && page.selectedTextId != null && !page.hitsSelectedText(event, actionIndex, doc)) {
                page.clearTextSelection()
                page.onToolModeChanged?.invoke()
            }
            val isLasso = doc != null && page.strokeSelection.enabled && !page.strokeSelection.quickSelect &&
                page.strokeSelection.willStartLasso(event, actionIndex, doc)
            val brush: Brush
            val capInset: Float
            if (isLasso) {
                val width = (2f * sheet.resources.displayMetrics.density).coerceAtLeast(2f)
                brush = Brush(width, android.graphics.Color.BLACK, BooxStrokeStyle.DASH)
                capInset = width * 0.5f
            } else {
                val scale = page.camera.scale
                val widthScale = page.currentWidthScale()
                val size = page.penSize
                val style = page.penStyle
                val width = (BasicPen.width(1.0f, size, style, widthScale) * scale).toFloat()
                val color = opaqueInkArgb(page.inkColor)
                brush = Brush(width, color, BooxStrokeStyle.from(style))
                capInset = (BasicPen.width(1f, size, style, widthScale) * scale / 2).toFloat()
            }
            if (active && sessionBrush != brush) release("brush-changed")
            // If only non-firmware edits are waiting for the next animation frame (e.g., after
            // Undo or pan), flush synchronously so this stroke can use BOOX firmware ink.
            if (!active && !androidOnly && !repaintAfterPost && scene?.ready != true && eligibleHostDown(isLasso)) {
                scene?.submitPending()
            }
            val hostOk = eligibleHostDown(isLasso)
            if (hostOk) computeEdgeInsets(capInset)
            val rejection = when {
                androidOnly -> "android-only"
                !isLasso && (page.eraseWithNib || page.partialErase || page.lineTool || page.textTool) -> "editing-tool"
                !canForwardPointer(event, actionIndex) -> "pointer-or-button"
                !hostOk -> "host-unavailable"
                !active && scene?.ready != true -> "pending-scene"
                !batch.capture(event, actionIndex, insetLeft, insetTop, insetRight, insetBottom,
                    sheet.width, sheet.height) -> "sample-outside-host-or-invalid"
                else -> null
            }
            if (rejection == null) {
                lassoTrack = isLasso
                start(event, actionIndex, brush)
            } else {
                lassoTrack = false
                release("handoff-for-input")
                fallbackTips++
                reason = rejection
            }
        } else if (firstDown) {
            // Non-stylus first touch (finger navigation, palm, or eraser tip).
            if (active && event.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER) {
                release("handoff-for-input")
            }
        } else if (contact) {
            val idx = event.findPointerIndex(id)
            val ending = (finalUp || pointerUp) && actionIndex == idx
            val canceled = action == MotionEvent.ACTION_CANCEL ||
                (ending && Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0)
            if (canceled || idx < 0 || !eligibleHostMove() || !prepareForFirmware(event, idx)) {
                release(if (canceled) "cancel" else "interrupted-batch")
            } else {
                stylusLift = ending
                val otherPointerEvent = (pointerDown || pointerUp) && actionIndex != idx
                sendBatch(lift = ending, skipStationary = ending || otherPointerEvent)
                if (ending && contact) finishContact() // Keep display ownership for a fast recontact.
            }
        } else if (pointerDown && active) {
            // Two-finger navigation starting while firmware session is held idle.
            if (event.pointerCount >= 2 && (0 until event.pointerCount).all {
                    event.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER
                }) {
                release("handoff-for-nav", submitNow = true)
            }
        }

        val page = sheet.page
        val doc = page.document
        val count = doc?.strokeCount
        val timings = scene?.timings?.takeIf {
            !active && (page.hasTranslucentDraft || (stylusDown &&
                page.penStyle.isTranslucent && !page.lineTool && !page.textTool && !page.partialErase && !page.eraseWithNib))
        }
        if (timings != null) {
            val now = SystemClock.uptimeMillis()
            val oldest = if (event.historySize == 0) event.eventTime else event.getHistoricalEventTime(0)
            timings.record(INPUT_CURRENT_AGE, (now - event.eventTime) * 1_000_000)
            timings.record(INPUT_OLDEST_AGE, (now - oldest) * 1_000_000)
        }
        val consumed = timings.measure(PAGE_INPUT) { page.touch(event, batch.takeIf { it.size != 0 }) }
        if (stylusLift || finalUp) {
            if (lassoTrack) {
                lassoTrack = false
                // Immediately clear temporary firmware lasso trail and display the selection box.
                release("lasso-end", submitNow = true)
            } else {
                val committed = count != null && doc.strokeCount == count + 1
                if (committed) androidLifts++
                if (active && (stylusLift || (finalUp && !contact))) {
                    if (committed) {
                        liftedAt = SystemClock.uptimeMillis()
                        scheduleIdleHandoff()
                    } else if (stylusLift) {
                        release("lift-not-committed") // Remove firmware-only ink the page refused.
                    }
                }
            }
        }
        if (contact && !lassoTrack && !sheet.page.hasPenContact) release("page-canceled")
        if (finalUp || action == MotionEvent.ACTION_CANCEL) {
            stream = -1L
            scene?.schedulePreparation()
        }
        return consumed
    }

    private fun start(e: MotionEvent, pointerIndex: Int, brush: Brush) {
        val width = brush.width
        val pen = edge ?: return
        val host = checkNotNull(scene)
        if (Build.VERSION.SDK_INT < 30) sheet.requestUnbufferedDispatch(e)
        id = e.getPointerId(pointerIndex)
        if (!active) {
            current.copyInto(origin)
            active = true // Own cleanup even if START partially succeeds.
            sessionBrush = brush
            starts++
            if (!request("start") { pen.start(host, width, brush.argb, brush.style) }) { release("start-error"); return }
            lastNativeBrush = brush.style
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
        checkNotNull(sessionBrush).style.pressure(input)

    private fun sendBatch(lift: Boolean, start: Int = 0, skipStationary: Boolean = lift) {
        val pen = edge ?: return
        val host = checkNotNull(scene)
        if (!request("quadTo") {
            for (i in start until batch.size) {
                val x = batch.x(i)
                val y = batch.y(i)
                // Skip stationary terminal or unrelated-pointer points in firmware; keep in document.
                if (skipStationary && i == batch.size - 1 && x == lastSentX && y == lastSentY) continue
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
        lassoTrack = false
        if (!active) return
        val pen = checkNotNull(edge)
        val interruptedTrack = contact || why == "lift-not-committed" || why == "shape-recognized" || why == "lasso-end"
        // Normal idle handoffs repair only the committed stroke region; layout changes and
        // interrupted tracks still use the whole-sheet recovery path.
        preferRegionalRepaint = !interruptedTrack && why == "idle"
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
            val skipRepaint = why == "handoff-for-nav" || why == "manual-refresh"
            repaintAfterPost = !skipRepaint
            if (interruptedTrack) {
                sceneChanged()
                if (submitNow) scene?.submitPending()
            } else {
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
        " fallbackTips=$fallbackTips nativeBrush=${lastNativeBrush ?: "none"}" +
        " androidLifts=$androidLifts finalOwner=android panel=unverified" +
        (scene?.retained?.let {
            " retainedReady=${scene.retainedReady} retainedSteps=${it.steps} retainedBuilds=${it.builds}" +
                " retainedLifts=${it.promotions} unchangedLifts=${it.unchangedLifts}"
        } ?: "")

    private companion object {
        const val TAG = "SketchfieldDirectPen"

        // Keep firmware ownership through normal pauses between strokes. Bounded hover extension
        // avoids tearing down mid-word while the pen is moving to the next mark.
        const val IDLE_HANDOFF_MS = 750L
        const val MAX_HOVER_HOLD_MS = 2_000L
    }
}
