package org.sketchfield.platform.boox

import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Looper
import android.os.SystemClock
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
import kotlin.math.ceil
import kotlin.math.floor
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
import org.sketchfield.v2.tools.HoldSnapMachine
import org.sketchfield.v2.tools.HoldSnapMoveAction
import org.sketchfield.v2.tools.ToolState

/**
 * Clean v2 BOOX TouchHelper adapter driven by explicit state machines:
 * - [RawInkState]: hardware TouchHelper lifecycle, stylus contact, and 2-phase brush switching.
 * - [EpdMode]: mutually exclusive EPD refresh mode (`Normal`, `FastNavigation`, `FastWysiwyg`).
 * - [SyncSchedule]: monotonic deferred sync timer (short delays never truncate longer settle windows).
 * - [RawDraftState] + [HoldSnapMachine]: live hold-to-snap and line rubber-banding shared with `:core`.
 */
class BooxTouchHelperBridge : FastInkBridge {
    private data class NativeBrush(val sdkStyle: Int, val widthPx: Float, val argb: Int)

    private sealed interface RawInkState {
        data object Unavailable : RawInkState
        data object Closed : RawInkState
        sealed interface Open : RawInkState {
            val helper: TouchHelper
            val brush: NativeBrush
        }
        data class OpenReady(
            override val helper: TouchHelper,
            override val brush: NativeBrush,
        ) : Open
        data class DrawingStroke(
            override val helper: TouchHelper,
            override val brush: NativeBrush,
        ) : Open
        data class PausedForBrushSwitch(
            override val helper: TouchHelper,
            override val brush: NativeBrush,
        ) : Open
    }

    private sealed interface EpdMode {
        data object Normal : EpdMode
        data object FastNavigation : EpdMode
        data object FastWysiwyg : EpdMode
    }

    private sealed interface SyncSchedule {
        data object Idle : SyncSchedule
        data class Pending(val dueUptimeMs: Long) : SyncSchedule
    }

    private sealed interface RawDraftState {
        data object Idle : RawDraftState
        class Collecting(
            val camera: Camera,
            val toolState: ToolState,
            val moves: ArrayList<TouchPoint> = ArrayList(256),
            var pointList: List<TouchPoint>? = null,
        ) : RawDraftState
    }

    private data class HostEnv(
        val resumed: Boolean = false,
        val focused: Boolean = true,
        val overlayVisible: Boolean = false,
        val navigating: Boolean = false,
        val forceBypass: Boolean = false,
    ) {
        val allowsRawInk: Boolean
            get() = resumed && focused && !overlayVisible && !navigating && !forceBypass
    }

    private val isBoox = listOf(Build.MANUFACTURER, Build.BRAND).any {
        it.contains("onyx", ignoreCase = true) || it.contains("boox", ignoreCase = true)
    }

    private var host: View? = null
    private var callbacks: FastInkBridge.Callbacks? = null
    @Volatile private var rawInkState: RawInkState = if (isBoox) RawInkState.Closed else RawInkState.Unavailable
    private var epdMode: EpdMode = EpdMode.Normal
    private var syncSchedule: SyncSchedule = SyncSchedule.Idle
    private var env = HostEnv()
    @Volatile private var hasPendingRawInk = false
    @Volatile private var pendingRawWorldBounds: WorldBounds? = null
    private var pressureMax = 4096f
    private val chromeInsets = Rect()
    private val activeLimitRect = Rect()
    private var shapeRecognition = true

    private val draftLock = Any()
    private var rawDraft: RawDraftState = RawDraftState.Idle
    private val holdSnap = HoldSnapMachine()
    private var lastToolState = ToolState()
    private var lastCamera = Camera()
    private var lastDoc: SceneDocument? = null

    private val rawPausedForUi: Boolean
        get() = rawInkState is RawInkState.PausedForBrushSwitch

    private val activeHelper: TouchHelper?
        get() = (rawInkState as? RawInkState.Open)?.helper

    private val deferredSync = Runnable {
        syncSchedule = SyncSchedule.Idle
        trySync()
    }

    private val holdSnapRunnable = Runnable {
        attemptLiveHoldSnap()
    }

