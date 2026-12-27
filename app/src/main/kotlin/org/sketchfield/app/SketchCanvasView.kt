package org.sketchfield.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.sketchfield.platform.android.FastInkBridge
import org.sketchfield.platform.android.StrokeRenderer
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.CanvasGestureEngine
import org.sketchfield.v2.tools.EraserTool
import org.sketchfield.v2.tools.FreehandTool
import org.sketchfield.v2.tools.GestureEffect
import org.sketchfield.v2.tools.HoldSnapMachine
import org.sketchfield.v2.tools.HoldSnapMoveAction
import org.sketchfield.v2.tools.LassoSelector
import org.sketchfield.v2.tools.PointerAction
import org.sketchfield.v2.tools.PointerSample
import org.sketchfield.v2.tools.PointerTool
import org.sketchfield.v2.tools.RulerGuide
import org.sketchfield.v2.tools.ShapeGenerator
import org.sketchfield.v2.tools.ShapeKind
import org.sketchfield.v2.tools.ShapeRecognizer
import org.sketchfield.v2.tools.SymmetryGuide
import org.sketchfield.v2.tools.ToolState

/** Active top-level canvas interaction mode. */
enum class EditorMode { DRAW, ERASER, FILL, LASSO, SHAPE, TEXT }

/**
 * Hardware-accelerated GPU vector canvas View:
 * - Zero-flash BOOX TouchHelper raw ink (~15 ms) for opaque brushes on white paper
 * - Direct GPU world-space cached vector rendering (`StrokeRenderer.drawScene`) — zero CPU
 *   bitmap tiles, zero zoom octaves, zero disappearing strokes at any zoom or rotation!
 * - Single GPU VRAM `RenderNode` backdrop for O(1) live Copic Marker, White highlight, Shape,
 *   Lasso, Symmetry, and Ruler drafting with transient BSR `ANIMATION_X`.
 * - Explicit state machines for active touch gestures ([ActiveGesture]), live hold-to-snap
 *   ([HoldSnapMachine]), dirty-region / frame pacing ([DirtyRegion], [PaceState]), and
 *   GPU backdrop cache validity ([SceneNodeCache]).
 */
