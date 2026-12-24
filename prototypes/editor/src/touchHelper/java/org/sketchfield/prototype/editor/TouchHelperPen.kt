package org.sketchfield.prototype.editor

import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import com.onyx.android.sdk.rx.RxManager
import org.lsposed.hiddenapibypass.HiddenApiBypass
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.StrokeStabilizer

internal fun createTouchHelperFastInk(sheet: EditorSheet): EditorFastInk = TouchHelperPen(sheet)

/**
 * Opt-in BOOX TouchHelper A/B backend behind EditorFastInk.
 * Uses the verified HiddenApiBypass + RxManager + FEATURE_ALL_TOUCH_RENDER + setRawDrawingEnabled(true)
 * sequence so firmware renders live ink directly from the raw input reader without waiting for
 * Android's UI thread, while committing editable vector strokes cleanly into StrokeDocument.
 */
private class TouchHelperPen(private val sheet: EditorSheet) : EditorFastInk {
    private data class HelperBrush(val width: Float, val argb: Int, val sdkStyle: Int, val name: String)

    private val isBoox = listOf(Build.MANUFACTURER, Build.BRAND).any {
        it.contains("onyx", ignoreCase = true) || it.contains("boox", ignoreCase = true)
    }
    private var failed: String? = null
    override val androidOnly get() = !isBoox || failed != null
    override var active = false
        private set
    private var resumed = false
    private var menu = false
    private var navigating = false
    private var helper: TouchHelper? = null
    private var collector: RawStrokeCollector? = null
    private var activeBrush: HelperBrush? = null
    private var lastNativeBrush = "none"
    private var reason = if (androidOnly) "not-boox" else "ready"
    private var repaintAfterPost = false
    private var preferRegionalRepaint = false
    private var hasPendingRawInk = false
    private var inFastNav = false
    private var fastNavTarget: View? = null
    private var refreshing = false

    private var fed = 0L
    private var handled = 0L
    private var sdkBegins = 0L
    private var sdkMoves = 0L
    private var sdkLists = 0L
    private var sdkEnds = 0L
    private var penUpRefreshes = 0L
    private var rawCommits = 0L
    private var fallbackTips = 0L

    private val idleFrame = Runnable {
        if (active && collector?.holdsPost != true) handoffIdle()
    }
    private val idleHandoff = Runnable { sheet.postOnAnimation(idleFrame) }
    private val reEnableRender = Runnable {
        val h = helper ?: return@Runnable
        if (!active && canOwnRawDrawing()) {
            try {
                h.setRawDrawingRenderEnabled(true)
                active = true
                reason = "raw-attached"
            } catch (e: Exception) {
                noteFailure("rearm-render", e)
                enableFallback()
            }
        }
    }
    private fun cancelIdleHandoff() {
        sheet.removeCallbacks(idleHandoff)
        sheet.removeCallbacks(idleFrame)
        sheet.removeCallbacks(reEnableRender)
    }

    private val scene = if (isBoox) {
        BooxSceneSurface(
            sheet,
            allowed = { resumed && !active && !androidOnly },
            preparationAllowed = { !menu && !active && !navigating },
            lost = { closeHelper("surface-lost") },
            failed = ::surfaceFailed,
            posted = ::scenePosted,
        )
    } else null

