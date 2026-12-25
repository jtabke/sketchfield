package org.sketchfield.platform.boox

import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.Log
import android.view.MotionEvent
import android.view.View
import com.onyx.android.sdk.api.device.EpdDeviceManager
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.api.device.epd.UpdateOption
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import com.onyx.android.sdk.rx.RxManager
import kotlin.math.abs
import kotlin.math.hypot
import org.lsposed.hiddenapibypass.HiddenApiBypass
import org.sketchfield.platform.android.FastInkBridge
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PressureFeel
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.ShapeRecognizer
import org.sketchfield.v2.tools.ToolState

/**
 * Clean v2 BOOX TouchHelper adapter:
 * - Zero post-lift repaint flash (`setPenUpRefreshEnabled(false)`, no idle handoff timer).
 * - Deferred non-blocking brush sync + in-place `setStrokeStyle/Width/Color` so tapping brushes
 *   in the UI rail highlights immediately with zero lag.
 * - Crisp post-navigation anti-ghosting settle (`HAND_WRITING_REPAINT_MODE` once after A2 pan/zoom/spin).
 * - Fast regional `ANIMATION_QUALITY` BSR updates for WYSIWYG Copic Marker & White highlights.
 */
class BooxTouchHelperBridge : FastInkBridge {
    private data class NativeBrush(val sdkStyle: Int, val widthPx: Float, val argb: Int)

    private val isBoox = listOf(Build.MANUFACTURER, Build.BRAND).any {
        it.contains("onyx", ignoreCase = true) || it.contains("boox", ignoreCase = true)
    }

    private var host: View? = null
    private var callbacks: FastInkBridge.Callbacks? = null
    private var helper: TouchHelper? = null
    private var activeBrush: NativeBrush? = null
    private var failed = false
    private var resumed = false
    private var focused = true
    private var overlayVisible = false
    private var navigating = false
    private var inFastNav = false
    private var inFastWysiwyg = false
    private var hasPendingRawInk = false
    private var rawContactDown = false
    private var rawPausedForUi = false
    private var forceBypass = false
    private var pressureMax = 4096f
    private var syncQueued = false
    private val chromeInsets = Rect()
    private val activeLimitRect = Rect()
    private var shapeRecognition = true

    private val draftLock = Any()
    private var draftCam: Camera? = null
    private var draftState: ToolState? = null
    private val draftMoves = ArrayList<TouchPoint>(256)
    private var draftList: List<TouchPoint>? = null
    private var holdAnchorX = Float.NaN
    private var holdAnchorY = Float.NaN
    private var liveSnappedShape: PackedSamples? = null
    private var liveSnappedLineStart: InputPoint? = null
    private var lastToolState = ToolState()
    private var lastCamera = Camera()
    private var lastDoc: SceneDocument? = null

    private val deferredSync = Runnable {
        syncQueued = false
        trySync()
    }

    private val holdSnapRunnable = Runnable {
        attemptLiveHoldSnap()
    }

    override val available: Boolean get() = isBoox && !failed
    override val rawActive: Boolean get() = available && helper != null && !navigating && !overlayVisible

    override fun bind(host: View, callbacks: FastInkBridge.Callbacks) {
        this.host = host
        this.callbacks = callbacks
        if (!isBoox) return
        try {
            HiddenApiBypass.addHiddenApiExemptions("")
            RxManager.Builder.initAppContext(host.context.applicationContext)
            pressureMax = EpdController.getMaxTouchPressure().takeIf { it.isFinite() && it > 0f } ?: 4096f
            // Prevent jarring full-screen GC flashes when popovers, IME, or export sheets open.
            runCatching { EpdController.useGCForNewSurface(false) }
        } catch (e: Throwable) {
            Log.w(TAG, "BOOX init unavailable; using portable path", e)
            failed = true
        }
    }