    override val available: Boolean get() = isBoox && rawInkState !is RawInkState.Unavailable
    override val rawActive: Boolean
        get() = available &&
            env.allowsRawInk &&
            (rawInkState is RawInkState.OpenReady || rawInkState is RawInkState.DrawingStroke)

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
            rawInkState = RawInkState.Unavailable
        }
    }

    override fun onResumed(resumed: Boolean) {
        env = env.copy(resumed = resumed)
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
        env = env.copy(focused = hasFocus)
        if (!hasFocus) {
            exitFastWysiwyg()
            closeHelper(flush = hasPendingRawInk)
        } else {
            scheduleSync()
        }
    }

    override fun onOverlayVisible(visible: Boolean) {
        env = env.copy(overlayVisible = visible)
        if (visible) {
            exitFastWysiwyg()
            cancelDeferredSync()
            closeHelper(flush = hasPendingRawInk)
        } else {
            // Wait ~240 ms after dismissing an overlay before reopening BOOX raw-drawing mode
            // so SwapBuffers + regional handwritingRepaint + left-rail pulse finish cleanly
            // with an unlocked EPD controller. Stylus ACTION_DOWN flushes immediately.
            scheduleSync(delayMs = 240L)
        }
    }

    override fun onToolStateChanged(state: ToolState, camera: Camera, document: SceneDocument, forceBypass: Boolean) {
        lastToolState = state
        lastCamera = camera
        lastDoc = document
        env = env.copy(forceBypass = forceBypass)
        // Coalesce rapid rail browsing (80 ms) off the click frame so UI taps stay ~7 ms while
        // flushing pending raw ink promptly before the stylus moves back to the canvas.
        scheduleSync(delayMs = 80L)
    }

    override fun setChromeInsets(insets: Rect) {
        if (chromeInsets == insets) return
        chromeInsets.set(insets)
        val v = host ?: return
        val nextLimit = computeLimitRect(v)
        if (activeHelper != null && nextLimit != activeLimitRect) {
            closeHelper(flush = hasPendingRawInk)
            scheduleSync(delayMs = 60L)
        }
    }

    override fun setShapeRecognition(enabled: Boolean) {
        shapeRecognition = enabled
        if (!enabled) cancelHoldSnap()
    }

    override fun onExternalSceneEdit(bounds: WorldBounds?) {
        if (activeHelper != null) {
            closeHelper(flush = false)
            scheduleSync()
        }
        callbacks?.onRequestRepaint(bounds)
    }

    override fun onNavigationChanged(active: Boolean, target: View) {
        env = env.copy(navigating = active)
        if (!available) return
        if (active) {
            exitFastWysiwyg()
            cancelDeferredSync()
            // Flush pending raw strokes into the GPU View BEFORE releasing TouchHelper so
            // freshly drawn strokes NEVER vanish when starting a pan or zoom!
            if (activeHelper != null) closeHelper(flush = hasPendingRawInk)
            if (epdMode !is EpdMode.FastNavigation) {
                epdMode = EpdMode.FastNavigation
                // Official BOOX EpdDeviceManager animation lifecycle (device-tuned BSR/A2).
                runCatching { EpdDeviceManager.enterAnimationUpdate(true) }
            }
        } else if (epdMode is EpdMode.FastNavigation) {
            // Exit animation mode WITHOUT triggering an extra premature clear so ONLY the single
            // post-swap handwritingRepaint settles the final frame (no double-flash on lift).
            // Defer reopening BOOX raw-drawing lock (~240 ms, matching overlay dismiss) so
            // SwapBuffers + handwritingRepaint finish cleanly before ### EBAS 1 locks the EPD.
            exitFastNav(clear = false)
            scheduleSync(delayMs = 240L)
        }
    }

    private fun exitFastNav(clear: Boolean) {
        if (epdMode !is EpdMode.FastNavigation) return
        epdMode = EpdMode.Normal
        runCatching { EpdDeviceManager.exitAnimationUpdate(clear) }
    }

    override fun onNavigationFrame(target: View) {
        // EpdDeviceManager.enterAnimationUpdate(true) already holds transient UpdateMode.ANIMATION_QUALITY
        // across the entire gesture; never call EpdController.invalidate(target, ANIMATION_X) inside
        // onDraw() (which invokes View.invalidate recursively every VSync and clashes with ANIMATION_QUALITY).
    }

    override fun onWysiwygContactChanged(active: Boolean, target: View) {
        if (!available || epdMode is EpdMode.FastNavigation) return
        // Do NOT enter global EpdDeviceManager.enterAnimationUpdate(true) for WYSIWYG tools like
        // Marker: global animation mode washes out Kaleido 3 colors during drag and causes a dark
        // color jump on pen lift. Instead, onWysiwygFramePosted drives tight regional
        // ANIMATION_QUALITY refreshes for Marker/White and ANIMATION_X for full-screen wireframes.
        epdMode = if (active) EpdMode.FastWysiwyg else EpdMode.Normal
    }

    private fun exitFastWysiwyg(target: View? = host) {
        if (epdMode !is EpdMode.FastWysiwyg) return
        epdMode = EpdMode.Normal
        if (target != null) runCatching { EpdDeviceManager.resetUpdateMode(target) }
    }

    override fun onWysiwygFramePosted(host: View, damage: Rect?, activeContact: Boolean, clearGhosting: Boolean) {
        hasPendingRawInk = false
        pendingRawWorldBounds = null
        if (!available || epdMode is EpdMode.FastNavigation) return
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
        if (!available || epdMode is EpdMode.FastNavigation) return
        val r = rect?.let { Rect(it) } ?: Rect(0, 0, host.width, host.height)
        if (r.isEmpty) return
        host.postOnAnimation {
            if (epdMode !is EpdMode.FastNavigation) {
                runCatching { EpdController.handwritingRepaint(host, r) }
            }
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
        env = env.copy(forceBypass = forceBypass)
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

        val open = rawInkState as? RawInkState.Open
        if (hasStylus && open != null && canOwnRaw(state, document)) {
            val isEraserTip = event.getToolType(idx) == MotionEvent.TOOL_TYPE_ERASER ||
                (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
            if (action == MotionEvent.ACTION_DOWN && isEraserTip) {
                closeHelper(flush = hasPendingRawInk)
                return false
            }
            when (action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    rawInkState = RawInkState.DrawingStroke(open.helper, open.brush)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                    if (rawInkState is RawInkState.DrawingStroke) {
                        rawInkState = RawInkState.OpenReady(open.helper, open.brush)
                    }
                }
            }
            open.helper.onTouchEvent(event)
            return true
        }

        if (!hasStylus && event.pointerCount >= 2 && activeHelper != null) {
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
        val now = SystemClock.uptimeMillis()
        val requestedDue = now + delayMs
        // Never let a shorter delay (e.g., 80 ms brush browse) truncate a longer E Ink settle
        // window (e.g., 240 ms post-overlay settle).
        val existing = syncSchedule
        if (existing is SyncSchedule.Pending && existing.dueUptimeMs >= requestedDue) {
            return
        }
        if (existing is SyncSchedule.Pending) {
            v.removeCallbacks(deferredSync)
        }
        syncSchedule = SyncSchedule.Pending(requestedDue)
        if (delayMs > 0L) v.postDelayed(deferredSync, delayMs) else v.postOnAnimation(deferredSync)
    }

    private fun cancelDeferredSync() {
        if (syncSchedule is SyncSchedule.Pending) {
            host?.removeCallbacks(deferredSync)
            syncSchedule = SyncSchedule.Idle
        }
    }

    private fun canOwnRaw(state: ToolState, doc: SceneDocument?): Boolean {
        val v = host ?: return false
        return available && env.allowsRawInk && doc != null &&
            v.isAttachedToWindow && v.isLaidOut && v.width > 0 && v.height > 0 &&
            !state.eraserMode && state.paperTone == PaperTone.WHITE &&
            state.brush.supportsHardwareRawInk(state.color) && doc.topLayerIsActiveOpaque
    }

    private fun desiredBrush(state: ToolState): NativeBrush {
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
        if (!canOwnRaw(lastToolState, doc)) {
            if (activeHelper != null) closeHelper(flush = hasPendingRawInk)
            return
        }
        val desired = desiredBrush(lastToolState)
        when (val current = rawInkState) {
            is RawInkState.Unavailable -> return
            is RawInkState.Closed -> openHelper(checkNotNull(host), desired)
            is RawInkState.DrawingStroke -> {
                if (current.brush != desired) {
                    closeHelper(flush = hasPendingRawInk)
                    openHelper(checkNotNull(host), desired)
                }
            }
            is RawInkState.OpenReady -> {
                if (current.brush == desired) return
                val updated = runCatching {
                    val h = current.helper
                    if (hasPendingRawInk) {
                        // Phase 1: pause raw drawing so HWEpdcManager latches the new color/style
                        // cleanly AND flush the pending raw stroke to the GPU View before BOOX's
                        // raw overlay clears. Keep PEN_PAUSE open for ~160 ms so the flushed
                        // stroke & rail highlight finish painting.
                        h.setRawDrawingEnabled(false)
                        flushPendingRawInk()
                        h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.widthPx).setStrokeColor(desired.argb)
                        if (immediateResume) {
                            h.setRawDrawingEnabled(true)
                            rawInkState = RawInkState.OpenReady(h, desired)
                        } else {
                            rawInkState = RawInkState.PausedForBrushSwitch(h, desired)
                            scheduleSync(delayMs = 160L)
                        }
                    } else {
                        // No pending raw ink on screen: update in-place without inserting a
                        // 25 ms EPD VSYNC barrier during rapid rail browsing.
                        h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.widthPx).setStrokeColor(desired.argb)
                        rawInkState = RawInkState.OpenReady(h, desired)
                    }
                }
                if (updated.isFailure) {
                    closeHelper(flush = hasPendingRawInk)
                    openHelper(checkNotNull(host), desired)
                }
            }
            is RawInkState.PausedForBrushSwitch -> {
                val resumedOk = runCatching {
                    val h = current.helper
                    if (current.brush != desired) {
                        flushPendingRawInk()
                        h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.widthPx).setStrokeColor(desired.argb)
                        rawInkState = RawInkState.PausedForBrushSwitch(h, desired)
                        if (!immediateResume) {
                            scheduleSync(delayMs = 160L)
                            return
                        }
                    }
                    // Phase 2 (or immediate stylus touch): resume hardware raw drawing with the
                    // newly latched brush & color.
                    h.setRawDrawingEnabled(true)
                    rawInkState = RawInkState.OpenReady(h, desired)
                }
                if (resumedOk.isFailure) {
                    closeHelper(flush = hasPendingRawInk)
                    openHelper(checkNotNull(host), desired)
                }
            }
        }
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
        synchronized(draftLock) { holdSnap.reset() }
    }

    private fun rescheduleHoldSnap() {
        val v = host ?: return
        v.removeCallbacks(holdSnapRunnable)
        val canSnap = synchronized(draftLock) {
            shapeRecognition && rawInkState is RawInkState.DrawingStroke && !holdSnap.isSnapped
        }
        if (canSnap) {
            v.postDelayed(holdSnapRunnable, HoldSnapMachine.HOLD_TIMEOUT_MS)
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
        if (!shapeRecognition || rawInkState !is RawInkState.DrawingStroke) return
        val snapshot: List<TouchPoint>
        val cam: Camera
        val st: ToolState
        synchronized(draftLock) {
            if (holdSnap.isSnapped) return
            val collecting = rawDraft as? RawDraftState.Collecting ?: return
            if (collecting.moves.size < 5) return
            cam = collecting.camera
            st = collecting.toolState
            snapshot = ArrayList(collecting.moves)
        }
        val packed = convertPoints(snapshot, cam, st) ?: return
        val snapped = synchronized(draftLock) {
            if (rawInkState !is RawInkState.DrawingStroke) return
            holdSnap.onHoldTimeout(packed, cam.scale)
        } ?: return
        // Clear BOOX's wobbly hardware raw-ink overlay immediately while keeping Wacom input active
        // so the crisp snapped shape renders LIVE on screen before the user even lifts the pen!
        activeHelper?.let { h -> runCatching { h.setRawDrawingRenderEnabled(false) } }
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
                val shouldSchedule = synchronized(draftLock) {
                    val collecting = RawDraftState.Collecting(lastCamera.copy(), lastToolState)
                    rawDraft = collecting
                    if (pt != null) {
                        collecting.moves.add(TouchPoint(pt.x, pt.y, pt.pressure, pt.size, pt.timestamp))
                        holdSnap.start(pt.x, pt.y, shapeRecognition)
                    } else {
                        holdSnap.startUnanchored(shapeRecognition)
                    }
                }
                if (shouldSchedule) v.post { rescheduleHoldSnap() }
            }

            override fun onRawDrawingTouchPointMoveReceived(pt: TouchPoint?) {
                if (pt == null) return
                var updateLine: Triple<ToolState, Float, PackedSamples>? = null
                var movedPastHold = false
                synchronized(draftLock) {
                    val collecting = rawDraft as? RawDraftState.Collecting ?: return
                    if (!holdSnap.isSnapped) {
                        collecting.moves.add(TouchPoint(pt.x, pt.y, pt.pressure, pt.size, pt.timestamp))
                    }
                    when (val act = holdSnap.onMove(pt.x, pt.y, shapeRecognition) {
                        val wx = collecting.camera.worldX(pt.x.toDouble(), pt.y.toDouble())
                        val wy = collecting.camera.worldY(pt.x.toDouble(), pt.y.toDouble())
                        if (wx.isFinite() && wy.isFinite()) InputPoint(wx, wy, pt.timestamp, 0.5f, 0f) else null
                    }) {
                        HoldSnapMoveAction.None -> Unit
                        HoldSnapMoveAction.RescheduleTimer -> movedPastHold = true
                        is HoldSnapMoveAction.UpdateRubberbandLine -> {
                            val wScale = ProductBrush.worldScaleForZoom(collecting.toolState.widthScale, collecting.camera.scale)
                            updateLine = Triple(collecting.toolState, wScale, act.samples)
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
                        val collecting = rawDraft as? RawDraftState.Collecting ?: return
                        collecting.pointList = pts.map { TouchPoint(it.x, it.y, it.pressure, it.size, it.timestamp) }
                    }
                }
            }

            override fun onEndRawDrawing(outside: Boolean, pt: TouchPoint?) {
                val cur = rawInkState
                if (cur is RawInkState.DrawingStroke) {
                    rawInkState = RawInkState.OpenReady(cur.helper, cur.brush)
                }
                v.post { host?.removeCallbacks(holdSnapRunnable) }
                val cam: Camera
                val st: ToolState
                val raw: ArrayList<TouchPoint>
                val snappedLive: PackedSamples?
                synchronized(draftLock) {
                    val collecting = rawDraft as? RawDraftState.Collecting ?: return
                    rawDraft = RawDraftState.Idle
                    cam = collecting.camera
                    st = collecting.toolState
                    snappedLive = holdSnap.consumeOnLift()
                    raw = ArrayList<TouchPoint>()
                    raw.addAll(collecting.pointList ?: collecting.moves)
                    if (pt != null && (raw.isEmpty() || raw.last().x != pt.x || raw.last().y != pt.y)) {
                        raw.add(TouchPoint(pt.x, pt.y, pt.pressure, pt.size, pt.timestamp))
                    }
                }
                commitCollectedRawStroke(v, cam, st, raw, snappedLive)
            }

            override fun onPenUpRefresh(refreshRect: RectF?) = Unit
            override fun onBeginRawErasing(flag: Boolean, pt: TouchPoint?) = Unit
            override fun onRawErasingTouchPointMoveReceived(pt: TouchPoint?) = Unit
            override fun onRawErasingTouchPointListReceived(list: TouchPointList?) = Unit
            override fun onEndRawErasing(outside: Boolean, pt: TouchPoint?) = Unit
        }

        try {
            val h = TouchHelper.create(v, TouchHelper.FEATURE_ALL_TOUCH_RENDER, cb, false)
            h.setStrokeWidth(brush.widthPx)
            h.enableFingerTouch(false)
            h.onlyEnableFingerTouch(false)
            h.setStrokeColor(brush.argb).setLimitRect(limit, emptyList()).openRawDrawing()
            h.setStrokeStyle(brush.sdkStyle).setStrokeWidth(brush.widthPx).setStrokeColor(brush.argb)
            @Suppress("DEPRECATION")
            h.setPenUpRefreshEnabled(false)
            h.setRawDrawingRenderEnabled(false)
            h.setRawDrawingEnabled(true)
            rawInkState = RawInkState.OpenReady(h, brush)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to open TouchHelper; falling back", e)
            closeHelper(flush = false)
            rawInkState = RawInkState.Unavailable
        }
    }

    private fun commitCollectedRawStroke(
        v: View,
        cam: Camera,
        st: ToolState,
        raw: List<TouchPoint>,
        snappedLive: PackedSamples?,
    ) {
        val worldScale = ProductBrush.worldScaleForZoom(st.widthScale, cam.scale)
        if (snappedLive != null) {
            runOnUiThread(v) {
                callbacks?.onRawLiveShapeSnapped(st.brush, st.color, worldScale, null)
                callbacks?.onRawStrokeCommitted(st.brush, st.color, worldScale, snappedLive, alreadySnappedLive = true)
                activeHelper?.let { h -> if (!rawPausedForUi) runCatching { h.setRawDrawingRenderEnabled(true) } }
            }
            return
        }
        if (raw.isEmpty()) return

        val base = convertPoints(raw, cam, st) ?: return
        val packed = if (st.smoothing > 0.01f && base.size >= 4) base.smoothed(st.smoothing) else base
        val bounds = WorldBounds.ofPoints(packed, st.brush.maxRadius(worldScale))
        hasPendingRawInk = true
        pendingRawWorldBounds = pendingRawWorldBounds?.union(bounds) ?: bounds
        // Always commit to SceneDocument and notify UI chrome (e.g. undoBtn.isEnabled) on the
        // Android main thread so fresh canvases never hit CalledFromWrongThreadException.
        runOnUiThread(v) {
            callbacks?.onRawStrokeCommitted(st.brush, st.color, worldScale, packed, alreadySnappedLive = false)
        }
    }

    private fun runOnUiThread(v: View, action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else v.post(action)
    }

    private fun projectPendingRect(v: View, bounds: WorldBounds): Rect? {
        val cam = lastCamera
        val x0 = cam.screenX(bounds.left, bounds.top); val y0 = cam.screenY(bounds.left, bounds.top)
        val x1 = cam.screenX(bounds.right, bounds.top); val y1 = cam.screenY(bounds.right, bounds.top)
        val x2 = cam.screenX(bounds.left, bounds.bottom); val y2 = cam.screenY(bounds.left, bounds.bottom)
        val x3 = cam.screenX(bounds.right, bounds.bottom); val y3 = cam.screenY(bounds.right, bounds.bottom)
        val pad = 16f
        val r = Rect(
            floor(minOf(x0, x1, x2, x3) - pad).toInt(),
            floor(minOf(y0, y1, y2, y3) - pad).toInt(),
            ceil(maxOf(x0, x1, x2, x3) + pad).toInt(),
            ceil(maxOf(y0, y1, y2, y3) + pad).toInt(),
        )
        return if (r.intersect(0, 0, v.width, v.height) && !r.isEmpty) r else null
    }

    private fun flushPendingRawInk() {
        if (!hasPendingRawInk) return
        val bounds = pendingRawWorldBounds
        hasPendingRawInk = false
        pendingRawWorldBounds = null
        callbacks?.onRequestRepaint(bounds)
        val v = host ?: return
        // Ensure BOOX EPD displays the newly committed Android strokes once raw overlay clears.
        val region = bounds?.let { projectPendingRect(v, it) }
        settleRegion(v, region)
    }

    private fun closeHelper(flush: Boolean) {
        cancelHoldSnap()
        val open = rawInkState as? RawInkState.Open ?: return
        rawInkState = RawInkState.Closed
        activeLimitRect.setEmpty()

        // If a stylus stroke just finished on the hardware thread and closeHelper runs before
        // onEndRawDrawing delivers, drain and commit the collected points so nothing is lost.
        var stranded: Triple<Camera, ToolState, List<TouchPoint>>? = null
        var strandedSnap: PackedSamples? = null
        synchronized(draftLock) {
            val collecting = rawDraft as? RawDraftState.Collecting
            rawDraft = RawDraftState.Idle
            strandedSnap = holdSnap.consumeOnLift()
            if (collecting != null) {
                val pts = ArrayList<TouchPoint>()
                pts.addAll(collecting.pointList ?: collecting.moves)
                if (pts.isNotEmpty() || strandedSnap != null) {
                    stranded = Triple(collecting.camera, collecting.toolState, pts)
                }
            }
        }
        val v = host
        if (stranded != null && v != null) {
            val (cam, st, pts) = stranded!!
            commitCollectedRawStroke(v, cam, st, pts, strandedSnap)
        }

        runCatching { open.helper.setRawDrawingEnabled(false) }
        runCatching { open.helper.closeRawDrawing() }
        if (flush || stranded != null) flushPendingRawInk()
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
    }
}