    init {
        scene?.let { sheet.addView(it, FrameLayout.LayoutParams(-1, -1)) }
        if (isBoox) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
                RxManager.Builder.initAppContext(sheet.context.applicationContext)
            } catch (e: Exception) {
                noteFailure("init", e)
                enableFallback()
            } catch (e: LinkageError) {
                noteFailure("init", e)
                enableFallback()
            }
        }
        Log.i(TAG, diagnostics())
    }

    override fun sceneChanged(bounds: InkBounds?) {
        scene?.change(bounds)
        if (active && collector?.holdsPost != true) {
            handoffIdle()
        }
    }

    override fun geometryChanged() {
        closeHelper("host-changed")
        sceneChanged()
    }

    override fun attached(value: Boolean) {
        if (!value) interrupt() else { scene?.schedule(); rearmIfReady() }
    }

    override fun resumed(value: Boolean) {
        resumed = value
        if (!value) interrupt() else {
            scene?.let { it.schedule(); it.schedulePreparation() }
            if (helper != null && !active && canOwnRawDrawing()) {
            sheet.postOnAnimation(reEnableRender)
        } else rearmIfReady()
        }
    }

    override fun menuVisible(value: Boolean) {
        menu = value
        if (menu) sheet.cancelGesture() else windowFocusRestored()
    }

    override fun windowFocusRestored() {
        if (androidOnly) sheet.invalidate()
        else {
            scene?.let { it.schedule(); it.schedulePreparation() }
            syncBrushOrRearm()
        }
    }

    override fun interrupt() {
        navigating = false
        if (inFastNav) {
            inFastNav = false
            val target = fastNavTarget ?: scene
            fastNavTarget = null
            target?.let { host ->
                runCatching {
                    EpdController.disableA2ForSpecificView(host)
                    EpdController.resetViewUpdateMode(host)
                    EpdController.clearTransientUpdate(false)
                }
            }
        }
        scene?.cancelPreparation()
        closeHelper("interrupted")
    }

    override fun navigating(active: Boolean, overlay: View?) {
        val host = scene ?: return
        if (androidOnly) return
        if (active) {
            if (!inFastNav) {
                val target = overlay ?: host
                fastNavTarget = target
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
            val target = fastNavTarget ?: overlay ?: host
            fastNavTarget = null
            runCatching {
                EpdController.disableA2ForSpecificView(target)
                EpdController.resetViewUpdateMode(target)
                EpdController.clearTransientUpdate(false)
            }
            preferRegionalRepaint = false
            repaintAfterPost = true
            host.change()
            host.submitPending()
            if (repaintAfterPost && host.ready) scenePosted(null)
        }
    }

    override fun onNavigationFrame(overlay: View) {
        if (!inFastNav || androidOnly) return
        runCatching { EpdController.invalidate(overlay, UpdateMode.ANIMATION_X) }
    }

    override fun releaseForShape() {
        closeHelper("shape-recognized")
    }

    override fun fullRefresh() {
        if (androidOnly) {
            sheet.invalidate()
            return
        }
        val host = scene ?: return
        navigating = false
        if (inFastNav) {
            inFastNav = false
            runCatching {
                EpdController.disableA2ForSpecificView(host)
                EpdController.clearTransientUpdate(false)
            }
        }
        if (helper != null) closeHelper("manual-refresh") else reason = "manual-refresh"
        preferRegionalRepaint = false
        repaintAfterPost = false
        refreshing = true
        try {
            host.change()
            host.submitPending()
        } finally {
            refreshing = false
        }
        if (androidOnly) return
        runCatching { EpdController.invalidate(host, UpdateMode.GC) }
        rearmIfReady()
    }

    private fun scenePosted(damage: Rect?) {
        hasPendingRawInk = false
        if (refreshing) return
        if (inFastNav) {
            scene?.let { host -> runCatching { EpdController.invalidate(host, UpdateMode.ANIMATION_X) } }
            return
        }
        if (repaintAfterPost) {
            repaintAfterPost = false
            val region = damage?.takeIf { preferRegionalRepaint && !it.isEmpty }
            try {
                val host = checkNotNull(scene)
                if (region != null && BooxHandwritingAccess.supportsRegionalRepaint) {
                    EpdController.invalidate(host, region.left, region.top, region.right, region.bottom,
                        UpdateMode.HAND_WRITING_REPAINT_MODE)
                } else {
                    EpdController.invalidate(host, UpdateMode.HAND_WRITING_REPAINT_MODE)
                }
            } catch (e: Exception) {
                noteFailure("repaint", e)
                enableFallback()
                return
            } catch (e: LinkageError) {
                noteFailure("repaint", e)
                enableFallback()
                return
            }
        } else if (!active && sheet.page.hasPenContact && damage != null && !damage.isEmpty &&
            BooxHandwritingAccess.supportsRegionalRepaint) {
            // Fast regional color BSR update for WYSIWYG Marker / White strokes without flashing.
            scene?.let { host ->
                runCatching {
                    EpdController.invalidate(host, damage.left, damage.top, damage.right, damage.bottom,
                        UpdateMode.ANIMATION_QUALITY)
                }
            }
        }
        if (helper != null && !active && canOwnRawDrawing()) {
            sheet.postOnAnimation(reEnableRender)
        } else rearmIfReady()
    }

    private fun surfaceFailed(error: Exception) {
        noteFailure("surface", error)
        closeHelper("surface-error")
        enableFallback()
    }

    private fun enableFallback() {
        closeHelper("fallback")
        scene?.disable()
        sheet.enableAndroidInk()
        sheet.invalidate()
    }

    private fun desiredBrush(): HelperBrush {
        val page = sheet.page
        val scale = page.camera.scale
        val widthScale = page.currentWidthScale()
        val curveScale = when (page.pressureCurve) {
            org.sketchfield.core.ink.PressureCurve.SOFT -> 1.08f
            org.sketchfield.core.ink.PressureCurve.LINEAR -> 1.00f
            org.sketchfield.core.ink.PressureCurve.FIRM -> 0.86f
        }
        // Calibrate BOOX firmware preview style, width multiplier, and tone against CanvasPen's
        // post-lift vector rendering (verified on Note Air 3 C):
        // - FINELINER / HIGHLIGHTER are constant-width (1:1 with PENCIL/MARKER); highlighter
        //   preview is softly tinted toward paper to approximate post-lift MULTIPLY translucency.
        // - PEN / BRUSH / PENCIL all use FOUNTAIN (BOOX's clean pressure-modulated round stroke):
        //   STROKE_STYLE_CHARCOAL renders a 3-4x oversized charcoal crayon that collapses on lift,
        //   and STROKE_STYLE_NEO_BRUSH adds disappearing calligraphic blobs. Because FOUNTAIN's
        //   mid-pressure width sits around ~55% of setStrokeWidth while BasicPen has a higher
        //   minimum floor (especially PEN 33% and PENCIL 45%), scaling strokeWidth by 1.04-1.22x
        //   of BasicPen.width(1.0f) aligns live ink tightly with post-lift widths.
        val (sdkStyle, name, widthMult, tintWhite) = when (page.penStyle) {
            InkStyle.FINELINER -> BrushTune(TouchHelper.STROKE_STYLE_PENCIL, "PENCIL", 1.00f, 0f)
            InkStyle.HIGHLIGHTER -> BrushTune(TouchHelper.STROKE_STYLE_MARKER, "MARKER", 1.00f, 0.50f)
            InkStyle.PEN -> BrushTune(TouchHelper.STROKE_STYLE_FOUNTAIN, "FOUNTAIN", 1.15f * curveScale, 0f)
            InkStyle.PENCIL -> BrushTune(TouchHelper.STROKE_STYLE_FOUNTAIN, "FOUNTAIN-PENCIL", 1.22f * curveScale, 0.22f)
            InkStyle.BRUSH -> BrushTune(TouchHelper.STROKE_STYLE_FOUNTAIN, "FOUNTAIN-BRUSH", 1.04f * curveScale, 0f)
        }
        val baseWidth = BasicPen.width(1.0f, page.penSize, page.penStyle, widthScale)
        val width = (baseWidth * widthMult * scale).toFloat()
        val rawArgb = opaqueInkArgb(page.inkColor)
        val argb = if (tintWhite > 0f) blendTowardWhite(rawArgb, tintWhite) else rawArgb
        return HelperBrush(width, argb, sdkStyle, name)
    }

    private fun blendTowardWhite(argb: Int, amount: Float): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val nr = (r + ((255 - r) * amount)).toInt().coerceIn(0, 255)
        val ng = (g + ((255 - g) * amount)).toInt().coerceIn(0, 255)
        val nb = (b + ((255 - b) * amount)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
    }

    private data class BrushTune(val sdkStyle: Int, val name: String, val widthMult: Float, val tintWhite: Float)

    private fun canOwnRawDrawing(): Boolean {
        val host = scene ?: return false
        val page = sheet.page
        return !androidOnly && resumed && !menu && !navigating && page.document != null &&
            host.isAttachedToWindow && host.isShown && host.hasWindowFocus() &&
            host.windowVisibility == View.VISIBLE && host.isLaidOut && !sheet.isLayoutRequested &&
            host.width > 0 && host.height > 0 && host.width == sheet.width && host.height == sheet.height &&
            page.topDraft && !page.eraseWithNib && !page.partialErase && !page.lineTool && !page.textTool &&
            !page.eyedropperMode && !page.recognizeShapes && !page.ruler.visible && !page.symmetry.active &&
            page.paperTone == org.sketchfield.core.canvas.PaperTone.WHITE &&
            page.inkColor != org.sketchfield.core.ink.InkColor.WHITE &&
            page.penStyle != InkStyle.HIGHLIGHTER &&
            !(page.calligraphyNib && (page.penStyle == InkStyle.PEN || page.penStyle == InkStyle.BRUSH)) &&
            !(page.gridSnap && page.paperGrid != PaperGrid.NONE)
    }

    private fun syncBrushOrRearm() {
        if (!canOwnRawDrawing()) {
            if (helper != null) closeHelper("tool-changed")
            return
        }
        val desired = desiredBrush()
        val h = helper
        if (h != null && activeBrush == desired) return
        if (h != null && active && collector?.holdsPost != true) {
            try {
                h.setStrokeStyle(desired.sdkStyle).setStrokeWidth(desired.width).setStrokeColor(desired.argb)
                activeBrush = desired
                lastNativeBrush = desired.name
                return
            } catch (_: Exception) {
                // Fall back to reopening if firmware rejects an in-place brush update.
            }
        }
        if (h != null) closeHelper("brush-changed")
        if (helper != null && !active && canOwnRawDrawing()) {
            sheet.postOnAnimation(reEnableRender)
        } else rearmIfReady()
    }

    private fun rearmIfReady() {
        if (helper != null || !canOwnRawDrawing()) return
        val host = scene ?: return
        if (!host.ready) return
        openHelper(host, desiredBrush())
    }

    private fun openHelper(host: BooxSceneSurface, brush: HelperBrush) {
        val limit = Rect()
        if (!host.getLocalVisibleRect(limit) || limit.isEmpty) return
        val pressureMax = try { EpdController.getMaxTouchPressure().takeIf { it.isFinite() && it > 0f } ?: 4096f }
        catch (_: Exception) { 4096f }
        val page = sheet.page
        val receiver = RawStrokeCollector(
            camera = page.camera,
            brushProvider = {
                RawBrush(
                    size = page.penSize,
                    style = page.penStyle,
                    color = page.inkColor,
                    widthScale = page.currentWidthScale(),
                    pressureCurve = page.pressureCurve,
                    smoothing = page.strokeSmoothing,
                )
            },
            pressureMax = pressureMax,
            inside = { x, y -> x >= limit.left && x < limit.right && y >= limit.top && y < limit.bottom },
            began = { cancelIdleHandoff() },
            lifted = ::commitCompleted,
        )
        val callback = object : RawInputCallback() {
            private fun TouchPoint.sample() = RawSample(x, y, pressure, timestamp)
            override fun onBeginRawDrawing(flag: Boolean, pt: TouchPoint?) {
                if (collector !== receiver) return
                sdkBegins++
                receiver.begin(false, pt?.sample())
            }
            override fun onRawDrawingTouchPointMoveReceived(pt: TouchPoint?) {
                if (collector !== receiver || pt == null) return
                sdkMoves++
                receiver.move(false, pt.sample())
            }
            override fun onRawDrawingTouchPointListReceived(list: TouchPointList?) {
                if (collector !== receiver) return
                sdkLists++
                list?.points?.let { pts -> receiver.list(false, pts.asSequence().map { it.sample() }.asIterable()) }
            }
            override fun onEndRawDrawing(outside: Boolean, pt: TouchPoint?) {
                if (collector !== receiver) return
                sdkEnds++
                receiver.end(false, pt?.sample(), outside)
            }
            override fun onPenUpRefresh(refreshRect: RectF?) {
                if (collector !== receiver) return
                penUpRefreshes++
                // Do not flash or hand off on pen lift; leave live firmware ink untouched until navigation/edit.
            }
            override fun onBeginRawErasing(flag: Boolean, pt: TouchPoint?) {
                if (collector !== receiver) return
                sdkBegins++
                receiver.begin(true, pt?.sample())
            }
            override fun onRawErasingTouchPointMoveReceived(pt: TouchPoint?) {
                if (collector !== receiver || pt == null) return
                sdkMoves++
                receiver.move(true, pt.sample())
            }
            override fun onRawErasingTouchPointListReceived(list: TouchPointList?) {
                if (collector !== receiver) return
                sdkLists++
                list?.points?.let { pts -> receiver.list(true, pts.asSequence().map { it.sample() }.asIterable()) }
            }
            override fun onEndRawErasing(outside: Boolean, pt: TouchPoint?) {
                if (collector !== receiver) return
                sdkEnds++
                receiver.end(true, pt?.sample(), outside)
            }
        }

        try {
            val h = TouchHelper.create(host, TouchHelper.FEATURE_ALL_TOUCH_RENDER, callback, false)
            helper = h
            collector = receiver
            h.setStrokeWidth(brush.width)
            h.enableFingerTouch(false)
            h.onlyEnableFingerTouch(false)
            h.setStrokeColor(brush.argb).setLimitRect(limit, emptyList()).openRawDrawing()
            h.setStrokeStyle(brush.sdkStyle).setStrokeWidth(brush.width).setStrokeColor(brush.argb)
            @Suppress("DEPRECATION")
            h.setPenUpRefreshEnabled(false)
            h.setRawDrawingRenderEnabled(false)
            h.setRawDrawingEnabled(true)
            check(h.isRawDrawingCreated && h.isRawDrawingInputEnabled) { "TouchHelper did not enter raw mode" }
            receiver.arm()
            active = true
            activeBrush = brush
            lastNativeBrush = brush.name
            reason = "raw-attached"
        } catch (e: Exception) {
            noteFailure("open", e)
            enableFallback()
        } catch (e: LinkageError) {
            noteFailure("open", e)
            enableFallback()
        }
    }

    private fun commitCompleted(stroke: CompletedRawStroke) {
        val page = sheet.page
        val doc = page.document
        if (doc != null && stroke.samples.isNotEmpty()) {
            val before = doc.revision
            page.commitEdit { d ->
                val radius = stroke.eraserRadius
                if (radius == null) {
                    val samples = if (stroke.brush.smoothing > 0.01f && stroke.samples.size >= 4) {
                        StrokeStabilizer.smooth(stroke.samples, stroke.brush.smoothing)
                    } else stroke.samples
                    d.addStroke(samples, stroke.brush.size, stroke.brush.style, stroke.brush.color,
                        widthScale = stroke.brush.widthScale)
                } else {
                    val sweep = StrokeEraser(d, radius)
                    for (s in stroke.samples) sweep.moveTo(s.x, s.y)
                    sweep.commit()
                }
            }
            if (doc.revision != before) {
                rawCommits++
                hasPendingRawInk = true
                doc.lastEditBounds?.let { scene?.change(it) } ?: scene?.change()
            }
        } else {
            // Repair any stray firmware mark from an invalid/out-of-bounds contact.
            hasPendingRawInk = true
            scene?.change()
        }
        // Keep BOOX raw ink live on screen without flashing/repainting on pen lift.
        // External edits (Undo, pan/zoom, tool switch, menus) flush the scene cleanly when needed.
        cancelIdleHandoff()
    }

    private fun handoffIdle() {
        cancelIdleHandoff()
        val h = helper ?: return
        if (!active || collector?.holdsPost == true) return
        try {
            h.setRawDrawingRenderEnabled(false)
            active = false
            preferRegionalRepaint = true
            repaintAfterPost = true
            scene?.submitPending()
            if (repaintAfterPost && scene?.ready == true) scenePosted(null)
        } catch (e: Exception) {
            noteFailure("handoff", e)
            enableFallback()
        }
    }

    private fun closeHelper(why: String) {
        cancelIdleHandoff()
        collector?.retire()
        collector = null
        val h = helper
        helper = null
        active = false
        activeBrush = null
        reason = why
        if (h != null) {
            try { h.setRawDrawingEnabled(false) } catch (_: Exception) { } finally {
                try { h.closeRawDrawing() } catch (_: Exception) { }
            }
            val needsFlush = hasPendingRawInk || why == "cancel" || why == "host-changed"
            if (needsFlush) {
                preferRegionalRepaint = hasPendingRawInk && why != "host-changed" && why != "cancel"
                repaintAfterPost = why != "manual-refresh" && why != "navigation"
                if (scene?.ready == true) scene?.change() else scene?.schedule()
            } else {
                preferRegionalRepaint = false
                repaintAfterPost = false
            }
        }
    }

    override fun touch(event: MotionEvent): Boolean {
        if (androidOnly) return sheet.page.touch(event)
        val action = event.actionMasked
        val idx = event.actionIndex
        fun isPen(i: Int) = event.getToolType(i) == MotionEvent.TOOL_TYPE_STYLUS ||
            event.getToolType(i) == MotionEvent.TOOL_TYPE_ERASER
        val hasPen = (0 until event.pointerCount).any(::isPen)

        if (action == MotionEvent.ACTION_DOWN) {
            navigating = false
            if (hasPen) syncBrushOrRearm()
        }

        if (action == MotionEvent.ACTION_CANCEL) {
            if (hasPen || collector?.down == true) closeHelper("cancel")
            return sheet.page.touch(event)
        }

        val h = helper
        val c = collector
        if (hasPen && h != null && c != null && canOwnRawDrawing()) {
            // Stylus primary-button erase uses Android eraser cleanly.
            if (action == MotionEvent.ACTION_DOWN &&
                (event.getToolType(idx) == MotionEvent.TOOL_TYPE_ERASER ||
                    event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0)) {
                closeHelper("framework-eraser")
                fallbackTips++
                return sheet.page.touch(event)
            }
            cancelIdleHandoff()
            if (!active) {
                try {
                    h.setRawDrawingRenderEnabled(true)
                    active = true
                } catch (e: Exception) {
                    noteFailure("resume", e)
                    enableFallback()
                    return sheet.page.touch(event)
                }
            }
            if (isPen(idx)) {
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) c.contactDown()
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) c.contactUp()
            }
            fed++
            if (h.onTouchEvent(event)) handled++
            return true
        }

        // Two-finger navigation or non-raw tool: release firmware ownership before moving viewport or drawing.
        if (!hasPen && event.pointerCount >= 2 && (0 until event.pointerCount).all {
                event.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER
            }) {
            navigating = true
            if (helper != null) closeHelper("navigation")
        }
        if (hasPen && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)) {
            fallbackTips++
        }
        val consumed = sheet.page.touch(event)
        if (action == MotionEvent.ACTION_UP) {
            val wasNavigating = navigating
            navigating = false
            if (wasNavigating) scene?.schedule()
            if (helper != null && !active && canOwnRawDrawing()) {
            sheet.postOnAnimation(reEnableRender)
        } else rearmIfReady()
        }
        return consumed
    }

    private fun noteFailure(name: String, cause: Throwable) {
        val detail = "$name-${cause.javaClass.simpleName}"
        failed = failed?.let { "$it,$detail" } ?: detail
    }

    override fun timingDiagnostics() = scene?.timings?.report()

    override fun diagnostics() = "sf-direct-pen capability=touch-helper backend=" +
        (if (androidOnly) "android-fallback" else "boox-touch-helper") +
        " active=$active contact=${collector?.down == true} frameReady=${scene?.ready == true} reason=$reason" +
        " failure=${failed ?: "none"} fed=$fed handled=$handled sdkBegin=$sdkBegins sdkMove=$sdkMoves" +
        " sdkList=$sdkLists sdkEnd=$sdkEnds penUpRefresh=$penUpRefreshes rawCommits=$rawCommits" +
        " fallbackTips=$fallbackTips nativeBrush=$lastNativeBrush scenePosts=${scene?.posts ?: 0}" +
        " partialPosts=${scene?.partialRequests ?: 0}" +
        (scene?.backingCache?.let { " cacheStamps=${it.stamps} cacheRebuilds=${it.rebuilds}" } ?: "") +
        " finalOwner=android panel=unverified"

    private companion object {
        const val TAG = "SketchfieldTouchHelper"
        const val IDLE_HANDOFF_MS = 1200L
    }
}