    override fun onResumed(resumed: Boolean) {
        this.resumed = resumed
        if (!resumed) {
            exitFastWysiwyg()
            exitFastNav(clear = false)
            closeHelper(flush = hasPendingRawInk)
            // Always restore BOOX app-scope EPD state on pause so we never leak into other apps.
            if (available) runCatching { EpdController.clearAppScopeUpdate(false) }
        } else {
            // Official BOOX app-scope BSR balanced-fast mode so UI chrome, popovers, and sliders
            // feel as snappy as BOOX Notes instead of defaulting to ~300 ms Regal.
            if (available) runCatching { EpdController.setAppScopeRefreshMode(UpdateOption.FAST_QUALITY) }
            scheduleSync()
        }
    }

    override fun onWindowFocus(hasFocus: Boolean) {
        this.focused = hasFocus
        if (!hasFocus) {
            exitFastWysiwyg()
            closeHelper(flush = hasPendingRawInk)
        } else scheduleSync()
    }

    override fun onOverlayVisible(visible: Boolean) {
        this.overlayVisible = visible
        if (visible) {
            exitFastWysiwyg()
            cancelDeferredSync()
            closeHelper(flush = hasPendingRawInk)
        } else {
            // Wait ~240 ms after dismissing an overlay before reopening BOOX raw-drawing mode
            // (### EBAS 1) so SwapBuffers + regional handwritingRepaint + left-rail pulse finish
            // cleanly with an unlocked EPD controller. Stylus ACTION_DOWN flushes immediately.
            scheduleSync(delayMs = 240L)
        }
    }

    override fun onToolStateChanged(state: ToolState, camera: Camera, document: SceneDocument, forceBypass: Boolean) {
        lastToolState = state
        lastCamera = camera
        lastDoc = document
        this.forceBypass = forceBypass
        // Coalesce rapid rail browsing (80 ms) off the click frame so UI taps stay ~7 ms while
        // flushing pending raw ink promptly before the stylus moves back to the canvas.
        scheduleSync(delayMs = 80L)
    }

    override fun setChromeInsets(insets: Rect) {
        if (chromeInsets == insets) return
        chromeInsets.set(insets)
        val v = host ?: return
        val nextLimit = computeLimitRect(v)
        if (helper != null && nextLimit != activeLimitRect) {
            closeHelper(flush = hasPendingRawInk)
            scheduleSync(delayMs = 60L)
        }
    }

    override fun setShapeRecognition(enabled: Boolean) {
        shapeRecognition = enabled
        if (!enabled) cancelHoldSnap()
    }

    override fun onExternalSceneEdit(bounds: WorldBounds?) {
        if (helper != null) {
            closeHelper(flush = false)
            scheduleSync()
        }
        callbacks?.onRequestRepaint(bounds)
    }

    override fun onNavigationChanged(active: Boolean, target: View) {
        navigating = active
        if (!available) return
        if (active) {
            exitFastWysiwyg()
            cancelDeferredSync()
            // Flush pending raw strokes into the GPU View BEFORE releasing TouchHelper so
            // freshly drawn strokes NEVER vanish when starting a pan or zoom!
            if (helper != null) closeHelper(flush = hasPendingRawInk)
            if (!inFastNav) {
                inFastNav = true
                // Official BOOX EpdDeviceManager animation lifecycle (device-tuned BSR/A2).
                runCatching { EpdDeviceManager.enterAnimationUpdate(true) }
            }
        } else if (inFastNav) {
            // Exit animation mode WITHOUT triggering an extra premature clear so ONLY the single
            // post-swap handwritingRepaint settles the final frame (no double-flash on lift).
            exitFastNav(clear = false)
            scheduleSync()
        }
    }

    private fun exitFastNav(clear: Boolean) {
        if (!inFastNav) return
        inFastNav = false
        runCatching { EpdDeviceManager.exitAnimationUpdate(clear) }
    }

    override fun onNavigationFrame(target: View) {
        if (inFastNav && available) {
            runCatching { EpdController.invalidate(target, UpdateMode.ANIMATION_X) }
        }
    }

    override fun onWysiwygContactChanged(active: Boolean, target: View) {
        if (!available || inFastNav) return
        // Do NOT enter global EpdDeviceManager.enterAnimationUpdate(true) for WYSIWYG tools like
        // Marker: global animation mode washes out Kaleido 3 colors during drag and causes a dark
        // color jump on pen lift. Instead, onWysiwygFramePosted drives tight regional
        // ANIMATION_QUALITY refreshes for Marker/White and ANIMATION_X for full-screen wireframes.
        inFastWysiwyg = active
    }