class SketchCanvasView(
    context: Context,
    private val fastInk: FastInkBridge,
) : View(context) {

    /** Mutually exclusive stylus/tool gesture state (guide & nav gestures live in [gestureEngine]). */
    private sealed interface ActiveGesture {
        data object Idle : ActiveGesture

        class SelectionDrag(
            val pointerId: Int,
            val startWx: Double,
            val startWy: Double,
            var dx: Double = 0.0,
            var dy: Double = 0.0,
        ) : ActiveGesture

        class ShapeDraw(
            val pointerId: Int,
            val start: InputPoint,
            var end: InputPoint,
        ) : ActiveGesture

        class LassoDraw(
            val pointerId: Int,
            val poly: ArrayList<InputPoint>,
        ) : ActiveGesture

        class FreehandDraw(
            val pointerId: Int,
            var rulerLockedEdge: Int = 0,
        ) : ActiveGesture

        class EraserSweep(
            val pointerId: Int,
        ) : ActiveGesture
    }

    /** Explicit live hold-to-snap preview state (driven by either BOOX raw ink or GPU freehand). */
    private sealed interface LiveSnapPreview {
        data object None : LiveSnapPreview
        data class Visible(
            val brush: ProductBrush,
            val color: PaletteColor,
            val widthScale: Float,
            val samples: PackedSamples,
        ) : LiveSnapPreview
    }

    val camera = Camera()
    val renderer = StrokeRenderer()
    val ruler = RulerGuide()
    val symmetry = SymmetryGuide()

    private val freehandTool = FreehandTool()
    private val eraserTool = EraserTool()
    private val fillRunner = CanvasFillRunner()
    private val renderPipeline = CanvasRenderPipeline(this, renderer)
    private val gestureEngine = CanvasGestureEngine()
    private val guidesOverlay = CanvasGuidesOverlay()

    var mode: EditorMode = EditorMode.DRAW
        set(value) {
            if (field != value) {
                val hadSelection = hasSelection
                field = value
                if (toolState.eraserMode != (value == EditorMode.ERASER)) {
                    toolState = toolState.copy(eraserMode = value == EditorMode.ERASER)
                }
                if (value != EditorMode.LASSO) clearSelection()
                syncFastInk()
                // Only redraw the canvas if clearing a selection box actually changed canvas pixels.
                if (hadSelection) requestRedraw(null)
            }
        }

    var shapeKind: ShapeKind = ShapeKind.LINE
    var angleSnap: Boolean = false
    var shapeRecognition: Boolean = true
        set(value) {
            field = value
            fastInk.setShapeRecognition(value)
            if (!value) clearLiveSnap()
        }
    var rotationLocked: Boolean = false
    val chromeInsets = Rect()

    var document: SceneDocument = SceneDocument()
        set(value) {
            field = value
            fillRunner.cancelPending()
            selectedIds.clear()
            renderer.clearGeometryCache()
            renderPipeline.invalidateScene(clearNavBackdrop = true)
            fastInk.onExternalSceneEdit(null)
            requestRedraw(null)
            syncFastInk()
        }

    var toolState: ToolState = ToolState()
        set(value) {
            val normalized = value.copy(eraserMode = mode == EditorMode.ERASER)
            val toneChanged = field.paperTone != normalized.paperTone
            field = normalized
            // NEVER redraw canvas when merely switching brushes/colors; only paper tone changes pixels.
            if (toneChanged) {
                renderPipeline.invalidateScene(clearNavBackdrop = true)
                requestRedraw(null)
            }
            syncFastInk()
        }

    var paperPattern: PaperPattern = PaperPattern.NONE
        set(value) {
            if (field != value) {
                field = value
                renderPipeline.invalidateScene(clearNavBackdrop = true)
                fastInk.onExternalSceneEdit(null)
                requestRedraw(null)
            }
        }

    val selectedIds = LinkedHashSet<Long>()
    val hasSelection: Boolean get() = selectedIds.isNotEmpty()

    var onDocumentMutated: (() -> Unit)? = null
    var onCameraChanged: (() -> Unit)? = null
    var onNavigationActiveChanged: ((Boolean) -> Unit)? = null
    var onSelectionChanged: (() -> Unit)? = null
    var onTwoFingerUndo: (() -> Unit)? = null
    var onThreeFingerRedo: (() -> Unit)? = null
    var onTextTap: ((wx: Double, wy: Double) -> Unit)? = null
    var onFillUnenclosed: (() -> Unit)? = null

    private var activeGesture: ActiveGesture = ActiveGesture.Idle
    private var lastStylusUpMs = 0L

    // Live hold-to-snap shape draft (shown BEFORE lifting pen for both BOOX raw ink and GPU tools!)
    private val holdSnap = HoldSnapMachine()
    private var liveSnapPreview: LiveSnapPreview = LiveSnapPreview.None
    private val gpuHoldSnapRunnable = Runnable { attemptGpuLiveHoldSnap() }

    init {
        setWillNotDraw(false)
        fastInk.bind(this, object : FastInkBridge.Callbacks {
            override fun onRawStrokeCommitted(
                brush: ProductBrush,
                color: PaletteColor,
                widthScale: Float,
                samples: PackedSamples,
                alreadySnappedLive: Boolean,
            ) {
                liveSnapPreview = LiveSnapPreview.None
                val snapped = if (!alreadySnappedLive && shapeRecognition) {
                    ShapeRecognizer.recognizeHoldSnap(samples, camera.scale)
                } else null
                val finalSamples = snapped ?: samples
                val added = document.addStroke(brush, color, widthScale, finalSamples)
                if (added != null) {
                    renderPipeline.invalidateScene(clearNavBackdrop = true)
                    if (alreadySnappedLive || snapped != null) {
                        val dmg = added.bounds.union(WorldBounds.ofPoints(samples, brush.maxRadius(widthScale)))
                        if (alreadySnappedLive) {
                            renderPipeline.requestAntiGhostSettle()
                            requestRedraw(dmg)
                        } else {
                            fastInk.onExternalSceneEdit(dmg)
                        }
                    }
                    onDocumentMutated?.invoke()
                }
            }

            override fun onRawLiveShapeSnapped(brush: ProductBrush, color: PaletteColor, widthScale: Float, samples: PackedSamples?) {
                if (samples == null) {
                    liveSnapPreview = LiveSnapPreview.None
                    return
                }
                val isFirstSnap = liveSnapPreview is LiveSnapPreview.None
                liveSnapPreview = LiveSnapPreview.Visible(brush, color, widthScale, samples)
                if (isFirstSnap) {
                    // Immediate crisp settle when transitioning from wobbly raw ink to snapped shape!
                    renderPipeline.requestAntiGhostSettle()
                    requestRedraw(null)
                } else {
                    scheduleInteractiveRedraw(null)
                }
            }

            override fun onRequestRepaint(bounds: WorldBounds?) {
                requestRedraw(bounds)
            }
        })
    }

    fun configureFastUiChrome(view: View) = fastInk.configureFastUiChrome(view)
    fun pulseUiView(view: View) = fastInk.pulseUiView(view)
    fun settleRegion(rect: Rect?) = fastInk.settleRegion(this, rect)

    private fun mustBypassRawInk(): Boolean =
        mode != EditorMode.DRAW || ruler.visible || symmetry.active || hasSelection

    fun onHostResumed(resumed: Boolean) = fastInk.onResumed(resumed)
    fun onOverlayVisible(visible: Boolean) = fastInk.onOverlayVisible(visible)
    fun fullRefresh() = fastInk.fullRefresh(this)

    /** Update insets covered by floating top/side toolbars without resizing or shifting the canvas. */
    fun setChromeInsets(insets: Rect) {
        if (chromeInsets == insets) return
        chromeInsets.set(insets)
        fastInk.setChromeInsets(insets)
        renderPipeline.requestAntiGhostSettle()
        requestRedraw(null)
    }

    private fun clearLiveSnap() {
        removeCallbacks(gpuHoldSnapRunnable)
        holdSnap.reset()
        liveSnapPreview = LiveSnapPreview.None
    }

    private fun scheduleGpuHoldSnapTimer() {
        removeCallbacks(gpuHoldSnapRunnable)
        postDelayed(gpuHoldSnapRunnable, HoldSnapMachine.HOLD_TIMEOUT_MS)
    }

    private fun attemptGpuLiveHoldSnap() {
        if (!shapeRecognition || activeGesture !is ActiveGesture.FreehandDraw || !freehandTool.active || holdSnap.isSnapped) return
        val pts = freehandTool.draftPoints
        if (pts.size < 5) return
        val snapped = holdSnap.onHoldTimeout(PackedSamples.from(pts), camera.scale) ?: return
        liveSnapPreview = LiveSnapPreview.Visible(
            freehandTool.draftBrush,
            freehandTool.draftColor,
            freehandTool.draftWidthScale,
            snapped,
        )
        renderPipeline.requestAntiGhostSettle()
        requestRedraw(null)
    }

    fun toggleRuler() {
        if (!ruler.visible && width > 0 && height > 0) {
            val openW = (width - chromeInsets.left - chromeInsets.right).coerceAtLeast(200)
            val openH = (height - chromeInsets.top - chromeInsets.bottom).coerceAtLeast(200)
            ruler.reset(openW, openH, resources.displayMetrics.density)
            ruler.centerX += chromeInsets.left
            ruler.centerY += chromeInsets.top
        }
        ruler.visible = !ruler.visible
        applyGestureEffect(gestureEngine.cancelRuler())
        renderPipeline.requestAntiGhostSettle()
        syncFastInk()
        requestRedraw(null)
    }

    fun setSymmetryMode(next: SymmetryGuide.Mode) {
        if (next != SymmetryGuide.Mode.OFF && !symmetry.active && width > 0 && height > 0) {
            recenterSymmetryInternal()
        }
        symmetry.mode = next
        if (next == SymmetryGuide.Mode.OFF) symmetry.locked = false
        applyGestureEffect(gestureEngine.cancelSymmetry())
        renderPipeline.requestAntiGhostSettle()
        syncFastInk()
        requestRedraw(null)
    }

    fun recenterSymmetry() {
        if (!symmetry.active || width <= 0 || height <= 0) return
        recenterSymmetryInternal()
        renderPipeline.requestAntiGhostSettle()
        requestRedraw(null)
    }

    private fun recenterSymmetryInternal() {
        val cx = chromeInsets.left + (width - chromeInsets.left - chromeInsets.right) * 0.5
        val cy = chromeInsets.top + (height - chromeInsets.top - chromeInsets.bottom) * 0.5
        symmetry.axisX = camera.worldX(cx, cy)
        symmetry.axisY = camera.worldY(cx, cy)
        // Align newly placed symmetry to the user's current screen orientation, then lock to world space.
        symmetry.angleRad = -camera.angleRad
    }

    /** Cancel any transient gesture pointers (e.g., when an overlay opens or activity pauses). */
    fun cancelTransientGestures() {
        resetActiveGesture(requestRedrawOnChange = false)
    }

    private fun resetActiveGesture(requestRedrawOnChange: Boolean) {
        clearLiveSnap()
        applyGestureEffect(gestureEngine.reset(camera, width, height, resources.displayMetrics.density))
        when (activeGesture) {
            ActiveGesture.Idle -> return
            is ActiveGesture.FreehandDraw -> {
                activeGesture = ActiveGesture.Idle
                freehandTool.onCancel()
                fastInk.onWysiwygContactChanged(false, this)
                if (requestRedrawOnChange) requestRedraw(null)
            }
            is ActiveGesture.EraserSweep -> {
                activeGesture = ActiveGesture.Idle
                eraserTool.onCancel()
                if (requestRedrawOnChange) requestRedraw(null)
            }
            is ActiveGesture.SelectionDrag,
            is ActiveGesture.ShapeDraw,
            is ActiveGesture.LassoDraw,
            -> {
                activeGesture = ActiveGesture.Idle
                fastInk.onWysiwygContactChanged(false, this)
                if (requestRedrawOnChange) requestRedraw(null)
            }
        }
    }

    /** Release BOOX/GPU resources once on permanent Activity destruction (not on view reparent). */
    fun releaseResources() {
        cancelTransientGestures()
        fillRunner.shutdown()
        renderPipeline.release()
        fastInk.release()
        renderer.clearGeometryCache()
    }

    fun clearSelection() {
        val dragging = activeGesture is ActiveGesture.SelectionDrag
        if (selectedIds.isNotEmpty() || dragging) {
            selectedIds.clear()
            if (dragging) {
                activeGesture = ActiveGesture.Idle
                fastInk.onWysiwygContactChanged(false, this)
            }
            syncFastInk()
            requestRedraw(null)
            onSelectionChanged?.invoke()
        }
    }

    fun selectionBounds(): WorldBounds? {
        var acc: WorldBounds? = null
        for (obj in document.objects) {
            if (obj.id in selectedIds) acc = acc?.union(obj.bounds) ?: obj.bounds
        }
        return acc
    }

    /** Screen-space bounding box of the active selection (accounting for rotation and active drag). */
    fun selectionScreenRect(): RectF? {
        val sb = selectionBounds() ?: return null
        val drag = activeGesture as? ActiveGesture.SelectionDrag
        val dx = drag?.dx ?: 0.0
        val dy = drag?.dy ?: 0.0
        val x0 = camera.screenX(sb.left + dx, sb.top + dy)
        val y0 = camera.screenY(sb.left + dx, sb.top + dy)
        val x1 = camera.screenX(sb.right + dx, sb.top + dy)
        val y1 = camera.screenY(sb.right + dx, sb.top + dy)
        val x2 = camera.screenX(sb.left + dx, sb.bottom + dy)
        val y2 = camera.screenY(sb.left + dx, sb.bottom + dy)
        val x3 = camera.screenX(sb.right + dx, sb.bottom + dy)
        val y3 = camera.screenY(sb.right + dx, sb.bottom + dy)
        return RectF(
            minOf(x0, x1, x2, x3),
            minOf(y0, y1, y2, y3),
            maxOf(x0, x1, x2, x3),
            maxOf(y0, y1, y2, y3),
        )
    }

    fun notifyExternalEdit(damage: WorldBounds? = document.lastDamageBounds) {
        renderPipeline.invalidateScene()
        fastInk.onExternalSceneEdit(damage)
        requestRedraw(damage)
        onDocumentMutated?.invoke()
    }

    fun fitToContent() {
        val total = document.snapshot().totalBounds()
        if (total != null && width > 0 && height > 0) {
            camera.fitBounds(total, width, height)
        } else {
            camera.left = 0.0; camera.top = 0.0; camera.scale = 1.0; camera.angleRad = 0.0
        }
        renderPipeline.invalidateScene()
        onCameraChanged?.invoke()
        renderPipeline.requestAntiGhostSettle()
        fastInk.onExternalSceneEdit(null)
        requestRedraw(null)
    }

    fun resetZoomAndRotation() {
        if (width <= 0 || height <= 0) return
        val cx = width * 0.5; val cy = height * 0.5
        val wx = camera.worldX(cx, cy); val wy = camera.worldY(cx, cy)
        camera.scale = 1.0; camera.angleRad = 0.0
        camera.left = wx - cx; camera.top = wy - cy
        renderPipeline.invalidateScene()
        onCameraChanged?.invoke()
        renderPipeline.requestAntiGhostSettle()
        fastInk.onExternalSceneEdit(null)
        requestRedraw(null)
    }

    fun syncFastInk() {
        fastInk.onToolStateChanged(toolState, camera, document, forceBypass = mustBypassRawInk())
    }

    /** Render the current document (or a detached snapshot) into a crisp standalone Bitmap for PNG export or thumbnails. */
    fun renderExportBitmap(maxDim: Int = 2400): Bitmap =
        renderSnapshotBitmap(
            snap = document.snapshot(),
            camera = camera,
            viewW = width,
            viewH = height,
            paperTone = toolState.paperTone,
            paperPattern = paperPattern,
            strokeRenderer = renderer,
            maxDim = maxDim,
        )

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT >= 30) requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)
        // Restore viewReady & redraw on re-attach (e.g., after swapping Tool Rail Side where
        // dimensions stay identical so onSizeChanged does not re-fire).
        if (width > 0 && height > 0) {
            renderPipeline.viewReady = true
            renderPipeline.invalidateScene()
            requestRedraw(null)
            syncFastInk()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        fastInk.onWindowFocus(hasWindowFocus)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        renderPipeline.viewReady = w > 0 && h > 0
        renderPipeline.invalidateScene(clearNavBackdrop = true)
        requestRedraw(null)
        syncFastInk()
    }

    override fun onDetachedFromWindow() {
        renderPipeline.viewReady = false
        renderPipeline.cancelScheduledRedraw()
        // Only pause BOOX raw ink here — permanent teardown lives in releaseResources() so
        // transient reparenting (such as swapping Tool Rail Side) never freezes the canvas.
        fastInk.onResumed(false)
        super.onDetachedFromWindow()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex

        // Defensive reset: a fresh primary ACTION_DOWN can never belong to a stale prior gesture.
        if (action == MotionEvent.ACTION_DOWN) {
            resetActiveGesture(requestRedrawOnChange = false)
        }

        val pointerAction = pointerActionFrom(action)
        val pointers = if (pointerAction != null) extractPointers(event) else emptyList()

        // 1. Floating Ruler handle & 1-tap close (fingers or tap on ×)
        val allowGuideGrab = activeGesture is ActiveGesture.Idle &&
            (gestureEngine.isIdle || gestureEngine.isRulerActive || gestureEngine.isFingerTapPending)
        if (ruler.visible && allowGuideGrab && pointerAction != null) {
            val eff = gestureEngine.onRulerEvent(
                pointerAction, idx, pointers, ruler, angleSnap, resources.displayMetrics.density,
            )
            if (eff.consumed) {
                applyGestureEffect(eff)
                return true
            }
        }

        // 2. Symmetry handle & 1-tap close (finger or stylus)
        val allowSymGrab = activeGesture is ActiveGesture.Idle &&
            (gestureEngine.isIdle || gestureEngine.isSymmetryDragging || gestureEngine.isFingerTapPending)
        if (symmetry.active && allowSymGrab && pointerAction != null) {
            val d = resources.displayMetrics.density
            val eff = gestureEngine.onSymmetryEvent(
                pointerAction, idx, pointers, symmetry,
                targetsProvider = {
                    guidesOverlay.computeSymmetryControlsLayout(symmetry, camera, width, height, chromeInsets, d).toTargets()
                },
                camera = camera,
                density = d,
            )
            if (eff.consumed) {
                applyGestureEffect(eff)
                return true
            } else if (eff.wysiwygContactChanged != null) {
                applyGestureEffect(eff)
            }
        }

        // 3. BOOX zero-flash raw ink path for eligible opaque stylus strokes (~15 ms!)
        val allowRawInk = activeGesture is ActiveGesture.Idle && (gestureEngine.isIdle || gestureEngine.isFingerTapPending)
        if (allowRawInk && !mustBypassRawInk() &&
            fastInk.dispatchTouch(event, toolState, camera, document, forceBypass = false)) {
            gestureEngine.clearFingerTapPending()
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
                lastStylusUpMs = event.eventTime
            }
            return true
        }

        // 4. Two/three-finger Pan + Zoom + Spin + Tap Undo/Redo
        val allFingers = (0 until event.pointerCount).all { event.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER }
        val inFingerNavFamily = activeGesture is ActiveGesture.Idle &&
            (gestureEngine.isIdle || gestureEngine.isFingerTapPending || gestureEngine.isNavigating)
        if (inFingerNavFamily && allFingers && pointerAction != null) {
            val eff = gestureEngine.onFingerEvent(
                action = pointerAction,
                actionIndex = idx,
                eventTimeMs = event.eventTime,
                lastStylusUpMs = lastStylusUpMs,
                pointers = pointers,
                camera = camera,
                rotationLocked = rotationLocked,
                viewW = width,
                viewH = height,
                density = resources.displayMetrics.density,
            )
            applyGestureEffect(eff)
            return true
        }

        // 5. Stylus (or single-finger when dragging selection) WYSIWYG tools
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val tt = event.getToolType(idx)
                val isStylus = tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER
                val canStartTool = activeGesture is ActiveGesture.Idle &&
                    (gestureEngine.isIdle || gestureEngine.isFingerTapPending || gestureEngine.isNavigating)
                if (canStartTool && (isStylus || hasSelection)) {
                    applyGestureEffect(gestureEngine.endNavigationIfActive(camera, width, height, resources.displayMetrics.density))
                    gestureEngine.clearFingerTapPending()

                    val sx = event.getX(idx).toDouble(); val sy = event.getY(idx).toDouble()
                    val wx = camera.worldX(sx, sy); val wy = camera.worldY(sx, sy)

                    // Dragging existing selection?
                    val sb = selectionBounds()
                    if (sb != null && sb.expand(16.0 / camera.scale).intersects(wx, wy, wx, wy)) {
                        activeGesture = ActiveGesture.SelectionDrag(event.getPointerId(idx), wx, wy)
                        fastInk.onWysiwygContactChanged(true, this)
                        return true
                    } else if (hasSelection && isStylus && mode != EditorMode.LASSO) {
                        clearSelection()
                    }
                    if (!isStylus) return true

                    val pointerId = event.getPointerId(idx)
                    val isEraser = mode == EditorMode.ERASER || toolState.eraserMode ||
                        tt == MotionEvent.TOOL_TYPE_ERASER || (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0

                    when {
                        isEraser -> {
                            activeGesture = ActiveGesture.EraserSweep(pointerId)
                            eraserTool.onDown(sampleFrom(event, idx), toolState, camera, document)?.let(::requestRedraw)
                        }
                        mode == EditorMode.LASSO -> {
                            val poly = ArrayList<InputPoint>(64).apply { add(sampleFrom(event, idx)) }
                            activeGesture = ActiveGesture.LassoDraw(pointerId, poly)
                            fastInk.onWysiwygContactChanged(true, this)
                            requestRedraw(null)
                        }
                        mode == EditorMode.SHAPE -> {
                            val pt = sampleFrom(event, idx)
                            activeGesture = ActiveGesture.ShapeDraw(pointerId, pt, pt)
                            fastInk.onWysiwygContactChanged(true, this)
                            requestRedraw(null)
                        }
                        mode == EditorMode.TEXT -> {
                            onTextTap?.invoke(wx, wy)
                        }
                        mode == EditorMode.FILL -> {
                            performFillAt(wx, wy)
                        }
                        else -> {
                            clearLiveSnap()
                            val fh = ActiveGesture.FreehandDraw(pointerId)
                            activeGesture = fh
                            val pt = sampleFrom(event, idx, rulerState = fh)
                            fastInk.onWysiwygContactChanged(true, this)
                            freehandTool.onDown(pt, toolState, camera, document)?.let(::requestRedraw)
                            if (holdSnap.start(event.getX(idx), event.getY(idx), shapeRecognition)) {
                                scheduleGpuHoldSnapTimer()
                            }
                        }
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                when (val g = activeGesture) {
                    is ActiveGesture.SelectionDrag -> {
                        val pi = event.findPointerIndex(g.pointerId)
                        if (pi < 0) return true
                        val wx = camera.worldX(event.getX(pi).toDouble(), event.getY(pi).toDouble())
                        val wy = camera.worldY(event.getX(pi).toDouble(), event.getY(pi).toDouble())
                        g.dx = wx - g.startWx; g.dy = wy - g.startWy
                        scheduleInteractiveRedraw(null)
                    }
                    is ActiveGesture.ShapeDraw -> {
                        val pi = event.findPointerIndex(g.pointerId)
                        if (pi < 0) return true
                        g.end = sampleFrom(event, pi)
                        scheduleInteractiveRedraw(null)
                    }
                    is ActiveGesture.LassoDraw -> {
                        val pi = event.findPointerIndex(g.pointerId)
                        if (pi < 0) return true
                        g.poly.add(sampleFrom(event, pi))
                        scheduleInteractiveRedraw(null)
                    }
                    is ActiveGesture.FreehandDraw -> {
                        val pi = event.findPointerIndex(g.pointerId)
                        if (pi < 0) return true
                        if (holdSnap.isSnapped) {
                            when (val act = holdSnap.onMove(event.getX(pi), event.getY(pi), shapeRecognition) {
                                sampleFrom(event, pi)
                            }) {
                                is HoldSnapMoveAction.UpdateRubberbandLine -> {
                                    val prev = liveSnapPreview as? LiveSnapPreview.Visible
                                    if (prev != null) {
                                        liveSnapPreview = prev.copy(samples = act.samples)
                                        scheduleInteractiveRedraw(null)
                                    }
                                }
                                else -> Unit
                            }
                            return true
                        }
                        var dmg: WorldBounds? = null
                        for (h in 0 until event.historySize) {
                            val pt = sampleFromHistory(event, pi, h, rulerState = g)
                            freehandTool.onMove(pt, toolState, camera, document)?.let {
                                dmg = dmg?.union(it) ?: it
                            }
                        }
                        val pt = sampleFrom(event, pi, rulerState = g)
                        freehandTool.onMove(pt, toolState, camera, document)?.let {
                            dmg = dmg?.union(it) ?: it
                        }
                        if (holdSnap.onMove(event.getX(pi), event.getY(pi), shapeRecognition) { null } ==
                            HoldSnapMoveAction.RescheduleTimer
                        ) {
                            scheduleGpuHoldSnapTimer()
                        }
                        if (dmg != null) scheduleInteractiveRedraw(if (symmetry.active) null else dmg)
                    }
                    is ActiveGesture.EraserSweep -> {
                        val pi = event.findPointerIndex(g.pointerId)
                        if (pi < 0) return true
                        var dmg: WorldBounds? = null
                        for (h in 0 until event.historySize) {
                            val pt = sampleFromHistory(event, pi, h)
                            eraserTool.onMove(pt, toolState, camera, document)?.let {
                                dmg = dmg?.union(it) ?: it
                            }
                        }
                        val pt = sampleFrom(event, pi)
                        eraserTool.onMove(pt, toolState, camera, document)?.let {
                            dmg = dmg?.union(it) ?: it
                        }
                        if (dmg != null) scheduleInteractiveRedraw(if (symmetry.active) null else dmg)
                    }
                    else -> Unit
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val liftedId = event.getPointerId(idx)
                when (val g = activeGesture) {
                    is ActiveGesture.SelectionDrag -> {
                        if (liftedId != g.pointerId) return true
                        activeGesture = ActiveGesture.Idle
                        lastStylusUpMs = event.eventTime
                        fastInk.onWysiwygContactChanged(false, this)
                        val sb = selectionBounds()
                        if (sb != null && (abs(g.dx) > 0.5 || abs(g.dy) > 0.5)) {
                            val cx = (sb.left + sb.right) * 0.5; val cy = (sb.top + sb.bottom) * 0.5
                            if (document.transformObjects(selectedIds.toSet(), g.dx, g.dy, cx, cy)) {
                                renderPipeline.invalidateScene()
                                onDocumentMutated?.invoke()
                            }
                        }
                        renderPipeline.requestAntiGhostSettle()
                        requestRedraw(null)
                        onSelectionChanged?.invoke()
                    }
                    is ActiveGesture.ShapeDraw -> {
                        if (liftedId != g.pointerId) return true
                        activeGesture = ActiveGesture.Idle
                        lastStylusUpMs = event.eventTime
                        val endPt = sampleFrom(event, idx)
                        fastInk.onWysiwygContactChanged(false, this)
                        val pts = ShapeGenerator.build(shapeKind, g.start, endPt, angleSnap)
                        if (pts.size >= 2) {
                            val batches = symmetry.mirrorBatches(PackedSamples.from(pts))
                            val worldScale = ProductBrush.worldScaleForZoom(toolState.widthScale, camera.scale)
                            document.addStrokeBatch(toolState.brush, toolState.color, worldScale, batches)
                            renderPipeline.invalidateScene()
                            onDocumentMutated?.invoke()
                        }
                        renderPipeline.requestAntiGhostSettle()
                        requestRedraw(null)
                    }
                    is ActiveGesture.LassoDraw -> {
                        if (liftedId != g.pointerId) return true
                        activeGesture = ActiveGesture.Idle
                        lastStylusUpMs = event.eventTime
                        g.poly.add(sampleFrom(event, idx))
                        fastInk.onWysiwygContactChanged(false, this)
                        val picked = LassoSelector.select(document, g.poly, tapTolerance = 16.0 / camera.scale)
                        selectedIds.clear()
                        selectedIds.addAll(picked)
                        syncFastInk()
                        renderPipeline.requestAntiGhostSettle()
                        requestRedraw(null)
                        onSelectionChanged?.invoke()
                    }
                    is ActiveGesture.FreehandDraw -> {
                        if (liftedId != g.pointerId) return true
                        activeGesture = ActiveGesture.Idle
                        lastStylusUpMs = event.eventTime
                        val pt = sampleFrom(event, idx, rulerState = g)
                        fastInk.onWysiwygContactChanged(false, this)
                        removeCallbacks(gpuHoldSnapRunnable)
                        val preSnappedSamples = holdSnap.consumeOnLift()
                        val preview = liveSnapPreview as? LiveSnapPreview.Visible
                        liveSnapPreview = LiveSnapPreview.None
                        val finished = freehandTool.finishDraft(pt)
                        val hasPoints = finished != null && finished.points.isNotEmpty()
                        if (preSnappedSamples != null || hasPoints) {
                            val b = preview?.brush ?: finished!!.brush
                            val col = preview?.color ?: finished!!.color
                            val sc = preview?.widthScale ?: finished!!.widthScale
                            val raw = if (hasPoints) PackedSamples.from(finished!!.points) else preSnappedSamples!!
                            val snapped = preSnappedSamples
                                ?: if (shapeRecognition) ShapeRecognizer.recognizeHoldSnap(raw, camera.scale) else null
                            val finalSamples = snapped
                                ?: if (toolState.smoothing > 0.01f && raw.size >= 4) raw.smoothed(toolState.smoothing) else raw
                            if (symmetry.active) {
                                document.addStrokeBatch(b, col, sc, symmetry.mirrorBatches(finalSamples))
                                renderPipeline.invalidateScene(clearNavBackdrop = true)
                                onDocumentMutated?.invoke()
                                if (snapped != null) renderPipeline.requestAntiGhostSettle()
                                requestRedraw(document.lastDamageBounds)
                            } else {
                                val added = document.addStroke(b, col, sc, finalSamples)
                                if (added != null) {
                                    renderPipeline.invalidateScene()
                                    onDocumentMutated?.invoke()
                                }
                                val dmg = added?.bounds?.union(WorldBounds.ofPoints(raw, b.maxRadius(sc))) ?: added?.bounds
                                if (snapped != null) renderPipeline.requestAntiGhostSettle()
                                requestRedraw(dmg)
                                syncFastInk()
                            }
                        } else {
                            requestRedraw(null)
                        }
                    }
                    is ActiveGesture.EraserSweep -> {
                        if (liftedId != g.pointerId) return true
                        activeGesture = ActiveGesture.Idle
                        lastStylusUpMs = event.eventTime
                        val pt = sampleFrom(event, idx)
                        val before = document.revision
                        val dmg = eraserTool.onUp(pt, toolState, camera, document)
                        if (document.revision != before) {
                            renderPipeline.invalidateScene()
                            onDocumentMutated?.invoke()
                        }
                        requestRedraw(dmg)
                        syncFastInk()
                    }
                    else -> Unit
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                resetActiveGesture(requestRedrawOnChange = true)
            }
        }
        return true
    }

    // ── MotionEvent <-> Pure-Kotlin Gesture Engine Adapter ───────────────────

    private fun pointerActionFrom(actionMasked: Int): PointerAction? = when (actionMasked) {
        MotionEvent.ACTION_DOWN -> PointerAction.DOWN
        MotionEvent.ACTION_POINTER_DOWN -> PointerAction.POINTER_DOWN
        MotionEvent.ACTION_MOVE -> PointerAction.MOVE
        MotionEvent.ACTION_POINTER_UP -> PointerAction.POINTER_UP
        MotionEvent.ACTION_UP -> PointerAction.UP
        MotionEvent.ACTION_CANCEL -> PointerAction.CANCEL
        else -> null
    }

    private fun extractPointers(event: MotionEvent): List<PointerSample> =
        List(event.pointerCount) { i ->
            val tool = when (event.getToolType(i)) {
                MotionEvent.TOOL_TYPE_FINGER -> PointerTool.FINGER
                MotionEvent.TOOL_TYPE_STYLUS -> PointerTool.STYLUS
                MotionEvent.TOOL_TYPE_ERASER -> PointerTool.ERASER
                else -> PointerTool.OTHER
            }
            PointerSample(
                id = event.getPointerId(i),
                x = event.getX(i).toDouble(),
                y = event.getY(i).toDouble(),
                tool = tool,
                touchMajorPx = event.getTouchMajor(i).toDouble(),
            )
        }

    private fun applyGestureEffect(effect: GestureEffect) {
        effect.wysiwygContactChanged?.let { fastInk.onWysiwygContactChanged(it, this) }
        when (effect.navChanged) {
            true -> {
                renderPipeline.resetPacingClock()
                onNavigationActiveChanged?.invoke(true)
                fastInk.onNavigationChanged(true, this)
            }
            false -> {
                renderPipeline.cancelScheduledRedraw()
                renderPipeline.invalidateScene()
                onNavigationActiveChanged?.invoke(false)
                fastInk.onNavigationChanged(false, this)
            }
            null -> Unit
        }
        if (effect.cameraChanged) onCameraChanged?.invoke()
        if (effect.rulerClosed) syncFastInk()
        if (effect.symmetryClosed) setSymmetryMode(SymmetryGuide.Mode.OFF)
        if (effect.symmetryRecentered) recenterSymmetry()
        if (effect.twoFingerUndo) onTwoFingerUndo?.invoke()
        if (effect.threeFingerRedo) onThreeFingerRedo?.invoke()
        if (effect.commitSettleRedraw) {
            renderPipeline.requestAntiGhostSettle()
            requestRedraw(null)
        } else if (effect.interactiveRedraw) {
            scheduleInteractiveRedraw(null)
        }
    }

    private fun scheduleInteractiveRedraw(bounds: WorldBounds?) {
        renderPipeline.scheduleInteractiveRedraw(bounds, camera, width, height)
    }

    private fun sampleFrom(
        e: MotionEvent,
        pointerIdx: Int,
        rulerState: ActiveGesture.FreehandDraw? = null,
    ): InputPoint {
        var sx = e.getX(pointerIdx).toDouble()
        var sy = e.getY(pointerIdx).toDouble()
        if (rulerState != null && ruler.visible) {
            val proj = ruler.projectStylus(sx, sy, rulerState.rulerLockedEdge, 26.0 * resources.displayMetrics.density)
            if (proj != null) {
                if (rulerState.rulerLockedEdge == 0) rulerState.rulerLockedEdge = proj.edgeSign
                sx = proj.sx; sy = proj.sy
            }
        }
        val rawP = e.getPressure(pointerIdx).coerceIn(0f, 1f)
        val tilt = e.getAxisValue(MotionEvent.AXIS_TILT, pointerIdx).coerceIn(0f, 1.57f)
        return InputPoint(camera.worldX(sx, sy), camera.worldY(sx, sy), e.eventTime, toolState.pressureFeel.calibrate(rawP, toolState.stylusProfile), tilt)
    }

    private fun sampleFromHistory(
        e: MotionEvent,
        pointerIdx: Int,
        histIdx: Int,
        rulerState: ActiveGesture.FreehandDraw? = null,
    ): InputPoint {
        var sx = e.getHistoricalX(pointerIdx, histIdx).toDouble()
        var sy = e.getHistoricalY(pointerIdx, histIdx).toDouble()
        if (rulerState != null && ruler.visible) {
            val proj = ruler.projectStylus(sx, sy, rulerState.rulerLockedEdge, 26.0 * resources.displayMetrics.density)
            if (proj != null) {
                if (rulerState.rulerLockedEdge == 0) rulerState.rulerLockedEdge = proj.edgeSign
                sx = proj.sx; sy = proj.sy
            }
        }
        val rawP = e.getHistoricalPressure(pointerIdx, histIdx).coerceIn(0f, 1f)
        val tilt = e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointerIdx, histIdx).coerceIn(0f, 1.57f)
        return InputPoint(camera.worldX(sx, sy), camera.worldY(sx, sy), e.getHistoricalEventTime(histIdx), toolState.pressureFeel.calibrate(rawP, toolState.stylusProfile), tilt)
    }

    fun requestRedraw(bounds: WorldBounds?) {
        renderPipeline.requestRedraw(bounds, camera, width, height)
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val reqRect = renderPipeline.consumeDirtyRect()

        if (gestureEngine.isNavigating) {
            renderPipeline.drawNavigationScene(canvas, camera, width, height, document, toolState.paperTone, paperPattern)
            if (symmetry.active) {
                guidesOverlay.drawSymmetry(
                    canvas, symmetry, camera, width, height, chromeInsets,
                    resources.displayMetrics.density, showControls = false,
                )
            }
            gestureEngine.markNavFrameRendered(camera)
            fastInk.onNavigationFrame(this)
            return
        }

        val hidden = if (activeGesture is ActiveGesture.SelectionDrag) selectedIds else eraserTool.pendingRemovedIds
        renderPipeline.drawCommittedScene(canvas, camera, width, height, document, toolState.paperTone, paperPattern, hidden)
        drawOverlaysAndDrafts(canvas)

        val activeInteractive = liveSnapPreview is LiveSnapPreview.Visible ||
            activeGesture !is ActiveGesture.Idle ||
            gestureEngine.isRulerActive ||
            gestureEngine.isSymmetryDragging
        fastInk.onWysiwygFramePosted(this, renderPipeline.buildFrameSignal(reqRect, activeInteractive))
    }

    /** Draw a single live stroke/shape across all active symmetry planes using GPU Canvas mirror matrices. */
    private fun drawWithSymmetryMirrors(canvas: Canvas, drawPrimary: () -> Unit) {
        drawPrimary()
        if (!symmetry.active) return
        val ox = camera.screenX(symmetry.axisX, symmetry.axisY)
        val oy = camera.screenY(symmetry.axisX, symmetry.axisY)
        val screenDeg = Math.toDegrees(symmetry.angleRad + camera.angleRad).toFloat()

        fun drawReflected(sx: Float, sy: Float) {
            canvas.save()
            canvas.translate(ox, oy)
            if (screenDeg != 0f && sx != sy) canvas.rotate(screenDeg)
            canvas.scale(sx, sy)
            if (screenDeg != 0f && sx != sy) canvas.rotate(-screenDeg)
            canvas.translate(-ox, -oy)
            try {
                drawPrimary()
            } finally {
                canvas.restore()
            }
        }

        when (symmetry.mode) {
            SymmetryGuide.Mode.OFF -> Unit
            SymmetryGuide.Mode.VERTICAL -> drawReflected(-1f, 1f)
            SymmetryGuide.Mode.HORIZONTAL -> drawReflected(1f, -1f)
            SymmetryGuide.Mode.QUADRANT -> {
                drawReflected(-1f, 1f)
                drawReflected(1f, -1f)
                drawReflected(-1f, -1f)
            }
        }
    }

    private fun drawOverlaysAndDrafts(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val drag = activeGesture as? ActiveGesture.SelectionDrag
        val dragDx = drag?.dx ?: 0.0
        val dragDy = drag?.dy ?: 0.0

        // 1. Dragged selection preview
        if (drag != null && selectedIds.isNotEmpty()) {
            for (obj in document.objects) {
                if (obj.id in selectedIds) {
                    renderer.drawObject(canvas, obj.translated(dragDx, dragDy), camera, toolState.paperTone)
                }
            }
        }

        // 2. Live Freehand (or live hold-snapped shape preview while pen is still down!)
        when (val snap = liveSnapPreview) {
            is LiveSnapPreview.Visible -> {
                drawWithSymmetryMirrors(canvas) {
                    renderer.drawStroke(canvas, snap.samples, snap.brush, snap.color, snap.widthScale, camera, toolState.paperTone)
                }
            }
            LiveSnapPreview.None -> if (freehandTool.active) {
                val pts = freehandTool.draftPoints
                if (pts.isNotEmpty()) {
                    val packed = PackedSamples.from(pts)
                    drawWithSymmetryMirrors(canvas) {
                        renderer.drawStroke(canvas, packed, freehandTool.draftBrush, freehandTool.draftColor, freehandTool.draftWidthScale, camera, toolState.paperTone)
                    }
                }
            }
        }

        // 3. Live Shape preview + length/angle readout
        val shape = activeGesture as? ActiveGesture.ShapeDraw
        if (shape != null) {
            val sStart = shape.start; val sEnd = shape.end
            val pts = ShapeGenerator.build(shapeKind, sStart, sEnd, angleSnap)
            if (pts.size >= 2) {
                val worldScale = ProductBrush.worldScaleForZoom(toolState.widthScale, camera.scale)
                val packed = PackedSamples.from(pts)
                drawWithSymmetryMirrors(canvas) {
                    renderer.drawStroke(canvas, packed, toolState.brush, toolState.color, worldScale, camera, toolState.paperTone)
                }
                val dx = sEnd.x - sStart.x; val dy = sEnd.y - sStart.y
                val len = hypot(dx, dy)
                if (len > 12.0) {
                    val deg = ((-Math.toDegrees(atan2(dy, dx))).roundToInt() + 360) % 180
                    val label = "$deg° · ${len.roundToInt()} px"
                    val mx = camera.screenX((sStart.x + sEnd.x) * 0.5, (sStart.y + sEnd.y) * 0.5)
                    val my = camera.screenY((sStart.x + sEnd.x) * 0.5, (sStart.y + sEnd.y) * 0.5) - 20f * d
                    guidesOverlay.drawBadge(canvas, mx, my, label, d)
                }
            }
        }

        // 4. Lasso trail
        val lasso = activeGesture as? ActiveGesture.LassoDraw
        if (lasso != null) {
            guidesOverlay.drawLassoTrail(canvas, lasso.poly, camera, d)
        }

        // 5. Selection bounding box (projects all 4 rotated corners via selectionScreenRect)
        selectionScreenRect()?.let { rect ->
            guidesOverlay.drawSelectionBox(canvas, rect, d)
        }

        // 6. Symmetry Guide axes & handle (world-locked, infinite edge-to-edge projection)
        if (symmetry.active) {
            guidesOverlay.drawSymmetry(canvas, symmetry, camera, width, height, chromeInsets, d, showControls = true)
        }

        // 7. Floating Industrial-Design Straightedge Ruler
        if (ruler.visible) {
            guidesOverlay.drawRuler(canvas, ruler, d)
        }
    }

    private fun performFillAt(wx: Double, wy: Double) {
        if (!document.canEditActive || width <= 0 || height <= 0) return
        val expectedDocIdentity = System.identityHashCode(document)
        val expectedRevision = document.revision
        val fillColor = toolState.color
        val snapshot = document.snapshot()
        fillRunner.executeAsync(wx, wy, width, height, camera, snapshot, expectedDocIdentity, symmetry) { outcome ->
            post {
                if (!renderPipeline.viewReady ||
                    System.identityHashCode(document) != expectedDocIdentity ||
                    document.revision != expectedRevision
                ) {
                    return@post
                }
                when (outcome) {
                    is CanvasFillRunner.Outcome.Filled -> {
                        val added = document.addFillBatch(outcome.regions, fillColor)
                        if (added.isNotEmpty()) {
                            renderPipeline.invalidateScene(clearNavBackdrop = true)
                            renderPipeline.requestAntiGhostSettle()
                            requestRedraw(document.lastDamageBounds)
                            onDocumentMutated?.invoke()
                        }
                    }
                    CanvasFillRunner.Outcome.Unenclosed -> onFillUnenclosed?.invoke()
                    CanvasFillRunner.Outcome.NoOp -> Unit
                }
            }
        }
    }

    companion object {

        /** Thread-safe snapshot renderer for background thumbnail generation & PNG export. */
        fun renderSnapshotBitmap(
            snap: SceneDocument.Snapshot,
            camera: Camera,
            viewW: Int,
            viewH: Int,
            paperTone: org.sketchfield.v2.canvas.PaperTone,
            paperPattern: PaperPattern,
            strokeRenderer: StrokeRenderer,
            maxDim: Int = 2400,
        ): Bitmap {
            val b = snap.totalBounds()?.expand(28.0)
                ?: camera.visibleWorldBounds(viewW.coerceAtLeast(800), viewH.coerceAtLeast(600))
            val scale = minOf(maxDim / b.width.coerceAtLeast(1.0), maxDim / b.height.coerceAtLeast(1.0), 2.5).coerceAtLeast(0.05)
            val outW = (b.width * scale).roundToInt().coerceIn(80, maxDim)
            val outH = (b.height * scale).roundToInt().coerceIn(80, maxDim)
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val expCam = Camera(left = b.left, top = b.top, scale = scale)
            c.drawColor(paperTone.bgArgb)
            strokeRenderer.drawPaperPattern(c, expCam, outW, outH, paperTone, paperPattern)
            val byLayer = snap.objects.groupBy { it.layerId }
            for (layer in snap.layers) {
                if (!layer.visible) continue
                val items = byLayer[layer.id] ?: continue
                val alpha = (layer.opacity * 255f).roundToInt().coerceIn(0, 255)
                val saved = if (alpha < 255) c.saveLayerAlpha(0f, 0f, outW.toFloat(), outH.toFloat(), alpha) else -1
                try {
                    for (obj in items) strokeRenderer.drawObject(c, obj, expCam, paperTone)
                } finally {
                    if (saved >= 0) c.restoreToCount(saved)
                }
            }
            return bmp
        }
    }
}
