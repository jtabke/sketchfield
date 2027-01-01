package org.sketchfield.platform.boox

import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import com.onyx.android.sdk.rx.RxManager
import kotlin.math.abs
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

    private sealed interface SyncSchedule {
        data object Idle : SyncSchedule
        data class Pending(val dueUptimeMs: Long) : SyncSchedule
    }

    private class RawPointBuffer(initialCapacity: Int = 256) {
        var size: Int = 0
            private set
        var xs = FloatArray(initialCapacity)
            private set
        var ys = FloatArray(initialCapacity)
            private set
        var pressures = FloatArray(initialCapacity)
            private set
        var timestamps = LongArray(initialCapacity)
            private set

        fun add(x: Float, y: Float, pressure: Float, timestamp: Long) {
            val idx = size
            if (idx == xs.size) grow(idx + 1)
            xs[idx] = x
            ys[idx] = y
            pressures[idx] = pressure
            timestamps[idx] = timestamp
            size = idx + 1
        }

        fun add(pt: TouchPoint) = add(pt.x, pt.y, pt.pressure, pt.timestamp)

        fun addAll(pts: List<TouchPoint>) {
            val needed = size + pts.size
            if (needed > xs.size) grow(needed)
            var idx = size
            for (i in pts.indices) {
                val pt = pts[i]
                xs[idx] = pt.x
                ys[idx] = pt.y
                pressures[idx] = pt.pressure
                timestamps[idx] = pt.timestamp
                idx++
            }
            size = idx
        }

        fun appendIfDistinctTail(pt: TouchPoint) {
            if (size == 0 || xs[size - 1] != pt.x || ys[size - 1] != pt.y) {
                add(pt)
            }
        }

        fun copy(): RawPointBuffer {
            val out = RawPointBuffer(size.coerceAtLeast(1))
            if (size > 0) {
                xs.copyInto(out.xs, endIndex = size)
                ys.copyInto(out.ys, endIndex = size)
                pressures.copyInto(out.pressures, endIndex = size)
                timestamps.copyInto(out.timestamps, endIndex = size)
                out.size = size
            }
            return out
        }

        fun clear() {
            size = 0
        }

        private fun grow(minCapacity: Int) {
            val newCap = maxOf(minCapacity, xs.size * 2)
            xs = xs.copyOf(newCap)
            ys = ys.copyOf(newCap)
            pressures = pressures.copyOf(newCap)
            timestamps = timestamps.copyOf(newCap)
        }
    }

    private sealed interface RawDraftState {
        data object Idle : RawDraftState
        class Collecting(
            val camera: Camera,
            val toolState: ToolState,
            val moves: RawPointBuffer = RawPointBuffer(256),
            var pointList: RawPointBuffer? = null,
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
    private val epd = BooxEpdController { available }
    private var syncSchedule: SyncSchedule = SyncSchedule.Idle
    private var env = HostEnv()
    @Volatile private var hasPendingRawInk = false
    @Volatile private var pendingRawWorldBounds: WorldBounds? = null
    private var pressureMax = 4096f
    @Volatile private var liveTiltRad = 0f
    private val chromeInsets = Rect()
    private val activeLimitRect = Rect()
    private var shapeRecognition = true

    private val draftLock = Any()
    private var rawDraft: RawDraftState = RawDraftState.Idle
    private val holdSnap = HoldSnapMachine()
    @Volatile private var lastRawMoveUptimeMs = 0L
    @Volatile private var holdSnapScheduled = false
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

    private val idleRawPauseRunnable = Runnable {
        if (rawInkState is RawInkState.OpenReady) {
            pauseHelper(flush = hasPendingRawInk)
        }
    }

    /**
     * Silent dirty-rect micro-settle after pen-up for layered BlendMode.MULTIPLY brushes
     * (Marker 40 ms, Pencil 180 ms): commits ONLY the stroke's tiny bounding box so overlapping
     * strokes immediately build up tone and canvas pans never cause a visual jump. Cancelled
     * instantly on the next stylus ACTION_DOWN so rapid hatching is never interrupted.
     */
    private val microSettleRunnable = Runnable {
        val cur = rawInkState
        if (cur is RawInkState.OpenReady && hasPendingRawInk) {
            runCatching { cur.helper.setRawDrawingRenderEnabled(false) }
            flushPendingRawInk()
            rawInkState = RawInkState.PausedForBrushSwitch(cur.helper, cur.brush)
            scheduleSync(delayMs = 70L)
        }
    }

    private val holdSnapRunnable = object : Runnable {
        override fun run() {
            if (!shapeRecognition || rawInkState !is RawInkState.DrawingStroke) {
                holdSnapScheduled = false
                return
            }
            val remaining = HoldSnapMachine.HOLD_TIMEOUT_MS - (SystemClock.uptimeMillis() - lastRawMoveUptimeMs)
            if (remaining > 0L) {
                val v = host
                val canContinue = v != null && synchronized(draftLock) { !holdSnap.isSnapped }
                if (canContinue) {
                    v!!.postDelayed(this, remaining)
                } else {
                    holdSnapScheduled = false
                }
                return
            }
            holdSnapScheduled = false
            attemptLiveHoldSnap()
        }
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
            // Prevent jarring full-screen GC flashes when popovers, IME, or export sheets open,
            // and keep the GPU canvas View on fast BSR ANIMATION_QUALITY (~6 ms) instead of ~300 ms Regal.
            runCatching { EpdController.useGCForNewSurface(false) }
            runCatching {
                val dev = com.onyx.android.sdk.device.Device.currentDevice()
                val params = (0..7).joinToString(" ") { s -> "$s=${dev.getStrokeParameters(s)?.contentToString()}" }
                Log.i(TAG, "BOOX firmware strokeParameters: $params")
            }
            epd.configureFastUiChrome(host)
        } catch (e: Throwable) {
            Log.w(TAG, "BOOX init unavailable; using portable path", e)
            rawInkState = RawInkState.Unavailable
        }
    }

    override fun onResumed(resumed: Boolean) {
        env = env.copy(resumed = resumed)
        if (!resumed) {
            closeHelper(flush = hasPendingRawInk)
            epd.onAppResumed(false, host)
        } else {
            epd.onAppResumed(true, host)
            scheduleSync()
        }
    }

    override fun onWindowFocus(hasFocus: Boolean) {
        env = env.copy(focused = hasFocus)
        if (!hasFocus) {
            epd.exitFastWysiwyg(host)
            epd.exitFastNav(clear = false, target = host)
            closeHelper(flush = hasPendingRawInk)
        } else {
            scheduleSync()
        }
    }

    override fun onOverlayVisible(visible: Boolean) {
        env = env.copy(overlayVisible = visible)
        if (visible) {
            epd.exitFastWysiwyg(host)
            epd.exitFastNav(clear = false, target = host)
            cancelDeferredSync()
            pauseHelper(flush = hasPendingRawInk)
        } else {
            // Re-enable hardware raw drawing cleanly after overlay dismiss without tearing down
            // TouchHelper; stylus ACTION_DOWN resumes immediately.
            scheduleSync(delayMs = 120L)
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
        val merged = when {
            bounds == null -> null
            pendingRawWorldBounds != null -> pendingRawWorldBounds!!.union(bounds)
            else -> bounds
        }
        hasPendingRawInk = false
        pendingRawWorldBounds = null
        if (activeHelper != null) {
            pauseHelper(flush = false)
            scheduleSync(delayMs = 120L)
        }
        callbacks?.onRequestRepaint(merged)
    }

    override fun onNavigationChanged(active: Boolean, target: View) {
        env = env.copy(navigating = active)
        if (!available) return
        if (active) {
            epd.exitFastWysiwyg(host)
            cancelDeferredSync()
            // Flush pending raw strokes into the GPU View BEFORE pausing TouchHelper so
            // freshly drawn strokes NEVER vanish when starting a pan or zoom!
            if (activeHelper != null) pauseHelper(flush = hasPendingRawInk)
            epd.enterFastNav(target)
        } else if (epd.exitFastNav(clear = false)) {
            // Restore fast BSR ANIMATION_QUALITY on the canvas immediately after exitAnimationUpdate,
            // and re-enable hardware raw drawing cleanly without full TouchHelper teardown.
            epd.configureFastUiChrome(target)
            scheduleSync(delayMs = 120L)
        }
    }

    override fun onNavigationFrame(target: View) {
        // EpdDeviceManager.enterAnimationUpdate(true) already holds transient UpdateMode.ANIMATION_QUALITY
        // across the entire gesture; never call EpdController.invalidate(target, ANIMATION_X) inside
        // onDraw() (which invokes View.invalidate recursively every VSync and clashes with ANIMATION_QUALITY).
    }

    override fun onWysiwygContactChanged(active: Boolean, target: View) {
        epd.onWysiwygContactChanged(active, target)
    }

    override fun onWysiwygFramePosted(host: View, signal: FastInkBridge.FrameSignal) {
        hasPendingRawInk = false
        pendingRawWorldBounds = null
        epd.onFramePosted(host, signal)
    }

    override fun settleRegion(host: View, rect: Rect?) = epd.settleRegion(host, rect)
    override fun configureFastUiChrome(view: View) = epd.configureFastUiChrome(view)
    override fun pulseUiView(view: View) = epd.pulseUiView(view)

    override fun fullRefresh(host: View) {
        if (!available) {
            host.invalidate()
            return
        }
        closeHelper(flush = false)
        callbacks?.onRequestRepaint(null)
        epd.fullRefresh(host)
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

        cancelIdleRawPause()

        val action = event.actionMasked
        val idx = event.actionIndex
        fun isStylus(i: Int) = event.getToolType(i) == MotionEvent.TOOL_TYPE_STYLUS ||
            event.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER
        val hasStylus = (0 until event.pointerCount).any(::isStylus)

        if (action == MotionEvent.ACTION_DOWN && hasStylus) {
            cancelMicroSettle()
            cancelDeferredSync()
            trySync(immediateResume = true)
        }

        val open = rawInkState as? RawInkState.Open
        if (hasStylus && open != null && !rawPausedForUi && canOwnRaw(state, document)) {
            val isEraserTip = event.getToolType(idx) == MotionEvent.TOOL_TYPE_ERASER ||
                (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
            if (action == MotionEvent.ACTION_DOWN && isEraserTip) {
                pauseHelper(flush = hasPendingRawInk)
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
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                val stylusIdx = (0 until event.pointerCount).firstOrNull(::isStylus) ?: idx
                val tilt = event.getAxisValue(MotionEvent.AXIS_TILT, stylusIdx)
                if (tilt.isFinite() && tilt >= 0f) {
                    liveTiltRad = if (action == MotionEvent.ACTION_DOWN) tilt else liveTiltRad * 0.7f + tilt * 0.3f
                }
            }
            open.helper.onTouchEvent(event)
            return true
        }

        if (!hasStylus && event.pointerCount >= 2 && activeHelper != null) {
            // Flush pending raw ink immediately when two fingers touch down so strokes never vanish!
            pauseHelper(flush = hasPendingRawInk)
        }
        return false
    }

    override fun release() {
        epd.release(host)
        cancelIdleRawPause()
        cancelDeferredSync()
        closeHelper(flush = false)
        host = null
        callbacks = null
    }

    private fun scheduleIdleRawPause() {
        val v = host ?: return
        v.removeCallbacks(idleRawPauseRunnable)
        v.postDelayed(idleRawPauseRunnable, IDLE_RAW_PAUSE_MS)
    }

    private fun cancelIdleRawPause() {
        host?.removeCallbacks(idleRawPauseRunnable)
    }

    private fun scheduleMicroSettle(delayMs: Long) {
        val v = host ?: return
        v.removeCallbacks(microSettleRunnable)
        v.postDelayed(microSettleRunnable, delayMs)
    }

    private fun cancelMicroSettle() {
        host?.removeCallbacks(microSettleRunnable)
    }

    private fun scheduleSync(delayMs: Long = 0L) {
        val v = host ?: return
        cancelIdleRawPause()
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
        // Adaptive Pencil routing: fine sizes (<= 0.55x, < 2.5px) use BOOX FOUNTAIN with graphite
        // tint so they draw razor-thin 1-2px at 12ms (bypassing CHARCOAL's minimum stamp floor)
        // and silently micro-settle into exact charcoal tooth 180ms after lift; medium/wide sizes
        // use BOOX CHARCOAL (V1) for 12ms live charcoal texture.
        val finePencil = state.brush == ProductBrush.PENCIL && state.widthScale <= 0.55f
        val sdkStyle = when {
            finePencil -> TouchHelper.STROKE_STYLE_FOUNTAIN
            state.brush == ProductBrush.PENCIL -> TouchHelper.STROKE_STYLE_CHARCOAL
            state.brush == ProductBrush.FINELINER -> TouchHelper.STROKE_STYLE_PENCIL
            state.brush == ProductBrush.CONTOUR -> TouchHelper.STROKE_STYLE_FOUNTAIN
            state.brush == ProductBrush.CHISEL -> TouchHelper.STROKE_STYLE_SQUARE_PEN
            state.brush == ProductBrush.BRUSH -> TouchHelper.STROKE_STYLE_NEO_BRUSH
            else -> TouchHelper.STROKE_STYLE_MARKER
        }
        val baseMult = if (finePencil) 1.15f else profile.booxLiveWidthMult
        val mult = if (state.brush.pressureSensitive) baseMult * curveScale * handComp else baseMult
        // Constant screen-space brush width regardless of zoom: zooming in draws fine detail
        // (stored with worldScale = widthScale / camera.scale) while the nib stays true to the slider.
        val minFloor = if (state.brush == ProductBrush.PENCIL) 0.5f else 1.0f
        val scaledMinPx = (profile.booxLiveMinPx * state.widthScale.coerceAtMost(1.0f)).coerceAtLeast(minFloor)
        val minLivePx = if (state.brush.pressureSensitive) scaledMinPx else 1.2f
        val w = (profile.maxWidth * state.widthScale * mult).coerceAtLeast(minLivePx)
        val tint = if (finePencil) 0.20f else profile.booxLiveTintWhite
        val argb = if (tint > 0f) blendWhite(state.color.argb, tint) else state.color.argb
        return NativeBrush(sdkStyle, w, argb)
    }

    private fun trySync(immediateResume: Boolean = false) {
        cancelIdleRawPause()
        val doc = lastDoc
        if (!canOwnRaw(lastToolState, doc)) {
            if (activeHelper != null) {
                val v = host
                val needsTeardown = !env.resumed || !env.focused || v == null || !v.isAttachedToWindow
                if (needsTeardown) {
                    closeHelper(flush = hasPendingRawInk)
                } else {
                    pauseHelper(flush = hasPendingRawInk)
                }
            }
            return
        }
        val desired = desiredBrush(lastToolState)
        val hostView = host
        if (hostView != null && activeHelper != null && computeLimitRect(hostView) != activeLimitRect) {
            closeHelper(flush = hasPendingRawInk)
            openHelper(hostView, desired)
            return
        }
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
                if (current.brush == desired) {
                    if (!immediateResume) scheduleIdleRawPause()
                    return
                }
                val updated = runCatching {
                    val h = current.helper
                    if (hasPendingRawInk) {
                        // Phase 1: pause raw drawing so HWEpdcManager latches the new color/style/width
                        // cleanly AND flush the pending raw stroke to the GPU View before BOOX's
                        // raw overlay clears. Keep PEN_PAUSE open for ~160 ms so the flushed
                        // stroke & rail highlight finish painting.
                        h.setRawDrawingRenderEnabled(false)
                        h.setRawDrawingEnabled(false)
                        flushPendingRawInk()
                        h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.widthPx).setStrokeColor(desired.argb)
                        if (immediateResume) {
                            h.setRawDrawingRenderEnabled(true)
                            h.setRawInputReaderEnable(true)
                            rawInkState = RawInkState.OpenReady(h, desired)
                        } else {
                            rawInkState = RawInkState.PausedForBrushSwitch(h, desired)
                            scheduleSync(delayMs = 160L)
                        }
                    } else {
                        // Always cycle setRawDrawingRenderEnabled(false -> true) so HWEpdcManager
                        // actually latches the new strokeWidth/strokeStyle/strokeColor on FW 4.x!
                        h.setRawDrawingRenderEnabled(false)
                        h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.widthPx).setStrokeColor(desired.argb)
                        h.setRawDrawingRenderEnabled(true)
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
                    // newly latched brush & color (avoid setRawDrawingEnabled(true) which calls
                    // resetPenDefaultRawDrawing() and wipes stroke style/width!).
                    h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.widthPx).setStrokeColor(desired.argb)
                    h.setRawDrawingRenderEnabled(true)
                    h.setRawInputReaderEnable(true)
                    rawInkState = RawInkState.OpenReady(h, desired)
                }
                if (resumedOk.isFailure) {
                    closeHelper(flush = hasPendingRawInk)
                    openHelper(checkNotNull(host), desired)
                }
            }
        }
        if (!immediateResume && rawInkState is RawInkState.OpenReady) {
            scheduleIdleRawPause()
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
        holdSnapScheduled = false
        host?.removeCallbacks(holdSnapRunnable)
        synchronized(draftLock) { holdSnap.reset() }
    }

    private fun scheduleHoldSnap(delayMs: Long) {
        val v = host ?: return
        v.removeCallbacks(holdSnapRunnable)
        val canSnap = synchronized(draftLock) {
            shapeRecognition && rawInkState is RawInkState.DrawingStroke && !holdSnap.isSnapped
        }
        if (canSnap) {
            holdSnapScheduled = true
            v.postDelayed(holdSnapRunnable, delayMs)
        } else {
            holdSnapScheduled = false
        }
    }

    private fun convertPoints(raw: RawPointBuffer, cam: Camera, st: ToolState): PackedSamples? {
        val n = raw.size
        if (n == 0) return null
        val xs = DoubleArray(n)
        val ys = DoubleArray(n)
        val ts = LongArray(n)
        val ps = FloatArray(n)
        val rxs = raw.xs
        val rys = raw.ys
        val rps = raw.pressures
        val rts = raw.timestamps
        val lastIdx = n - 1
        var outCount = 0
        var lastX = Float.NaN
        var lastY = Float.NaN
        var lastP = Float.NaN
        for (i in 0 until n) {
            val qx = rxs[i]
            val qy = rys[i]
            if (!qx.isFinite() || !qy.isFinite()) continue
            val rawNorm = (rps[i] / pressureMax).coerceIn(0f, 1f)
            val isEnd = i == 0 || i == lastIdx
            // Prevent mid-stroke Wacom feather-contact jitter from pinching ribbons to 0.
            val normP = if (!isEnd && rawNorm < 0.012f) 0.012f else rawNorm
            if (!isEnd && lastX.isFinite()) {
                val dx = qx - lastX
                val dy = qy - lastY
                if (dx * dx + dy * dy < 0.56f && abs(normP - lastP) < 0.015f) continue
            }
            val wx = cam.worldX(qx.toDouble(), qy.toDouble())
            val wy = cam.worldY(qx.toDouble(), qy.toDouble())
            if (!wx.isFinite() || !wy.isFinite()) continue
            xs[outCount] = wx
            ys[outCount] = wy
            ts[outCount] = rts[i]
            ps[outCount] = st.pressureFeel.calibrate(normP, st.stylusProfile)
            outCount++
            lastX = qx
            lastY = qy
            lastP = normP
        }
        if (outCount == 0) return null
        val strokeTilt = if (st.brush.tiltSensitive) liveTiltRad.coerceIn(0f, 1.5f) else 0f
        val tilts = FloatArray(outCount)
        if (strokeTilt > 0.01f) tilts.fill(strokeTilt)
        return PackedSamples(
            xs = if (outCount == n) xs else xs.copyOf(outCount),
            ys = if (outCount == n) ys else ys.copyOf(outCount),
            times = if (outCount == n) ts else ts.copyOf(outCount),
            pressures = if (outCount == n) ps else ps.copyOf(outCount),
            tilts = tilts,
        )
    }

    private fun attemptLiveHoldSnap() {
        if (!shapeRecognition || rawInkState !is RawInkState.DrawingStroke) return
        val snapshot: RawPointBuffer
        val cam: Camera
        val st: ToolState
        synchronized(draftLock) {
            if (holdSnap.isSnapped) return
            val collecting = rawDraft as? RawDraftState.Collecting ?: return
            if (collecting.moves.size < 5) return
            cam = collecting.camera
            st = collecting.toolState
            snapshot = collecting.moves.copy()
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
                lastRawMoveUptimeMs = SystemClock.uptimeMillis()
                val shouldSchedule = synchronized(draftLock) {
                    val collecting = RawDraftState.Collecting(lastCamera.copy(), lastToolState)
                    rawDraft = collecting
                    if (pt != null) {
                        collecting.moves.add(pt)
                        holdSnap.start(pt.x, pt.y, shapeRecognition)
                    } else {
                        holdSnap.startUnanchored(shapeRecognition)
                    }
                }
                if (shouldSchedule) holdSnapScheduled = true
                v.post {
                    cancelIdleRawPause()
                    if (shouldSchedule) scheduleHoldSnap(HoldSnapMachine.HOLD_TIMEOUT_MS)
                }
            }

            override fun onRawDrawingTouchPointMoveReceived(pt: TouchPoint?) {
                if (pt == null) return
                var updateLine: Triple<ToolState, Float, PackedSamples>? = null
                var movedPastHold = false
                synchronized(draftLock) {
                    val collecting = rawDraft as? RawDraftState.Collecting ?: return
                    if (!holdSnap.isSnapped) {
                        collecting.moves.add(pt)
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
                    lastRawMoveUptimeMs = SystemClock.uptimeMillis()
                    if (!holdSnapScheduled) {
                        holdSnapScheduled = true
                        v.post { scheduleHoldSnap(HoldSnapMachine.HOLD_TIMEOUT_MS) }
                    }
                }
            }

            override fun onRawDrawingTouchPointListReceived(list: TouchPointList?) {
                list?.points?.takeIf { it.isNotEmpty() }?.let { pts ->
                    synchronized(draftLock) {
                        val collecting = rawDraft as? RawDraftState.Collecting ?: return
                        val buf = collecting.pointList ?: RawPointBuffer(pts.size).also { collecting.pointList = it }
                        buf.clear()
                        buf.addAll(pts)
                    }
                }
            }

            override fun onEndRawDrawing(outside: Boolean, pt: TouchPoint?) {
                val cur = rawInkState
                if (cur is RawInkState.DrawingStroke) {
                    rawInkState = RawInkState.OpenReady(cur.helper, cur.brush)
                }
                holdSnapScheduled = false
                v.post {
                    host?.removeCallbacks(holdSnapRunnable)
                    if (rawInkState is RawInkState.OpenReady) {
                        scheduleIdleRawPause()
                    }
                }
                val cam: Camera
                val st: ToolState
                val raw: RawPointBuffer
                val snappedLive: PackedSamples?
                synchronized(draftLock) {
                    val collecting = rawDraft as? RawDraftState.Collecting ?: return
                    rawDraft = RawDraftState.Idle
                    cam = collecting.camera
                    st = collecting.toolState
                    snappedLive = holdSnap.consumeOnLift()
                    raw = collecting.pointList ?: collecting.moves
                    if (pt != null) {
                        raw.appendIfDistinctTail(pt)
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
            h.enableFingerTouch(false)
            h.onlyEnableFingerTouch(false)
            h.setLimitRect(limit, emptyList()).openRawDrawing()
            // Arm in Onyx FW 4.x's verified order: reset defaults FIRST, then apply style/width/color,
            // then enable input & render (calling setRawDrawingEnabled(true) AFTER setStrokeStyle/Width
            // runs resetPenDefaultRawDrawing() and wipes our brush settings!).
            runCatching { h.resetPenDefaultRawDrawing() }
            h.setStrokeStyle(brush.sdkStyle).setStrokeWidth(brush.widthPx).setStrokeColor(brush.argb)
            @Suppress("DEPRECATION")
            h.setPenUpRefreshEnabled(false)
            h.setRawInputReaderEnable(true)
            h.setRawDrawingRenderEnabled(true)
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
        raw: RawPointBuffer,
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
        if (raw.size == 0) return

        // Commit unsmoothed raw hardware points so rerender aligns 1:1 with BOOX live raw ink
        // (post-lift Laplacian smoothing shifts corners inward and pulls curves off the live trace).
        val packed = convertPoints(raw, cam, st) ?: return
        val bounds = WorldBounds.ofPoints(packed, st.brush.maxRadius(worldScale))
        hasPendingRawInk = true
        pendingRawWorldBounds = pendingRawWorldBounds?.union(bounds) ?: bounds
        // Always commit to SceneDocument and notify UI chrome (e.g. undoBtn.isEnabled) on the
        // Android main thread so fresh canvases never hit CalledFromWrongThreadException.
        runOnUiThread(v) {
            callbacks?.onRawStrokeCommitted(st.brush, st.color, worldScale, packed, alreadySnappedLive = false)
            when (st.brush) {
                ProductBrush.MARKER -> scheduleMicroSettle(delayMs = 40L)
                ProductBrush.PENCIL -> scheduleMicroSettle(delayMs = 180L)
                else -> Unit
            }
        }
    }

    private fun runOnUiThread(v: View, action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else v.post(action)
    }

    private fun flushPendingRawInk() {
        if (!hasPendingRawInk) return
        val bounds = pendingRawWorldBounds
        hasPendingRawInk = false
        pendingRawWorldBounds = null
        // Canvas onDraw already signals CommitRegion -> debounced idle settle; avoid a duplicate
        // settleRegion() call on the same flush.
        callbacks?.onRequestRepaint(bounds)
    }

    private fun drainStrandedDraft(): Boolean {
        var stranded: Triple<Camera, ToolState, RawPointBuffer>? = null
        var strandedSnap: PackedSamples? = null
        synchronized(draftLock) {
            val collecting = rawDraft as? RawDraftState.Collecting
            rawDraft = RawDraftState.Idle
            strandedSnap = holdSnap.consumeOnLift()
            if (collecting != null) {
                val pts = collecting.pointList ?: collecting.moves
                if (pts.size > 0 || strandedSnap != null) {
                    stranded = Triple(collecting.camera, collecting.toolState, pts)
                }
            }
        }
        val v = host
        if (stranded != null && v != null) {
            val (cam, st, pts) = stranded!!
            commitCollectedRawStroke(v, cam, st, pts, strandedSnap)
            return true
        }
        return false
    }

    private fun pauseHelper(flush: Boolean) {
        cancelIdleRawPause()
        cancelMicroSettle()
        cancelHoldSnap()
        val open = rawInkState as? RawInkState.Open ?: return
        val hadStranded = drainStrandedDraft()
        if (open !is RawInkState.PausedForBrushSwitch) {
            val pausedOk = runCatching { open.helper.setRawDrawingEnabled(false) }
            if (pausedOk.isFailure) {
                closeHelper(flush = flush || hadStranded)
                return
            }
            rawInkState = RawInkState.PausedForBrushSwitch(open.helper, open.brush)
        }
        if (flush || hadStranded) flushPendingRawInk()
    }

    private fun closeHelper(flush: Boolean) {
        cancelIdleRawPause()
        cancelMicroSettle()
        cancelHoldSnap()
        val open = rawInkState as? RawInkState.Open ?: return
        rawInkState = RawInkState.Closed
        activeLimitRect.setEmpty()

        // If a stylus stroke just finished on the hardware thread and closeHelper runs before
        // onEndRawDrawing delivers, drain and commit the collected points so nothing is lost.
        val hadStranded = drainStrandedDraft()

        runCatching { open.helper.setRawDrawingEnabled(false) }
        runCatching { open.helper.closeRawDrawing() }
        if (flush || hadStranded) flushPendingRawInk()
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
        internal const val IDLE_RAW_PAUSE_MS = 12_000L
    }
}