    private fun exitFastWysiwyg(target: View? = host) {
        if (!inFastWysiwyg) return
        inFastWysiwyg = false
        if (target != null) runCatching { EpdDeviceManager.resetUpdateMode(target) }
    }

    override fun onWysiwygFramePosted(host: View, damage: Rect?, activeContact: Boolean, clearGhosting: Boolean) {
        hasPendingRawInk = false
        if (!available || inFastNav) return
        if (clearGhosting) {
            // Post AFTER HWUI SwapBuffers so BOOX's official handwritingRepaint clears all
            // residual animation ghosting on the freshly swapped GPU frame.
            host.postOnAnimation {
                runCatching {
                    EpdController.handwritingRepaint(host, Rect(0, 0, host.width, host.height))
                }
            }
            return
        }
        if (damage == null || damage.isEmpty) {
            // Full-viewport interactive wireframe guides (Shape, Lasso, Ruler, Symmetry, Selection)
            // use fast ANIMATION_X during active drag, then settle cleanly via clearGhosting.
            if (activeContact) {
                runCatching { EpdController.invalidate(host, UpdateMode.ANIMATION_X) }
            }
            return
        }
        val r = Rect(damage)
        if (activeContact) {
            // Paced ~30 Hz regional ANIMATION_QUALITY BSR update while actively dragging Marker /
            // White so Kaleido 3 color saturation matches the settled stroke with zero dark jump.
            runCatching {
                EpdController.refreshScreenRegion(host, r.left, r.top, r.right, r.bottom, UpdateMode.ANIMATION_QUALITY)
            }
        } else {
            // Post AFTER SwapBuffers so the final committed stroke settles cleanly in its region.
            host.postOnAnimation {
                runCatching { EpdController.handwritingRepaint(host, r) }
            }
        }
    }

    override fun settleRegion(host: View, rect: Rect?) {
        if (!available) return
        val r = rect?.let { Rect(it) } ?: Rect(0, 0, host.width, host.height)
        if (r.isEmpty) return
        host.postOnAnimation {
            runCatching { EpdController.handwritingRepaint(host, r) }
        }
    }

    override fun configureFastUiChrome(view: View) {
        if (!available) return
        // Switch chrome bars (left rail, top bar, selection pill, overlays) off slow ~300 ms Regal
        // onto fast crisp BSR ANIMATION_QUALITY (~45 ms) so every button tap responds immediately.
        runCatching { EpdController.setViewDefaultUpdateMode(view, UpdateMode.ANIMATION_QUALITY) }
    }

    override fun pulseUiView(view: View) {
        if (!available) return
        // Trigger EPD refresh AFTER Android draws the new state without queuing a second redundant
        // RenderThread SwapBuffers frame or blocking Choreographer with synchronous TouchHelper IPC.
        view.postOnAnimation {
            runCatching { EpdController.invalidate(view, UpdateMode.ANIMATION_QUALITY) }
        }
    }

    override fun fullRefresh(host: View) {
        if (!available) {
            host.invalidate()
            return
        }
        closeHelper(flush = false)
        callbacks?.onRequestRepaint(null)
        runCatching { EpdController.applyGCOnce() }
        runCatching { EpdController.invalidate(host, UpdateMode.GC) }
        scheduleSync()
    }

    override fun dispatchTouch(
        event: MotionEvent,
        state: ToolState,
        camera: Camera,
        document: SceneDocument,
        forceBypass: Boolean,
    ): Boolean {
        lastToolState = state
        lastCamera = camera
        lastDoc = document
        this.forceBypass = forceBypass
        if (!available) return false

        val action = event.actionMasked
        val idx = event.actionIndex
        fun isStylus(i: Int) = event.getToolType(i) == MotionEvent.TOOL_TYPE_STYLUS ||
            event.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER
        val hasStylus = (0 until event.pointerCount).any(::isStylus)

        if (action == MotionEvent.ACTION_DOWN && hasStylus) {
            cancelDeferredSync()
            trySync(immediateResume = true)
        }

        val h = helper
        if (hasStylus && h != null && canOwnRaw(state, document, forceBypass)) {
            val isEraserTip = event.getToolType(idx) == MotionEvent.TOOL_TYPE_ERASER ||
                (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
            if (action == MotionEvent.ACTION_DOWN && isEraserTip) {
                closeHelper(flush = hasPendingRawInk)
                return false
            }
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) rawContactDown = true
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_CANCEL) {
                rawContactDown = false
            }
            h.onTouchEvent(event)
            return true
        }

