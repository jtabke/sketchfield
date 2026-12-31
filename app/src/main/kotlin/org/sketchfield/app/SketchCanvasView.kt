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
import org.sketchfield.v2.tools.GestureEffect
import org.sketchfield.v2.tools.HoldSnapMachine
import org.sketchfield.v2.tools.LineStyle
import org.sketchfield.v2.tools.LiveSnapPreview
import org.sketchfield.v2.tools.PointerAction
import org.sketchfield.v2.tools.PointerSample
import org.sketchfield.v2.tools.PointerTool
import org.sketchfield.v2.tools.RulerGuide
import org.sketchfield.v2.tools.ShapeGenerator
import org.sketchfield.v2.tools.ShapeKind
import org.sketchfield.v2.tools.ShapeRecognizer
import org.sketchfield.v2.tools.StylusEffect
import org.sketchfield.v2.tools.StylusGesture
import org.sketchfield.v2.tools.StylusToolController
import org.sketchfield.v2.tools.StylusToolMode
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

    val camera = Camera()
    val renderer = StrokeRenderer()
    val ruler = RulerGuide()
    val symmetry = SymmetryGuide()

    private val fillRunner = CanvasFillRunner()
    private val renderPipeline = CanvasRenderPipeline(this, renderer)
    private val gestureEngine = CanvasGestureEngine()
    private val stylusController = StylusToolController()
    private val guidesOverlay = CanvasGuidesOverlay()
    private val eraserCursorPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        color = 0xFF333333.toInt()
    }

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
    var lineStyle: LineStyle = LineStyle.SOLID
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

    val selectedIds: LinkedHashSet<Long> get() = stylusController.selectedIds
    val hasSelection: Boolean get() = stylusController.hasSelection

    var onDocumentMutated: (() -> Unit)? = null
    var onCameraChanged: (() -> Unit)? = null
    var onNavigationActiveChanged: ((Boolean) -> Unit)? = null
    var onSelectionChanged: (() -> Unit)? = null
    var onTwoFingerUndo: (() -> Unit)? = null
    var onThreeFingerRedo: (() -> Unit)? = null
    var onTextTap: ((wx: Double, wy: Double) -> Unit)? = null
    var onFillUnenclosed: (() -> Unit)? = null

    private var lastStylusUpMs = 0L
    private val gpuHoldSnapRunnable = Runnable {
        applyStylusEffect(stylusController.onHoldSnapTimeout(shapeRecognition, camera.scale))
    }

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
                stylusController.liveSnapPreview = LiveSnapPreview.None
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
                    stylusController.liveSnapPreview = LiveSnapPreview.None
                    return
                }
                val isFirstSnap = stylusController.liveSnapPreview is LiveSnapPreview.None
                stylusController.liveSnapPreview = LiveSnapPreview.Visible(brush, color, widthScale, samples)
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
        stylusController.clearLiveSnap()
    }

    private fun scheduleGpuHoldSnapTimer() {
        removeCallbacks(gpuHoldSnapRunnable)
        postDelayed(gpuHoldSnapRunnable, HoldSnapMachine.HOLD_TIMEOUT_MS)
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
        commitGuideChange(syncInk = true)
    }

    fun setSymmetryMode(next: SymmetryGuide.Mode) {
        if (next != SymmetryGuide.Mode.OFF && !symmetry.active && width > 0 && height > 0) {
            recenterSymmetryInternal()
        }
        symmetry.mode = next
        if (next == SymmetryGuide.Mode.OFF) symmetry.locked = false
        applyGestureEffect(gestureEngine.cancelSymmetry())
        commitGuideChange(syncInk = true)
    }

    fun recenterSymmetry() {
        if (!symmetry.active || width <= 0 || height <= 0) return
        recenterSymmetryInternal()
        commitGuideChange(syncInk = false)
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
        removeCallbacks(gpuHoldSnapRunnable)
        applyGestureEffect(gestureEngine.reset(camera, width, height, resources.displayMetrics.density))
        applyStylusEffect(stylusController.cancel(requestRedrawOnChange))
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
        applyStylusEffect(stylusController.clearSelection())
    }

    fun selectionBounds(): WorldBounds? = stylusController.selectionBounds(document)

    /** Screen-space bounding box of the active selection (accounting for rotation and active drag). */
    fun selectionScreenRect(): RectF? {
        val sb = selectionBounds() ?: return null
        val drag = stylusController.gesture as? StylusGesture.SelectionDrag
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

    /** Single choke point for document mutations (keeps backdrop cache, BOOX raw-ink, and listeners in sync). */
    private fun commitDocumentChange(
        damage: WorldBounds?,
        clearNavBackdrop: Boolean = false,
        antiGhostSettle: Boolean = false,
        notifyFastInkExternal: Boolean = false,
    ) {
        renderPipeline.invalidateScene(clearNavBackdrop = clearNavBackdrop)
        if (antiGhostSettle) renderPipeline.requestAntiGhostSettle()
        if (notifyFastInkExternal) fastInk.onExternalSceneEdit(damage)
        requestRedraw(damage)
        onDocumentMutated?.invoke()
    }

    /** Single choke point for camera jumps (fit-to-content, reset zoom/rotation). */
    private fun commitCameraChange(antiGhostSettle: Boolean = true) {
        renderPipeline.invalidateScene()
        onCameraChanged?.invoke()
        if (antiGhostSettle) renderPipeline.requestAntiGhostSettle()
        fastInk.onExternalSceneEdit(null)
        requestRedraw(null)
    }

    /** Single choke point for drafting-guide visibility/position changes (ruler, symmetry). */
    private fun commitGuideChange(syncInk: Boolean = true) {
        renderPipeline.requestAntiGhostSettle()
        if (syncInk) syncFastInk()
        requestRedraw(null)
    }

    fun notifyExternalEdit(damage: WorldBounds? = document.lastDamageBounds) {
        commitDocumentChange(damage = damage, notifyFastInkExternal = true)
    }

    fun fitToContent() {
        val total = document.snapshot().totalBounds()
        if (total != null && width > 0 && height > 0) {
            camera.fitBounds(total, width, height)
        } else {
            camera.left = 0.0; camera.top = 0.0; camera.scale = 1.0; camera.angleRad = 0.0
        }
        commitCameraChange(antiGhostSettle = true)
    }

    fun resetZoomAndRotation() {
        if (width <= 0 || height <= 0) return
        val cx = chromeInsets.left + (width - chromeInsets.left - chromeInsets.right) * 0.5
        val cy = chromeInsets.top + (height - chromeInsets.top - chromeInsets.bottom) * 0.5
        val wx = camera.worldX(cx, cy); val wy = camera.worldY(cx, cy)
        camera.scale = 1.0; camera.angleRad = 0.0
        camera.left = wx - cx; camera.top = wy - cy
        commitCameraChange(antiGhostSettle = true)
    }

    fun syncFastInk() {
        fastInk.onToolStateChanged(toolState, camera, document, forceBypass = mustBypassRawInk())
    }

    /** Render the current document into a crisp standalone Bitmap for PNG export or thumbnails. */
    fun renderExportBitmap(maxDim: Int = 2400): Bitmap =
        renderer.renderSnapshotBitmap(
            snap = document.snapshot(),
            camera = camera,
            viewW = width,
            viewH = height,
            paperTone = toolState.paperTone,
            paperPattern = paperPattern,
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
        val allowGuideGrab = stylusController.isIdle &&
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
        val allowSymGrab = stylusController.isIdle &&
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
        val allowRawInk = stylusController.isIdle && (gestureEngine.isIdle || gestureEngine.isFingerTapPending)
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
        val inFingerNavFamily = stylusController.isIdle &&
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
                val canStartTool = stylusController.isIdle &&
                    (gestureEngine.isIdle || gestureEngine.isFingerTapPending || gestureEngine.isNavigating)
                if (canStartTool && (isStylus || hasSelection)) {
                    applyGestureEffect(gestureEngine.endNavigationIfActive(camera, width, height, resources.displayMetrics.density))
                    gestureEngine.clearFingerTapPending()
                    val sx = event.getX(idx)
                    val sy = event.getY(idx)
                    val wx = camera.worldX(sx.toDouble(), sy.toDouble())
                    val wy = camera.worldY(sx.toDouble(), sy.toDouble())
                    val isEraser = mode == EditorMode.ERASER || toolState.eraserMode ||
                        tt == MotionEvent.TOOL_TYPE_ERASER || (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
                    val eff = stylusController.onDown(
                        pointerId = event.getPointerId(idx),
                        sx = sx, sy = sy, wx = wx, wy = wy,
                        isStylus = isStylus,
                        isEraser = isEraser,
                        mode = toStylusMode(mode),
                        shapeRecognition = shapeRecognition,
                        toolState = toolState,
                        camera = camera,
                        document = document,
                        symmetry = symmetry,
                    ) { fh -> sampleFrom(event, idx, rulerState = fh) }
                    applyStylusEffect(eff)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                when (val g = stylusController.gesture) {
                    is StylusGesture.SelectionDrag -> {
                        val pi = event.findPointerIndex(g.pointerId)
                        if (pi < 0) return true
                        val wx = camera.worldX(event.getX(pi).toDouble(), event.getY(pi).toDouble())
                        val wy = camera.worldY(event.getX(pi).toDouble(), event.getY(pi).toDouble())
                        applyStylusEffect(stylusController.onMoveSelection(wx, wy))
                    }
                    is StylusGesture.ShapeDraw -> {
                        val pi = event.findPointerIndex(g.pointerId)
                        if (pi < 0) return true
                        applyStylusEffect(stylusController.onMoveShape(sampleFrom(event, pi)))
                    }
                    is StylusGesture.LassoDraw -> {
                        val pi = event.findPointerIndex(g.pointerId)
                        if (pi < 0) return true
                        applyStylusEffect(stylusController.onMoveLasso(sampleFrom(event, pi)))
                    }
                    is StylusGesture.FreehandDraw -> {
                        val pi = event.findPointerIndex(g.pointerId)
                        if (pi < 0) return true
                        val samples = collectMoveSamples(event, pi, rulerState = g)
                        applyStylusEffect(
                            stylusController.onMoveFreehand(
                                sx = event.getX(pi), sy = event.getY(pi),
                                samples = samples,
                                shapeRecognition = shapeRecognition,
                                toolState = toolState,
                                camera = camera,
                                document = document,
                                symmetry = symmetry,
                            ),
                        )
                    }
                    is StylusGesture.EraserSweep -> {
                        val pi = event.findPointerIndex(g.pointerId)
                        if (pi < 0) return true
                        val samples = collectMoveSamples(event, pi, rulerState = null)
                        applyStylusEffect(
                            stylusController.onMoveEraser(samples, toolState, camera, document, symmetry),
                        )
                    }
                    StylusGesture.Idle -> Unit
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val liftedId = event.getPointerId(idx)
                val wasActive = !stylusController.isIdle
                val eff = stylusController.onUp(
                    liftedPointerId = liftedId,
                    shapeKind = shapeKind,
                    angleSnap = angleSnap,
                    shapeRecognition = shapeRecognition,
                    toolState = toolState,
                    camera = camera,
                    document = document,
                    symmetry = symmetry,
                    lineStyle = lineStyle,
                ) { fh -> sampleFrom(event, idx, rulerState = fh) }
                if (wasActive && stylusController.isIdle) {
                    lastStylusUpMs = event.eventTime
                }
                applyStylusEffect(eff)
            }
            MotionEvent.ACTION_CANCEL -> {
                resetActiveGesture(requestRedrawOnChange = true)
            }
        }
        return true
    }

    private fun toStylusMode(m: EditorMode): StylusToolMode = when (m) {
        EditorMode.DRAW -> StylusToolMode.DRAW
        EditorMode.ERASER -> StylusToolMode.ERASER
        EditorMode.FILL -> StylusToolMode.FILL
        EditorMode.LASSO -> StylusToolMode.LASSO
        EditorMode.SHAPE -> StylusToolMode.SHAPE
        EditorMode.TEXT -> StylusToolMode.TEXT
    }

    private fun collectMoveSamples(
        event: MotionEvent,
        pointerIdx: Int,
        rulerState: StylusGesture.FreehandDraw?,
    ): List<InputPoint> {
        val h = event.historySize
        val out = ArrayList<InputPoint>(h + 1)
        for (i in 0 until h) out.add(sampleFromHistory(event, pointerIdx, i, rulerState))
        out.add(sampleFrom(event, pointerIdx, rulerState))
        return out
    }

    private fun applyStylusEffect(effect: StylusEffect) {
        if (effect.cancelHoldSnapTimer) removeCallbacks(gpuHoldSnapRunnable)
        effect.wysiwygContactChanged?.let { fastInk.onWysiwygContactChanged(it, this) }
        if (effect.invalidateScene) renderPipeline.invalidateScene(clearNavBackdrop = effect.clearNavBackdrop)
        if (effect.antiGhostSettle) renderPipeline.requestAntiGhostSettle()
        if (effect.redrawNow) {
            requestRedraw(effect.redrawBounds)
        } else if (effect.interactiveRedraw) {
            scheduleInteractiveRedraw(effect.interactiveBounds)
        }
        if (effect.syncFastInk) syncFastInk()
        if (effect.documentMutated) onDocumentMutated?.invoke()
        if (effect.selectionChanged) onSelectionChanged?.invoke()
        if (effect.scheduleHoldSnapTimer) scheduleGpuHoldSnapTimer()
        effect.textTapWorld?.let { (wx, wy) -> onTextTap?.invoke(wx, wy) }
        effect.fillTapWorld?.let { (wx, wy) -> performFillAt(wx, wy) }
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

    private fun buildInputPoint(
        rawSx: Double,
        rawSy: Double,
        timeMs: Long,
        rawPressure: Float,
        rawTilt: Float,
        rulerState: StylusGesture.FreehandDraw?,
    ): InputPoint {
        var sx = rawSx
        var sy = rawSy
        if (rulerState != null && ruler.visible) {
            val proj = ruler.projectStylus(sx, sy, rulerState.rulerLockedEdge, 26.0 * resources.displayMetrics.density)
            if (proj != null) {
                if (rulerState.rulerLockedEdge == 0) rulerState.rulerLockedEdge = proj.edgeSign
                sx = proj.sx; sy = proj.sy
            }
        }
        return InputPoint(
            camera.worldX(sx, sy),
            camera.worldY(sx, sy),
            timeMs,
            toolState.pressureFeel.calibrate(rawPressure.coerceIn(0f, 1f), toolState.stylusProfile),
            rawTilt.coerceIn(0f, 1.57f),
        )
    }

    private fun sampleFrom(
        e: MotionEvent,
        pointerIdx: Int,
        rulerState: StylusGesture.FreehandDraw? = null,
    ): InputPoint = buildInputPoint(
        e.getX(pointerIdx).toDouble(),
        e.getY(pointerIdx).toDouble(),
        e.eventTime,
        e.getPressure(pointerIdx),
        e.getAxisValue(MotionEvent.AXIS_TILT, pointerIdx),
        rulerState,
    )

    private fun sampleFromHistory(
        e: MotionEvent,
        pointerIdx: Int,
        histIdx: Int,
        rulerState: StylusGesture.FreehandDraw? = null,
    ): InputPoint = buildInputPoint(
        e.getHistoricalX(pointerIdx, histIdx).toDouble(),
        e.getHistoricalY(pointerIdx, histIdx).toDouble(),
        e.getHistoricalEventTime(histIdx),
        e.getHistoricalPressure(pointerIdx, histIdx),
        e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointerIdx, histIdx),
        rulerState,
    )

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

        val hidden = stylusController.hiddenObjectIds
        renderPipeline.drawCommittedScene(canvas, camera, width, height, document, toolState.paperTone, paperPattern, hidden)
        drawOverlaysAndDrafts(canvas)

        val activeInteractive = stylusController.liveSnapPreview is LiveSnapPreview.Visible ||
            !stylusController.isIdle ||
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
        val drag = stylusController.gesture as? StylusGesture.SelectionDrag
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
        when (val snap = stylusController.liveSnapPreview) {
            is LiveSnapPreview.Visible -> {
                renderer.drawStroke(
                    canvas, snap.samples, snap.brush, snap.color, snap.widthScale, camera, toolState.paperTone,
                    fastLivePreview = true,
                ) { drawPrimary -> drawWithSymmetryMirrors(canvas, drawPrimary) }
            }
            LiveSnapPreview.None -> if (stylusController.freehandTool.active) {
                val fh = stylusController.freehandTool
                val pts = fh.draftPoints
                if (pts.isNotEmpty()) {
                    val packed = PackedSamples.from(pts)
                    renderer.drawStroke(
                        canvas, packed, fh.draftBrush, fh.draftColor, fh.draftWidthScale, camera, toolState.paperTone,
                        fastLivePreview = true,
                    ) { drawPrimary -> drawWithSymmetryMirrors(canvas, drawPrimary) }
                }
            }
        }

        // 3. Live Shape preview + length/angle readout
        val shape = stylusController.gesture as? StylusGesture.ShapeDraw
        if (shape != null) {
            val sStart = shape.start; val sEnd = shape.end
            val worldScale = ProductBrush.worldScaleForZoom(toolState.widthScale, camera.scale)
            val strokeW = toolState.brush.widthAt(0.55f, worldScale).toDouble()
            val strokes = ShapeGenerator.buildStrokes(shapeKind, sStart, sEnd, angleSnap, lineStyle, strokeW)
            if (strokes.isNotEmpty()) {
                for (pts in strokes) {
                    if (pts.isEmpty()) continue
                    val packed = PackedSamples.from(pts)
                    renderer.drawStroke(
                        canvas, packed, toolState.brush, toolState.color, worldScale, camera, toolState.paperTone,
                        fastLivePreview = true,
                    ) { drawPrimary -> drawWithSymmetryMirrors(canvas, drawPrimary) }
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

        // 4. Live Partial Eraser surviving sub-strokes + eraser cursor ring
        if (stylusController.eraserTool.active) {
            for (piece in stylusController.eraserTool.partialPreviewStrokes) {
                renderer.drawStroke(
                    canvas, piece.samples, piece.brush, piece.color, piece.widthScale, camera, toolState.paperTone,
                    fastLivePreview = true,
                )
            }
            stylusController.eraserTool.activeCursorWorld?.let { (wx, wy, worldRadius) ->
                val screenR = (worldRadius * camera.scale).toFloat().coerceAtLeast(4f)
                eraserCursorPaint.strokeWidth = 1.5f * d
                eraserCursorPaint.color = if (toolState.paperTone.invertBlackInk) 0xFFDDDDDD.toInt() else 0xFF333333.toInt()
                val pts = if (symmetry.active) symmetry.mirrorPoints(wx, wy) else listOf(wx to wy)
                for ((mx, my) in pts) {
                    canvas.drawCircle(camera.screenX(mx, my), camera.screenY(mx, my), screenR, eraserCursorPaint)
                }
            }
        }

        // 5. Lasso trail
        val lasso = stylusController.gesture as? StylusGesture.LassoDraw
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
                            commitDocumentChange(
                                damage = document.lastDamageBounds,
                                clearNavBackdrop = true,
                                antiGhostSettle = true,
                            )
                        }
                    }
                    CanvasFillRunner.Outcome.Unenclosed -> onFillUnenclosed?.invoke()
                    CanvasFillRunner.Outcome.NoOp -> Unit
                }
            }
        }
    }

}
