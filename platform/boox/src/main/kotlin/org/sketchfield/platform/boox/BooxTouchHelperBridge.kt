package org.sketchfield.platform.boox

import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.Log
import android.view.MotionEvent
import android.view.View
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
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
    private var rawRenderPaused = false
    private var pendingMarkerBounds: WorldBounds? = null
    private var forceBypass = false
    private var pressureMax = 4096f
    private var syncQueued = false

    private var draftCam: Camera? = null
    private var draftState: ToolState? = null
    private val draftMoves = ArrayList<TouchPoint>(256)
    private var draftList: List<TouchPoint>? = null
    private var lastToolState = ToolState()
    private var lastCamera = Camera()
    private var lastDoc: SceneDocument? = null

    private val deferredSync = Runnable {
        syncQueued = false
        trySync()
    }

    private val rearmRawRender = Runnable {
        val h = helper ?: return@Runnable
        if (rawRenderPaused && !overlayVisible && !navigating && resumed && focused) {
            runCatching { h.setRawDrawingRenderEnabled(true) }
            rawRenderPaused = false
        }
    }

    private val settleMarkerRegion = Runnable {
        val b = pendingMarkerBounds ?: return@Runnable
        if (rawContactDown || navigating || overlayVisible) return@Runnable
        pendingMarkerBounds = null
        val h = helper
        if (h != null && !rawRenderPaused) {
            runCatching { h.setRawDrawingRenderEnabled(false) }
            rawRenderPaused = true
        }
        callbacks?.onRequestRepaint(b)
        host?.postDelayed(rearmRawRender, 45L)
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
        } catch (e: Throwable) {
            Log.w(TAG, "BOOX init unavailable; using portable path", e)
            failed = true
        }
    }

    override fun onResumed(resumed: Boolean) {
        this.resumed = resumed
        if (!resumed) {
            exitFastWysiwyg()
            closeHelper(flush = hasPendingRawInk)
        } else scheduleSync()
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
            closeHelper(flush = hasPendingRawInk)
        } else scheduleSync()
    }

    override fun onToolStateChanged(state: ToolState, camera: Camera, document: SceneDocument, forceBypass: Boolean) {
        lastToolState = state
        lastCamera = camera
        lastDoc = document
        this.forceBypass = forceBypass
        // Fast path: if TouchHelper is already open and eligible, update stroke parameters in-place
        // immediately (microseconds, zero flash). Otherwise defer open/close to next frame so the
        // brush rail highlight paints instantly with zero UI lag.
        val h = helper
        if (h != null && canOwnRaw(state, document, forceBypass)) {
            val desired = desiredBrush(state, camera)
            if (activeBrush == desired) return
            if (!rawContactDown) {
                runCatching {
                    h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.widthPx).setStrokeColor(desired.argb)
                    activeBrush = desired
                    return
                }
            }
        }
        scheduleSync()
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
            if (helper != null) closeHelper(flush = false)
            if (!inFastNav) {
                inFastNav = true
                runCatching {
                    EpdController.enableA2ForSpecificView(target)
                    EpdController.setViewDefaultUpdateMode(target, UpdateMode.ANIMATION_X)
                    EpdController.applyTransientUpdate(UpdateMode.ANIMATION_X)
                    EpdController.invalidate(target, UpdateMode.ANIMATION_X)
                }
            }
        } else if (inFastNav) {
            inFastNav = false
            runCatching {
                EpdController.disableA2ForSpecificView(target)
                EpdController.resetViewUpdateMode(target)
                EpdController.clearTransientUpdate(false)
            }
            // SketchCanvasView will post the razor-sharp re-rendered tile frame with clearGhosting=true.
            scheduleSync()
        }
    }

    override fun onNavigationFrame(target: View) {
        if (inFastNav && available) {
            runCatching { EpdController.invalidate(target, UpdateMode.ANIMATION_X) }
        }
    }

    override fun onWysiwygContactChanged(active: Boolean, target: View) {
        if (!available || inFastNav) return
        if (active) {
            if (!inFastWysiwyg) {
                inFastWysiwyg = true
                runCatching {
                    EpdController.enableA2ForSpecificView(target)
                    EpdController.setViewDefaultUpdateMode(target, UpdateMode.ANIMATION_X)
                    EpdController.applyTransientUpdate(UpdateMode.ANIMATION_X)
                }
            }
        } else {
            exitFastWysiwyg(target)
        }
    }

    private fun exitFastWysiwyg(target: View? = host) {
        if (!inFastWysiwyg) return
        inFastWysiwyg = false
        val v = target ?: return
        runCatching {
            EpdController.disableA2ForSpecificView(v)
            EpdController.resetViewUpdateMode(v)
            EpdController.clearTransientUpdate(false)
        }
    }

    override fun onWysiwygFramePosted(host: View, damage: Rect?, activeContact: Boolean, clearGhosting: Boolean) {
        hasPendingRawInk = false
        if (!available || inFastNav) return
        if (clearGhosting) {
            // Wipe 100% of A2 pan/zoom/spin ghosting cleanly with one crisp EPD settle.
            runCatching { EpdController.invalidate(host, UpdateMode.HAND_WRITING_REPAINT_MODE) }
            return
        }
        if (damage == null || damage.isEmpty) return
        // While dragging a WYSIWYG brush (Copic Marker, White highlight, Tilt Pencil), use
        // fast regional ANIMATION_X for low-lag tracking, then one crisp regional ANIMATION_QUALITY
        // pass on pen lift to lock Kaleido 3 color fidelity with zero full-screen flash.
        val mode = if (activeContact) UpdateMode.ANIMATION_X else UpdateMode.ANIMATION_QUALITY
        runCatching {
            EpdController.invalidate(host, damage.left, damage.top, damage.right, damage.bottom, mode)
        }
    }

    override fun fullRefresh(host: View) {
        if (!available) {
            host.invalidate()
            return
        }
        closeHelper(flush = false)
        callbacks?.onRequestRepaint(null)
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
            trySync()
        }

        val h = helper
        if (hasStylus && h != null && canOwnRaw(state, document, forceBypass)) {
            val isEraserTip = event.getToolType(idx) == MotionEvent.TOOL_TYPE_ERASER ||
                (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
            if (action == MotionEvent.ACTION_DOWN && isEraserTip) {
                closeHelper(flush = hasPendingRawInk)
                return false
            }
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                rawContactDown = true
                host?.removeCallbacks(settleMarkerRegion)
                host?.removeCallbacks(rearmRawRender)
                if (rawRenderPaused) {
                    runCatching { h.setRawDrawingRenderEnabled(true) }
                    rawRenderPaused = false
                }
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_CANCEL) {
                rawContactDown = false
            }
            h.onTouchEvent(event)
            return true
        }

        if (!hasStylus && event.pointerCount >= 2 && helper != null) {
            closeHelper(flush = false)
        }
        return false
    }

    override fun release() {
        exitFastWysiwyg()
        cancelDeferredSync()
        closeHelper(flush = false)
        host = null
        callbacks = null
    }

    private fun scheduleSync() {
        val v = host ?: return
        if (!syncQueued) {
            syncQueued = true
            v.postOnAnimation(deferredSync)
        }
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
        // Calibrate BOOX TouchHelper live widths against the smooth ergonomic PressureFeel curve:
        // FOUNTAIN computes width roughly linearly from raw force and drops below 1 px on feather
        // touches if strokeWidth is too narrow. Scaling width slightly upward (1.18–1.28x) with a
        // solid floor eliminates soft-touch skips and aligns normal/firm sketching closely with
        // StrokeRenderer's post-lift ribbons.
        val (sdkStyle, widthMult, tintWhite) = when (state.brush) {
            ProductBrush.FINELINER -> Triple(TouchHelper.STROKE_STYLE_PENCIL, 1.00f, 0f)
            ProductBrush.CONTOUR -> Triple(TouchHelper.STROKE_STYLE_FOUNTAIN, 1.24f * curveScale, 0f)
            ProductBrush.PENCIL -> Triple(TouchHelper.STROKE_STYLE_FOUNTAIN, 1.28f * curveScale, 0.26f)
            ProductBrush.BRUSH -> Triple(TouchHelper.STROKE_STYLE_FOUNTAIN, 1.18f * curveScale, 0f)
            // 0.62 tint toward white matches StylusCalibration.MARKER_ALPHA (98/255 = 0.384)
            // over white paper so live hardware ink matches the settled Copic MULTIPLY tone!
            ProductBrush.MARKER -> Triple(TouchHelper.STROKE_STYLE_MARKER, 1.00f, 0.62f)
        }
        val minLivePx = if (state.brush.pressureSensitive && camera.scale >= 0.45) 6.0f else 1.2f
        val w = (state.brush.maxWidth * state.widthScale * widthMult * camera.scale).toFloat().coerceAtLeast(minLivePx)
        val argb = if (tintWhite > 0f) blendWhite(state.color.argb, tintWhite) else state.color.argb
        return NativeBrush(sdkStyle, w, argb)
    }

    private fun trySync() {
        val doc = lastDoc
        if (!canOwnRaw(lastToolState, doc, forceBypass)) {
            if (helper != null) closeHelper(flush = hasPendingRawInk)
            return
        }
        val desired = desiredBrush(lastToolState, lastCamera)
        val h = helper
        if (h != null) {
            if (activeBrush == desired) return
            if (!rawContactDown) {
                runCatching {
                    h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.widthPx).setStrokeColor(desired.argb)
                    activeBrush = desired
                    return
                }
            }
            closeHelper(flush = hasPendingRawInk)
        }
        openHelper(checkNotNull(host), desired)
    }

    private fun openHelper(v: View, brush: NativeBrush) {
        val limit = Rect()
        if (!v.getLocalVisibleRect(limit) || limit.isEmpty) return
        val cb = object : RawInputCallback() {
            override fun onBeginRawDrawing(flag: Boolean, pt: TouchPoint?) {
                draftCam = lastCamera.copy()
                draftState = lastToolState
                draftMoves.clear()
                draftList = null
                if (pt != null) draftMoves.add(TouchPoint(pt.x, pt.y, pt.pressure, pt.size, pt.timestamp))
            }

            override fun onRawDrawingTouchPointMoveReceived(pt: TouchPoint?) {
                if (pt != null) draftMoves.add(TouchPoint(pt.x, pt.y, pt.pressure, pt.size, pt.timestamp))
            }

            override fun onRawDrawingTouchPointListReceived(list: TouchPointList?) {
                list?.points?.takeIf { it.isNotEmpty() }?.let { pts ->
                    draftList = pts.map { TouchPoint(it.x, it.y, it.pressure, it.size, it.timestamp) }
                }
            }

            override fun onEndRawDrawing(outside: Boolean, pt: TouchPoint?) {
                val cam = draftCam ?: return
                val st = draftState ?: return
                val raw = ArrayList<TouchPoint>()
                raw.addAll(draftList ?: draftMoves)
                if (pt != null && (raw.isEmpty() || raw.last().x != pt.x || raw.last().y != pt.y)) {
                    raw.add(TouchPoint(pt.x, pt.y, pt.pressure, pt.size, pt.timestamp))
                }
                draftCam = null; draftState = null; draftMoves.clear(); draftList = null
                if (outside || raw.isEmpty()) return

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
                    pts.add(InputPoint(wx, wy, q.timestamp, st.pressureFeel.calibrate(normP), tiltRad = 0f))
                    lastX = q.x; lastY = q.y; lastP = normP
                }
                if (pts.isEmpty()) return
                val packed = PackedSamples.from(pts).let {
                    if (st.smoothing > 0.01f && it.size >= 4) it.smoothed(st.smoothing) else it
                }
                hasPendingRawInk = true
                callbacks?.onRawStrokeCommitted(st.brush, st.color, st.widthScale, packed)
                if (st.brush == ProductBrush.MARKER) {
                    // Rapid consecutive Copic strokes keep running at ~15 ms native hardware speed;
                    // 160 ms after the user pauses, settle ONLY the marker bbox into true MULTIPLY
                    // so underlying black linework stays razor crisp with zero full-screen flash.
                    val b = WorldBounds.ofPoints(packed, st.brush.maxRadius(st.widthScale))
                    pendingMarkerBounds = pendingMarkerBounds?.union(b) ?: b
                    host?.removeCallbacks(settleMarkerRegion)
                    host?.postDelayed(settleMarkerRegion, 160L)
                }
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
            activeBrush = brush
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to open TouchHelper; falling back", e)
            closeHelper(flush = false)
            failed = true
        }
    }

    private fun closeHelper(flush: Boolean) {
        host?.removeCallbacks(settleMarkerRegion)
        host?.removeCallbacks(rearmRawRender)
        pendingMarkerBounds = null
        rawRenderPaused = false
        val h = helper ?: return
        helper = null
        activeBrush = null
        rawContactDown = false
        runCatching { h.setRawDrawingEnabled(false) }
        runCatching { h.closeRawDrawing() }
        if (flush) {
            hasPendingRawInk = false
            callbacks?.onRequestRepaint(null)
        }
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