        if (!hasStylus && event.pointerCount >= 2 && helper != null) {
            // Flush pending raw ink immediately when two fingers touch down so strokes never vanish!
            closeHelper(flush = hasPendingRawInk)
        }
        return false
    }

    override fun release() {
        exitFastWysiwyg()
        exitFastNav(clear = false)
        if (available) runCatching { EpdController.clearAppScopeUpdate(false) }
        cancelDeferredSync()
        closeHelper(flush = false)
        host = null
        callbacks = null
    }

    private fun scheduleSync(delayMs: Long = 0L) {
        val v = host ?: return
        if (syncQueued) {
            v.removeCallbacks(deferredSync)
        }
        syncQueued = true
        if (delayMs > 0L) v.postDelayed(deferredSync, delayMs) else v.postOnAnimation(deferredSync)
    }

    private fun cancelDeferredSync() {
        if (syncQueued) {
            host?.removeCallbacks(deferredSync)
            syncQueued = false
        }
    }

    private fun canOwnRaw(state: ToolState, doc: SceneDocument?, bypass: Boolean): Boolean {
        val v = host ?: return false
        return available && resumed && focused && !overlayVisible && !navigating && !bypass && doc != null &&
            v.isAttachedToWindow && v.isLaidOut && v.width > 0 && v.height > 0 &&
            !state.eraserMode && state.paperTone == PaperTone.WHITE &&
            state.brush.supportsHardwareRawInk(state.color) && doc.topLayerIsActiveOpaque
    }

    private fun desiredBrush(state: ToolState, camera: Camera): NativeBrush {
        val curveScale = when (state.pressureFeel) {
            PressureFeel.SOFT -> 1.15f
            PressureFeel.BALANCED -> 1.00f
            PressureFeel.FIRM -> 0.84f
        }
        val profile = state.brush.profile
        val handComp = if (state.brush.pressureSensitive) state.stylusProfile.booxHandCompensation() else 1f
        val sdkStyle = when (state.brush) {
            ProductBrush.FINELINER -> TouchHelper.STROKE_STYLE_PENCIL
            ProductBrush.MARKER -> TouchHelper.STROKE_STYLE_MARKER
            else -> TouchHelper.STROKE_STYLE_FOUNTAIN
        }
        val mult = if (state.brush.pressureSensitive) profile.booxLiveWidthMult * curveScale * handComp else profile.booxLiveWidthMult
        // Constant screen-space brush width regardless of zoom: zooming in draws fine detail
        // (stored with worldScale = widthScale / camera.scale) while the nib stays true to the slider.
        val scaledMinPx = (profile.booxLiveMinPx * state.widthScale.coerceAtMost(1.0f)).coerceAtLeast(2.6f)
        val minLivePx = if (state.brush.pressureSensitive) scaledMinPx else 1.2f
        val w = (profile.maxWidth * state.widthScale * mult).coerceAtLeast(minLivePx)
        val argb = if (profile.booxLiveTintWhite > 0f) blendWhite(state.color.argb, profile.booxLiveTintWhite) else state.color.argb
        return NativeBrush(sdkStyle, w, argb)
    }

    private fun trySync(immediateResume: Boolean = false) {
        val doc = lastDoc
        if (!canOwnRaw(lastToolState, doc, forceBypass)) {
            if (helper != null) closeHelper(flush = hasPendingRawInk)
            return
        }
        val desired = desiredBrush(lastToolState, lastCamera)
        val h = helper
        if (h != null) {
            if (activeBrush == desired && !rawPausedForUi) return
            if (!rawContactDown) {
                runCatching {
                    val brushChanged = activeBrush != desired
                    if (brushChanged) {
                        if (hasPendingRawInk) {
                            // After drawing a stroke, pause raw drawing so HWEpdcManager latches
                            // the new color/style cleanly AND flush the pending raw stroke to the
                            // GPU View before BOOX's raw overlay clears. Keep PEN_PAUSE open for
                            // ~160 ms so the flushed stroke & rail highlight finish painting.
                            if (!rawPausedForUi) {
                                rawPausedForUi = true
                                h.setRawDrawingEnabled(false)
                            }
                            flushPendingRawInk()
                            h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.widthPx).setStrokeColor(desired.argb)
                            activeBrush = desired
                            if (!immediateResume) {
                                scheduleSync(delayMs = 160L)
                                return
                            }
                        } else {
                            // No pending raw ink on screen: update in-place without inserting a
                            // 25 ms EPD VSYNC barrier during rapid rail browsing.
                            h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.widthPx).setStrokeColor(desired.argb)
                            activeBrush = desired
                            if (!rawPausedForUi) return
                        }
                    }
                    // Phase 2 (or immediate stylus touch): resume hardware raw drawing with the
                    // newly latched brush & color.
                    if (rawPausedForUi) {
                        h.setRawDrawingEnabled(true)
                        rawPausedForUi = false
                    }
                    return
                }
            }
            closeHelper(flush = hasPendingRawInk)
        }
        openHelper(checkNotNull(host), desired)
    }

    private fun computeLimitRect(v: View): Rect {
        val r = Rect(
            chromeInsets.left.coerceAtLeast(0),
            chromeInsets.top.coerceAtLeast(0),
            (v.width - chromeInsets.right).coerceAtLeast(0),
            (v.height - chromeInsets.bottom).coerceAtLeast(0),
        )
        if (!r.intersect(0, 0, v.width, v.height)) r.setEmpty()
        return r
    }

    private fun cancelHoldSnap() {
        host?.removeCallbacks(holdSnapRunnable)
        holdAnchorX = Float.NaN
        holdAnchorY = Float.NaN
    }

    private fun rescheduleHoldSnap() {
        val v = host ?: return
        v.removeCallbacks(holdSnapRunnable)
        if (shapeRecognition && rawContactDown && liveSnappedShape == null) {
            v.postDelayed(holdSnapRunnable, LIVE_HOLD_SNAP_MS)
        }
    }

    private fun convertPoints(raw: List<TouchPoint>, cam: Camera, st: ToolState): PackedSamples? {
        val pts = ArrayList<InputPoint>(raw.size)
        var lastX = Float.NaN; var lastY = Float.NaN; var lastP = Float.NaN
        for (i in raw.indices) {
            val q = raw[i]
            if (!q.x.isFinite() || !q.y.isFinite()) continue
            val rawNorm = (q.pressure / pressureMax).coerceIn(0f, 1f)
            val isEnd = i == 0 || i == raw.lastIndex
            // Prevent mid-stroke Wacom feather-contact jitter from pinching ribbons to 0.
            val normP = if (!isEnd && rawNorm < 0.012f) 0.012f else rawNorm
            if (!isEnd && lastX.isFinite()) {
                val dx = q.x - lastX; val dy = q.y - lastY
                if (dx * dx + dy * dy < 0.56f && abs(normP - lastP) < 0.015f) continue
            }
            val wx = cam.worldX(q.x.toDouble(), q.y.toDouble())
            val wy = cam.worldY(q.x.toDouble(), q.y.toDouble())
            if (!wx.isFinite() || !wy.isFinite()) continue
            pts.add(InputPoint(wx, wy, q.timestamp, st.pressureFeel.calibrate(normP, st.stylusProfile), tiltRad = 0f))
            lastX = q.x; lastY = q.y; lastP = normP
        }
        return if (pts.isEmpty()) null else PackedSamples.from(pts)
    }

    private fun attemptLiveHoldSnap() {
        if (!shapeRecognition || !rawContactDown || liveSnappedShape != null) return
        val snapshot: List<TouchPoint>
        val cam: Camera
        val st: ToolState
        synchronized(draftLock) {
            cam = draftCam ?: return
            st = draftState ?: return
            if (draftMoves.size < 5) return
            snapshot = ArrayList(draftMoves)
        }
        val packed = convertPoints(snapshot, cam, st) ?: return
        val snapped = ShapeRecognizer.recognizeLiveSnap(packed, cam.scale) ?: return
        synchronized(draftLock) {
            if (!rawContactDown) return
            liveSnappedShape = snapped
            liveSnappedLineStart = if (snapped.size == 2) snapped.point(0) else null
        }
        // Clear BOOX's wobbly hardware raw-ink overlay immediately while keeping Wacom input active
        // so the crisp snapped shape renders LIVE on screen before the user even lifts the pen!
        helper?.let { h -> runCatching { h.setRawDrawingRenderEnabled(false) } }
        flushPendingRawInk()
        val worldScale = ProductBrush.worldScaleForZoom(st.widthScale, cam.scale)
        callbacks?.onRawLiveShapeSnapped(st.brush, st.color, worldScale, snapped)
    }

    private fun openHelper(v: View, brush: NativeBrush) {
        val limit = computeLimitRect(v)
        if (limit.isEmpty) return
        activeLimitRect.set(limit)
        val cb = object : RawInputCallback() {
            override fun onBeginRawDrawing(flag: Boolean, pt: TouchPoint?) {
                synchronized(draftLock) {
                    draftCam = lastCamera.copy()
                    draftState = lastToolState
                    draftMoves.clear()
                    draftList = null
                    liveSnappedShape = null
                    liveSnappedLineStart = null
                    if (pt != null) {
                        draftMoves.add(TouchPoint(pt.x, pt.y, pt.pressure, pt.size, pt.timestamp))
                        holdAnchorX = pt.x; holdAnchorY = pt.y
                    } else {
                        holdAnchorX = Float.NaN; holdAnchorY = Float.NaN
                    }
                }
                v.post { rescheduleHoldSnap() }
            }

            override fun onRawDrawingTouchPointMoveReceived(pt: TouchPoint?) {
                if (pt == null) return
                var updateLine: Triple<ToolState, Float, PackedSamples>? = null
                var movedPastHold = false
                synchronized(draftLock) {
                    val lineStart = liveSnappedLineStart
                    val cam = draftCam
                    val st = draftState
                    if (lineStart != null && cam != null && st != null) {
                        val wx = cam.worldX(pt.x.toDouble(), pt.y.toDouble())
                        val wy = cam.worldY(pt.x.toDouble(), pt.y.toDouble())
                        if (wx.isFinite() && wy.isFinite()) {
                            val updated = PackedSamples.from(listOf(lineStart, InputPoint(wx, wy, pt.timestamp, lineStart.pressure, 0f)))
                            liveSnappedShape = updated
                            updateLine = Triple(st, ProductBrush.worldScaleForZoom(st.widthScale, cam.scale), updated)
                        }
                    } else if (liveSnappedShape == null) {
                        draftMoves.add(TouchPoint(pt.x, pt.y, pt.pressure, pt.size, pt.timestamp))
                        if (!holdAnchorX.isFinite() || hypot((pt.x - holdAnchorX).toDouble(), (pt.y - holdAnchorY).toDouble()) > 16.0) {
                            holdAnchorX = pt.x; holdAnchorY = pt.y
                            movedPastHold = true
                        }
                    }
                }
                if (updateLine != null) {
                    val (st, wScale, shape) = updateLine!!
                    v.post { callbacks?.onRawLiveShapeSnapped(st.brush, st.color, wScale, shape) }
                } else if (movedPastHold) {
                    v.post { rescheduleHoldSnap() }
                }
            }

            override fun onRawDrawingTouchPointListReceived(list: TouchPointList?) {
                list?.points?.takeIf { it.isNotEmpty() }?.let { pts ->
                    synchronized(draftLock) {
                        draftList = pts.map { TouchPoint(it.x, it.y, it.pressure, it.size, it.timestamp) }
                    }
                }
            }

            override fun onEndRawDrawing(outside: Boolean, pt: TouchPoint?) {
                rawContactDown = false
                v.post { cancelHoldSnap() }
                val cam: Camera
                val st: ToolState
                val raw: ArrayList<TouchPoint>
                val snappedLive: PackedSamples?
                synchronized(draftLock) {
                    cam = draftCam ?: return
                    st = draftState ?: return
                    snappedLive = liveSnappedShape
                    liveSnappedShape = null
                    liveSnappedLineStart = null
                    raw = ArrayList<TouchPoint>()
                    raw.addAll(draftList ?: draftMoves)
                    if (pt != null && (raw.isEmpty() || raw.last().x != pt.x || raw.last().y != pt.y)) {
                        raw.add(TouchPoint(pt.x, pt.y, pt.pressure, pt.size, pt.timestamp))
                    }
                    draftCam = null; draftState = null; draftMoves.clear(); draftList = null
                }
                val worldScale = ProductBrush.worldScaleForZoom(st.widthScale, cam.scale)
                if (snappedLive != null) {
                    v.post {
                        callbacks?.onRawLiveShapeSnapped(st.brush, st.color, worldScale, null)
                        callbacks?.onRawStrokeCommitted(st.brush, st.color, worldScale, snappedLive, alreadySnappedLive = true)
                        helper?.let { h -> if (!rawPausedForUi) runCatching { h.setRawDrawingRenderEnabled(true) } }
                    }
                    return
                }
                if (outside || raw.isEmpty()) return

                val base = convertPoints(raw, cam, st) ?: return
                val packed = if (st.smoothing > 0.01f && base.size >= 4) base.smoothed(st.smoothing) else base
                hasPendingRawInk = true
                callbacks?.onRawStrokeCommitted(st.brush, st.color, worldScale, packed, alreadySnappedLive = false)
            }

            override fun onPenUpRefresh(refreshRect: RectF?) = Unit
            override fun onBeginRawErasing(flag: Boolean, pt: TouchPoint?) = Unit
            override fun onRawErasingTouchPointMoveReceived(pt: TouchPoint?) = Unit
            override fun onRawErasingTouchPointListReceived(list: TouchPointList?) = Unit
            override fun onEndRawErasing(outside: Boolean, pt: TouchPoint?) = Unit
        }

        try {
            val h = TouchHelper.create(v, TouchHelper.FEATURE_ALL_TOUCH_RENDER, cb, false)
            helper = h
            h.setStrokeWidth(brush.widthPx)
            h.enableFingerTouch(false)
            h.onlyEnableFingerTouch(false)
            h.setStrokeColor(brush.argb).setLimitRect(limit, emptyList()).openRawDrawing()
            h.setStrokeStyle(brush.sdkStyle).setStrokeWidth(brush.widthPx).setStrokeColor(brush.argb)
            @Suppress("DEPRECATION")
            h.setPenUpRefreshEnabled(false)
            h.setRawDrawingRenderEnabled(false)
            h.setRawDrawingEnabled(true)
            rawPausedForUi = false
            activeBrush = brush
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to open TouchHelper; falling back", e)
            closeHelper(flush = false)
            failed = true
        }
    }

    private fun flushPendingRawInk() {
        if (!hasPendingRawInk) return
        hasPendingRawInk = false
        callbacks?.onRequestRepaint(null)
    }

    private fun closeHelper(flush: Boolean) {
        cancelHoldSnap()
        val h = helper ?: return
        helper = null
        activeBrush = null
        activeLimitRect.setEmpty()
        rawContactDown = false
        rawPausedForUi = false
        synchronized(draftLock) {
            liveSnappedShape = null
            liveSnappedLineStart = null
        }
        runCatching { h.setRawDrawingEnabled(false) }
        runCatching { h.closeRawDrawing() }
        if (flush) flushPendingRawInk()
    }

    private fun blendWhite(argb: Int, amt: Float): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (0xFF shl 24) or
            ((r + ((255 - r) * amt)).toInt().coerceIn(0, 255) shl 16) or
            ((g + ((255 - g) * amt)).toInt().coerceIn(0, 255) shl 8) or
            (b + ((255 - b) * amt)).toInt().coerceIn(0, 255)
    }

    companion object {
        private const val TAG = "SketchfieldV2Boox"
        private const val LIVE_HOLD_SNAP_MS = 380L
    }
}
