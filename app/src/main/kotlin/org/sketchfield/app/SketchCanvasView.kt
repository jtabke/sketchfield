package org.sketchfield.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderNode
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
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
import org.sketchfield.v2.tools.CanvasTool
import org.sketchfield.v2.tools.EraserTool
import org.sketchfield.v2.tools.FreehandTool
import org.sketchfield.v2.tools.LassoSelector
import org.sketchfield.v2.tools.RulerGuide
import org.sketchfield.v2.tools.ShapeGenerator
import org.sketchfield.v2.tools.ShapeKind
import org.sketchfield.v2.tools.ShapeRecognizer
import org.sketchfield.v2.tools.SymmetryGuide
import org.sketchfield.v2.tools.ToolState

/** Active top-level canvas interaction mode. */
enum class EditorMode { DRAW, ERASER, LASSO, SHAPE, TEXT }

/**
 * Hardware-accelerated GPU vector canvas View:
 * - Zero-flash BOOX TouchHelper raw ink (~15 ms) for opaque brushes on white paper
 * - Direct GPU world-space cached vector rendering (`StrokeRenderer.drawScene`) — zero CPU
 *   bitmap tiles, zero zoom octaves, zero disappearing strokes at any zoom or rotation!
 * - Single GPU VRAM `RenderNode` backdrop for O(1) live Copic Marker, White highlight, Shape,
 *   Lasso, Symmetry, and Ruler drafting with transient BSR `ANIMATION_X`.
 */
class SketchCanvasView(
    context: Context,
    private val fastInk: FastInkBridge,
) : View(context) {

    val camera = Camera()
    val renderer = StrokeRenderer()
    val ruler = RulerGuide()
    val symmetry = SymmetryGuide()

    private val freehandTool = FreehandTool()
    private val eraserTool = EraserTool()

    var mode: EditorMode = EditorMode.DRAW
        set(value) {
            if (field != value) {
                val hadSelection = hasSelection
                field = value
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
            selectedIds.clear()
            renderer.clearGeometryCache()
            sceneNodeDirty = true
            fastInk.onExternalSceneEdit(null)
            requestRedraw(null)
            syncFastInk()
        }

    var toolState: ToolState = ToolState()
        set(value) {
            val toneChanged = field.paperTone != value.paperTone
            field = value
            if (value.brush == ProductBrush.MARKER) renderer.markerFlow = value.flow
            if (value.brush == ProductBrush.PENCIL) renderer.pencilDensity = value.flow
            // NEVER redraw canvas when merely switching brushes/colors; only paper tone changes pixels.
            if (toneChanged) {
                sceneNodeDirty = true
                requestRedraw(null)
            }
            syncFastInk()
        }

    var paperPattern: PaperPattern = PaperPattern.NONE
        set(value) {
            if (field != value) {
                field = value
                sceneNodeDirty = true
                fastInk.onExternalSceneEdit(null)
                requestRedraw(null)
            }
        }

    val selectedIds = LinkedHashSet<Long>()
    val hasSelection: Boolean get() = selectedIds.isNotEmpty()

    var onDocumentMutated: (() -> Unit)? = null
    var onCameraChanged: (() -> Unit)? = null
    var onSelectionChanged: (() -> Unit)? = null
    var onTwoFingerUndo: (() -> Unit)? = null
    var onThreeFingerRedo: (() -> Unit)? = null
    var onTextTap: ((wx: Double, wy: Double) -> Unit)? = null
    var onGuidesChanged: (() -> Unit)? = null

    private var viewReady = false
    private var activeTool: CanvasTool? = null
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var rulerLockedEdge = 0

    // Live hold-to-snap shape draft (shown BEFORE lifting pen for both BOOX raw ink and GPU tools!)
    private data class LiveSnapDraft(
        val brush: ProductBrush,
        val color: PaletteColor,
        val widthScale: Float,
        val samples: PackedSamples,
    )
    private var liveSnapDraft: LiveSnapDraft? = null
    private var liveSnapLineStart: InputPoint? = null
    private var holdAnchorSx = Float.NaN
    private var holdAnchorSy = Float.NaN
    private val gpuHoldSnapRunnable = Runnable { attemptGpuLiveHoldSnap() }

    // Shape / Lasso / Selection drag transient states
    private var shapeStart: InputPoint? = null
    private var shapeEnd: InputPoint? = null
    private val lassoPoly = ArrayList<InputPoint>()
    private var dragSelection = false
    private var dragStartWx = 0.0
    private var dragStartWy = 0.0
    private var dragDx = 0.0
    private var dragDy = 0.0

    // Ruler / Symmetry finger interaction
    private var rulerDragMode = 0
    private var rulerP0Id = MotionEvent.INVALID_POINTER_ID
    private var rulerP1Id = MotionEvent.INVALID_POINTER_ID
    private var rulerP0X = 0.0; private var rulerP0Y = 0.0
    private var rulerP1X = 0.0; private var rulerP1Y = 0.0
    private var symmetryDragId = MotionEvent.INVALID_POINTER_ID

    // Smooth zero-ghost two-finger pan / zoom / spin navigation
    private var navActive = false
    private var navP0Id = MotionEvent.INVALID_POINTER_ID
    private var navP1Id = MotionEvent.INVALID_POINTER_ID
    private var navLastCx = 0.0; private var navLastCy = 0.0
    private var navLastDist = 1.0
    private var navLastAngle = 0.0
    private var navAccumAngle = 0.0
    private var navRawAngleRad = 0.0
    private var navRotationUnlocked = false
    private var navStartCam: Camera? = null
    private var navRenderedCam: Camera? = null
    // Unified 30 Hz (32 ms) E Ink frame pacer for ALL continuous canvas gestures (Pan/Zoom/Spin,
    // Marker/White/WYSIWYG drawing, Shape, Lasso, Selection drag, Floating Ruler, Symmetry handle)
    // so frames NEVER outrun BOOX's physical EPD refresh queue and cause trailing "momentum"!
    private var lastPacedRedrawMs = 0L
    private var pacedRedrawPending = false
    private val pacedRedrawRunnable = Runnable {
        pacedRedrawPending = false
        lastPacedRedrawMs = android.os.SystemClock.uptimeMillis()
        invalidate()
    }
    private var pendingAntiGhostSettle = false

    // GPU VRAM RenderNode cache of the committed viewport (minSdk 29 HWUI compositing layer).
    // Recorded ONLY when document/camera/paper changes; blitted directly on the Adreno GPU in
    // ~0.08 ms during Marker, White, Shape, Lasso, Symmetry, AND 60fps Pan/Zoom/Spin with ZERO
    // CPU bitmap copying or 18 MiB texture uploads!
    private val sceneNode = RenderNode("committedScene")
    private var sceneNodeDirty = true
    private var sceneNodeDocHash = 0
    private var sceneNodeRev = -1L
    private var sceneNodeHiddenCount = 0

    // Multi-finger tap Undo / Redo
    private var tapCountMax = 0
    private var tapStartMs = 0L
    private var tapMoved = false
    private var tapStartX = 0f; private var tapStartY = 0f
    private var lastStylusUpMs = 0L

    private var dirtyFull = true
    private val dirtyRect = Rect()

    // Overlay paints (selection box, lasso, ruler, symmetry, shape readout)
    private val guideStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(23, 23, 23)
    }
    private val guideFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val guideDashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(40, 40, 40)
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val guideTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(23, 23, 23)
        textAlign = Paint.Align.CENTER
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
                liveSnapDraft = null
                liveSnapLineStart = null
                val snapped = if (!alreadySnappedLive && shapeRecognition) {
                    ShapeRecognizer.recognizeHoldSnap(samples, camera.scale)
                } else null
                val finalSamples = snapped ?: samples
                val added = document.addStroke(brush, color, widthScale, finalSamples)
                if (added != null) {
                    sceneNodeDirty = true
                    if (alreadySnappedLive || snapped != null) {
                        val dmg = added.bounds.union(WorldBounds.ofPoints(samples, brush.maxRadius(widthScale)))
                        if (alreadySnappedLive) {
                            pendingAntiGhostSettle = true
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
                    liveSnapDraft = null
                    return
                }
                val isFirstSnap = liveSnapDraft == null
                liveSnapDraft = LiveSnapDraft(brush, color, widthScale, samples)
                if (isFirstSnap) {
                    // Immediate crisp settle when transitioning from wobbly raw ink to snapped shape!
                    pendingAntiGhostSettle = true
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
        pendingAntiGhostSettle = true
        requestRedraw(null)
    }

    private fun clearLiveSnap() {
        removeCallbacks(gpuHoldSnapRunnable)
        liveSnapDraft = null
        liveSnapLineStart = null
        holdAnchorSx = Float.NaN
        holdAnchorSy = Float.NaN
    }

    private fun rescheduleGpuHoldSnap(sx: Float, sy: Float) {
        if (!shapeRecognition || liveSnapDraft != null) return
        if (!holdAnchorSx.isFinite() || hypot((sx - holdAnchorSx).toDouble(), (sy - holdAnchorSy).toDouble()) > 16.0) {
            holdAnchorSx = sx; holdAnchorSy = sy
            removeCallbacks(gpuHoldSnapRunnable)
            postDelayed(gpuHoldSnapRunnable, 380L)
        }
    }

    private fun attemptGpuLiveHoldSnap() {
        if (!shapeRecognition || activeTool !== freehandTool || !freehandTool.active || liveSnapDraft != null) return
        val pts = freehandTool.draftPoints
        if (pts.size < 5) return
        val snapped = ShapeRecognizer.recognizeLiveSnap(PackedSamples.from(pts), camera.scale) ?: return
        liveSnapDraft = LiveSnapDraft(freehandTool.draftBrush, freehandTool.draftColor, freehandTool.draftWidthScale, snapped)
        liveSnapLineStart = if (snapped.size == 2) snapped.point(0) else null
        pendingAntiGhostSettle = true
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
        rulerDragMode = 0; rulerP0Id = MotionEvent.INVALID_POINTER_ID; rulerP1Id = MotionEvent.INVALID_POINTER_ID
        pendingAntiGhostSettle = true
        syncFastInk()
        requestRedraw(null)
        onGuidesChanged?.invoke()
    }

    fun setSymmetryMode(next: SymmetryGuide.Mode) {
        if (next != SymmetryGuide.Mode.OFF && !symmetry.active && width > 0 && height > 0) {
            val cx = chromeInsets.left + (width - chromeInsets.left - chromeInsets.right) * 0.5
            val cy = chromeInsets.top + (height - chromeInsets.top - chromeInsets.bottom) * 0.5
            symmetry.axisX = camera.worldX(cx, cy)
            symmetry.axisY = camera.worldY(cx, cy)
        }
        symmetry.mode = next
        symmetryDragId = MotionEvent.INVALID_POINTER_ID
        pendingAntiGhostSettle = true
        syncFastInk()
        requestRedraw(null)
        onGuidesChanged?.invoke()
    }

    /** Cancel any transient gesture pointers (e.g., when an overlay opens or activity pauses). */
    fun cancelTransientGestures() {
        clearLiveSnap()
        activePointerId = MotionEvent.INVALID_POINTER_ID
        activeTool?.onCancel(); activeTool = null
        shapeStart = null; shapeEnd = null
        lassoPoly.clear()
        dragSelection = false; dragDx = 0.0; dragDy = 0.0
        rulerDragMode = 0; rulerP0Id = MotionEvent.INVALID_POINTER_ID; rulerP1Id = MotionEvent.INVALID_POINTER_ID
        symmetryDragId = MotionEvent.INVALID_POINTER_ID
        rulerLockedEdge = 0
        if (navActive) endNav()
    }

    /** Release BOOX/GPU resources once on permanent Activity destruction (not on view reparent). */
    fun releaseResources() {
        cancelTransientGestures()
        removeCallbacks(pacedRedrawRunnable)
        sceneNode.discardDisplayList()
        fastInk.release()
        renderer.clearGeometryCache()
    }

    fun clearSelection() {
        if (selectedIds.isNotEmpty() || dragSelection) {
            selectedIds.clear()
            dragSelection = false
            dragDx = 0.0; dragDy = 0.0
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
        val x0 = camera.screenX(sb.left + dragDx, sb.top + dragDy)
        val y0 = camera.screenY(sb.left + dragDx, sb.top + dragDy)
        val x1 = camera.screenX(sb.right + dragDx, sb.top + dragDy)
        val y1 = camera.screenY(sb.right + dragDx, sb.top + dragDy)
        val x2 = camera.screenX(sb.left + dragDx, sb.bottom + dragDy)
        val y2 = camera.screenY(sb.left + dragDx, sb.bottom + dragDy)
        val x3 = camera.screenX(sb.right + dragDx, sb.bottom + dragDy)
        val y3 = camera.screenY(sb.right + dragDx, sb.bottom + dragDy)
        return RectF(
            minOf(x0, x1, x2, x3),
            minOf(y0, y1, y2, y3),
            maxOf(x0, x1, x2, x3),
            maxOf(y0, y1, y2, y3),
        )
    }

    fun notifyExternalEdit(damage: WorldBounds? = document.lastDamageBounds) {
        sceneNodeDirty = true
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
        sceneNodeDirty = true
        onCameraChanged?.invoke()
        pendingAntiGhostSettle = true
        fastInk.onExternalSceneEdit(null)
        requestRedraw(null)
    }

    fun resetZoomAndRotation() {
        if (width <= 0 || height <= 0) return
        val cx = width * 0.5; val cy = height * 0.5
        val wx = camera.worldX(cx, cy); val wy = camera.worldY(cx, cy)
        camera.scale = 1.0; camera.angleRad = 0.0
        camera.left = wx - cx; camera.top = wy - cy
        sceneNodeDirty = true
        onCameraChanged?.invoke()
        pendingAntiGhostSettle = true
        fastInk.onExternalSceneEdit(null)
        requestRedraw(null)
    }

    fun syncFastInk() {
        fastInk.onToolStateChanged(toolState, camera, document, forceBypass = mustBypassRawInk())
    }

    /** Render the current document into a crisp standalone Bitmap for PNG export or thumbnails. */
    fun renderExportBitmap(maxDim: Int = 2400): Bitmap {
        val snap = document.snapshot()
        val b = snap.totalBounds()?.expand(28.0) ?: camera.visibleWorldBounds(width.coerceAtLeast(800), height.coerceAtLeast(600))
        val scale = minOf(maxDim / b.width.coerceAtLeast(1.0), maxDim / b.height.coerceAtLeast(1.0), 2.5).coerceAtLeast(0.05)
        val outW = (b.width * scale).roundToInt().coerceIn(80, maxDim)
        val outH = (b.height * scale).roundToInt().coerceIn(80, maxDim)
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val expCam = Camera(left = b.left, top = b.top, scale = scale)
        c.drawColor(toolState.paperTone.bgArgb)
        renderer.drawPaperPattern(c, expCam, outW, outH, toolState.paperTone, paperPattern)
        val byLayer = snap.objects.groupBy { it.layerId }
        for (layer in snap.layers) {
            if (!layer.visible) continue
            val items = byLayer[layer.id] ?: continue
            val alpha = (layer.opacity * 255f).roundToInt().coerceIn(0, 255)
            val saved = if (alpha < 255) c.saveLayerAlpha(0f, 0f, outW.toFloat(), outH.toFloat(), alpha) else -1
            try {
                for (obj in items) renderer.drawObject(c, obj, expCam, toolState.paperTone)
            } finally {
                if (saved >= 0) c.restoreToCount(saved)
            }
        }
        return bmp
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT >= 30) requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)
        // Restore viewReady & redraw on re-attach (e.g., after swapping Tool Rail Side where
        // dimensions stay identical so onSizeChanged does not re-fire).
        if (width > 0 && height > 0) {
            viewReady = true
            sceneNodeDirty = true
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
        viewReady = w > 0 && h > 0
        sceneNodeDirty = true
        requestRedraw(null)
        syncFastInk()
    }

    override fun onDetachedFromWindow() {
        viewReady = false
        removeCallbacks(pacedRedrawRunnable)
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
            activePointerId = MotionEvent.INVALID_POINTER_ID
            rulerDragMode = 0; rulerP0Id = MotionEvent.INVALID_POINTER_ID; rulerP1Id = MotionEvent.INVALID_POINTER_ID
            symmetryDragId = MotionEvent.INVALID_POINTER_ID
            if (activeTool != null) { activeTool?.onCancel(); activeTool = null }
        }

        // 1. Floating Ruler handle & 1-tap close (fingers or tap on ×)
        if (ruler.visible && activeTool == null && handleRulerTouch(event)) return true

        // 2. Symmetry handle & 1-tap close
        if (symmetry.active && activeTool == null && handleSymmetryTouch(event)) return true

        // 3. BOOX zero-flash raw ink path for eligible opaque stylus strokes (~15 ms!)
        if (activeTool == null && !navActive && !mustBypassRawInk() &&
            fastInk.dispatchTouch(event, toolState, camera, document, forceBypass = false)) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
                lastStylusUpMs = event.eventTime
            }
            return true
        }

        // 4. Two/three-finger Pan + Zoom + Spin + Tap Undo/Redo
        val allFingers = (0 until event.pointerCount).all { event.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER }
        if (activeTool == null && !dragSelection && shapeStart == null && lassoPoly.isEmpty() && allFingers) {
            handleFingerGesture(event)
            return true
        }

        // 5. Stylus (or single-finger when dragging selection) WYSIWYG tools
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val tt = event.getToolType(idx)
                val isStylus = tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER
                if (activePointerId == MotionEvent.INVALID_POINTER_ID && (isStylus || hasSelection)) {
                    if (navActive) endNav()
                    val sx = event.getX(idx).toDouble(); val sy = event.getY(idx).toDouble()
                    val wx = camera.worldX(sx, sy); val wy = camera.worldY(sx, sy)

                    // Dragging existing selection?
                    val sb = selectionBounds()
                    if (sb != null && sb.expand(16.0 / camera.scale).intersects(wx, wy, wx, wy)) {
                        activePointerId = event.getPointerId(idx)
                        dragSelection = true
                        dragStartWx = wx; dragStartWy = wy; dragDx = 0.0; dragDy = 0.0
                        fastInk.onWysiwygContactChanged(true, this)
                        return true
                    } else if (hasSelection && isStylus && mode != EditorMode.LASSO) {
                        clearSelection()
                    }
                    if (!isStylus) return true

                    activePointerId = event.getPointerId(idx)
                    val isEraser = mode == EditorMode.ERASER || toolState.eraserMode ||
                        tt == MotionEvent.TOOL_TYPE_ERASER || (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0

                    when {
                        isEraser -> {
                            activeTool = eraserTool
                            eraserTool.onDown(sampleFrom(event, idx), toolState, camera, document)?.let(::requestRedraw)
                        }
                        mode == EditorMode.LASSO -> {
                            lassoPoly.clear()
                            lassoPoly.add(sampleFrom(event, idx))
                            fastInk.onWysiwygContactChanged(true, this)
                            requestRedraw(null)
                        }
                        mode == EditorMode.SHAPE -> {
                            val pt = sampleFrom(event, idx)
                            shapeStart = pt; shapeEnd = pt
                            fastInk.onWysiwygContactChanged(true, this)
                            requestRedraw(null)
                        }
                        mode == EditorMode.TEXT -> {
                            activePointerId = MotionEvent.INVALID_POINTER_ID
                            onTextTap?.invoke(wx, wy)
                        }
                        else -> {
                            rulerLockedEdge = 0
                            clearLiveSnap()
                            activeTool = freehandTool
                            val pt = sampleFrom(event, idx, applyRuler = true)
                            fastInk.onWysiwygContactChanged(true, this)
                            freehandTool.onDown(pt, toolState, camera, document)?.let(::requestRedraw)
                            rescheduleGpuHoldSnap(event.getX(idx), event.getY(idx))
                        }
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val pi = event.findPointerIndex(activePointerId)
                if (pi < 0) return true
                when {
                    dragSelection -> {
                        val wx = camera.worldX(event.getX(pi).toDouble(), event.getY(pi).toDouble())
                        val wy = camera.worldY(event.getX(pi).toDouble(), event.getY(pi).toDouble())
                        dragDx = wx - dragStartWx; dragDy = wy - dragStartWy
                        scheduleInteractiveRedraw(null)
                    }
                    shapeStart != null -> {
                        shapeEnd = sampleFrom(event, pi)
                        scheduleInteractiveRedraw(null)
                    }
                    lassoPoly.isNotEmpty() -> {
                        lassoPoly.add(sampleFrom(event, pi))
                        scheduleInteractiveRedraw(null)
                    }
                    activeTool != null -> {
                        val tool = activeTool!!
                        val curSnap = liveSnapDraft
                        val lineStart = liveSnapLineStart
                        if (tool === freehandTool && curSnap != null) {
                            if (lineStart != null) {
                                val pt = sampleFrom(event, pi, applyRuler = false)
                                val updated = PackedSamples.from(listOf(lineStart, pt.copy(pressure = lineStart.pressure, tiltRad = 0f)))
                                liveSnapDraft = curSnap.copy(samples = updated)
                                scheduleInteractiveRedraw(null)
                            }
                            return true
                        }
                        var dmg: WorldBounds? = null
                        for (h in 0 until event.historySize) {
                            val pt = sampleFromHistory(event, pi, h, applyRuler = true)
                            tool.onMove(pt, toolState, camera, document)?.let {
                                dmg = dmg?.union(it) ?: it
                            }
                        }
                        val pt = sampleFrom(event, pi, applyRuler = true)
                        tool.onMove(pt, toolState, camera, document)?.let {
                            dmg = dmg?.union(it) ?: it
                        }
                        if (tool === freehandTool) rescheduleGpuHoldSnap(event.getX(pi), event.getY(pi))
                        if (dmg != null) scheduleInteractiveRedraw(if (symmetry.active) null else dmg)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(idx) != activePointerId) return true
                activePointerId = MotionEvent.INVALID_POINTER_ID
                lastStylusUpMs = event.eventTime
                when {
                    dragSelection -> {
                        dragSelection = false
                        fastInk.onWysiwygContactChanged(false, this)
                        val sb = selectionBounds()
                        if (sb != null && (abs(dragDx) > 0.5 || abs(dragDy) > 0.5)) {
                            val cx = (sb.left + sb.right) * 0.5; val cy = (sb.top + sb.bottom) * 0.5
                            if (document.transformObjects(selectedIds.toSet(), dragDx, dragDy, cx, cy)) {
                                sceneNodeDirty = true
                                onDocumentMutated?.invoke()
                            }
                        }
                        dragDx = 0.0; dragDy = 0.0
                        pendingAntiGhostSettle = true
                        requestRedraw(null)
                        onSelectionChanged?.invoke()
                    }
                    shapeStart != null -> {
                        val s = shapeStart!!; val e = sampleFrom(event, idx)
                        shapeStart = null; shapeEnd = null
                        fastInk.onWysiwygContactChanged(false, this)
                        val pts = ShapeGenerator.build(shapeKind, s, e, angleSnap)
                        if (pts.size >= 2) {
                            val batches = symmetry.mirrorBatches(PackedSamples.from(pts))
                            val worldScale = ProductBrush.worldScaleForZoom(toolState.widthScale, camera.scale)
                            document.addStrokeBatch(toolState.brush, toolState.color, worldScale, batches)
                            sceneNodeDirty = true
                            onDocumentMutated?.invoke()
                        }
                        pendingAntiGhostSettle = true
                        requestRedraw(null)
                    }
                    lassoPoly.isNotEmpty() -> {
                        lassoPoly.add(sampleFrom(event, idx))
                        fastInk.onWysiwygContactChanged(false, this)
                        val picked = LassoSelector.select(document, lassoPoly, tapTolerance = 16.0 / camera.scale)
                        lassoPoly.clear()
                        selectedIds.clear()
                        selectedIds.addAll(picked)
                        syncFastInk()
                        pendingAntiGhostSettle = true
                        requestRedraw(null)
                        onSelectionChanged?.invoke()
                    }
                    activeTool != null -> {
                        val tool = activeTool!!
                        activeTool = null
                        val pt = sampleFrom(event, idx, applyRuler = true)
                        rulerLockedEdge = 0
                        fastInk.onWysiwygContactChanged(false, this)
                        if (tool === freehandTool) {
                            val preSnapped = liveSnapDraft
                            clearLiveSnap()
                            val draftPts = freehandTool.draftPoints.toMutableList().apply { add(pt) }
                            val b = preSnapped?.brush ?: freehandTool.draftBrush
                            val col = preSnapped?.color ?: freehandTool.draftColor
                            val sc = preSnapped?.widthScale ?: freehandTool.draftWidthScale
                            freehandTool.onCancel()
                            if (preSnapped != null || draftPts.isNotEmpty()) {
                                val raw = if (draftPts.isNotEmpty()) PackedSamples.from(draftPts) else preSnapped!!.samples
                                val snapped = preSnapped?.samples ?: if (shapeRecognition) ShapeRecognizer.recognizeHoldSnap(raw, camera.scale) else null
                                val finalSamples = snapped ?: if (toolState.smoothing > 0.01f && raw.size >= 4) raw.smoothed(toolState.smoothing) else raw
                                if (symmetry.active) {
                                    document.addStrokeBatch(b, col, sc, symmetry.mirrorBatches(finalSamples))
                                    sceneNodeDirty = true
                                    onDocumentMutated?.invoke()
                                    if (snapped != null) pendingAntiGhostSettle = true
                                    requestRedraw(null)
                                } else {
                                    val added = document.addStroke(b, col, sc, finalSamples)
                                    if (added != null) {
                                        sceneNodeDirty = true
                                        onDocumentMutated?.invoke()
                                    }
                                    val dmg = added?.bounds?.union(WorldBounds.ofPoints(raw, b.maxRadius(sc))) ?: added?.bounds
                                    if (snapped != null) pendingAntiGhostSettle = true
                                    requestRedraw(dmg)
                                    syncFastInk()
                                }
                            } else {
                                requestRedraw(null)
                            }
                        } else {
                            val before = document.revision
                            val dmg = tool.onUp(pt, toolState, camera, document)
                            if (document.revision != before) {
                                sceneNodeDirty = true
                                onDocumentMutated?.invoke()
                            }
                            requestRedraw(dmg)
                            syncFastInk()
                        }
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                activeTool?.onCancel(); activeTool = null
                fastInk.onWysiwygContactChanged(false, this)
                shapeStart = null; shapeEnd = null
                lassoPoly.clear()
                dragSelection = false; dragDx = 0.0; dragDy = 0.0
                rulerLockedEdge = 0
                if (navActive) endNav()
                requestRedraw(null)
            }
        }
        return true
    }

    // ── Ruler & Symmetry Gesture Handlers ─────────────────────────────────────

    private fun handleRulerTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val d = resources.displayMetrics.density
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val sx = event.getX(0).toDouble(); val sy = event.getY(0).toDouble()
                if (ruler.hitTestClose(sx, sy, 28.0 * d)) {
                    ruler.visible = false
                    pendingAntiGhostSettle = true
                    syncFastInk(); requestRedraw(null); onGuidesChanged?.invoke()
                    return true
                }
                if (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER && ruler.hitTestBody(sx, sy)) {
                    rulerDragMode = 1; rulerP0Id = event.getPointerId(0); rulerP0X = sx; rulerP0Y = sy
                    fastInk.onWysiwygContactChanged(true, this)
                    return true
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount == 2 && event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER &&
                    event.getToolType(1) == MotionEvent.TOOL_TYPE_FINGER) {
                    val x0 = event.getX(0).toDouble(); val y0 = event.getY(0).toDouble()
                    val x1 = event.getX(1).toDouble(); val y1 = event.getY(1).toDouble()
                    if (rulerDragMode != 0 || ruler.hitTestBody(x0, y0) || ruler.hitTestBody(x1, y1)) {
                        rulerDragMode = 2
                        rulerP0Id = event.getPointerId(0); rulerP0X = x0; rulerP0Y = y0
                        rulerP1Id = event.getPointerId(1); rulerP1X = x1; rulerP1Y = y1
                        fastInk.onWysiwygContactChanged(true, this)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (rulerDragMode == 1) {
                    val i0 = event.findPointerIndex(rulerP0Id)
                    if (i0 >= 0) {
                        val nx = event.getX(i0).toDouble(); val ny = event.getY(i0).toDouble()
                        ruler.translate(nx - rulerP0X, ny - rulerP0Y)
                        rulerP0X = nx; rulerP0Y = ny
                        scheduleInteractiveRedraw(null)
                    }
                    return true
                } else if (rulerDragMode == 2) {
                    val i0 = event.findPointerIndex(rulerP0Id); val i1 = event.findPointerIndex(rulerP1Id)
                    if (i0 >= 0 && i1 >= 0) {
                        val nx0 = event.getX(i0).toDouble(); val ny0 = event.getY(i0).toDouble()
                        val nx1 = event.getX(i1).toDouble(); val ny1 = event.getY(i1).toDouble()
                        ruler.transformTwoFinger(rulerP0X, rulerP0Y, rulerP1X, rulerP1Y, nx0, ny0, nx1, ny1, snap15 = angleSnap)
                        rulerP0X = nx0; rulerP0Y = ny0; rulerP1X = nx1; rulerP1Y = ny1
                        scheduleInteractiveRedraw(null)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (rulerDragMode != 0) {
                    val liftedId = event.getPointerId(event.actionIndex)
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                        liftedId == rulerP0Id || liftedId == rulerP1Id || event.pointerCount <= 2) {
                        rulerDragMode = 0; rulerP0Id = MotionEvent.INVALID_POINTER_ID; rulerP1Id = MotionEvent.INVALID_POINTER_ID
                        fastInk.onWysiwygContactChanged(false, this)
                        pendingAntiGhostSettle = true
                        requestRedraw(null)
                    }
                    return true
                }
            }
        }
        return false
    }

    private fun handleSymmetryTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val d = resources.displayMetrics.density
        val minHx = chromeInsets.left + 48.0 * d
        val maxHx = (width - chromeInsets.right - 64.0 * d).coerceAtLeast(minHx)
        val minHy = chromeInsets.top + 48.0 * d
        val maxHy = (height - chromeInsets.bottom - 48.0 * d).coerceAtLeast(minHy)
        val hx = camera.screenX(symmetry.axisX, symmetry.axisY).toDouble().coerceIn(minHx, maxHx)
        val hy = camera.screenY(symmetry.axisX, symmetry.axisY).toDouble().coerceIn(minHy, maxHy)
        val closeX = hx + 36.0 * d
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val sx = event.getX(0).toDouble(); val sy = event.getY(0).toDouble()
                if (hypot(sx - closeX, sy - hy) <= 28.0 * d) {
                    symmetry.mode = SymmetryGuide.Mode.OFF
                    symmetryDragId = MotionEvent.INVALID_POINTER_ID
                    pendingAntiGhostSettle = true
                    syncFastInk(); requestRedraw(null); onGuidesChanged?.invoke()
                    return true
                }
                if (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER && hypot(sx - hx, sy - hy) <= 28.0 * d) {
                    symmetryDragId = event.getPointerId(0)
                    fastInk.onWysiwygContactChanged(true, this)
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (symmetryDragId != MotionEvent.INVALID_POINTER_ID) {
                    val i = event.findPointerIndex(symmetryDragId)
                    if (i >= 0) {
                        symmetry.axisX = camera.worldX(event.getX(i).toDouble(), event.getY(i).toDouble())
                        symmetry.axisY = camera.worldY(event.getX(i).toDouble(), event.getY(i).toDouble())
                        scheduleInteractiveRedraw(null)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (symmetryDragId != MotionEvent.INVALID_POINTER_ID) {
                    if (action != MotionEvent.ACTION_POINTER_UP || event.getPointerId(event.actionIndex) == symmetryDragId) {
                        symmetryDragId = MotionEvent.INVALID_POINTER_ID
                        fastInk.onWysiwygContactChanged(false, this)
                        pendingAntiGhostSettle = true
                        requestRedraw(null)
                    }
                    return true
                }
            }
        }
        return false
    }

    // ── Two-Finger Pan, Pinch-Zoom, Spin Rotation + Tap Undo/Redo ─────────────

    private fun handleFingerGesture(event: MotionEvent) {
        val action = event.actionMasked
        val d = resources.displayMetrics.density
        for (i in 0 until event.pointerCount) {
            if (event.getTouchMajor(i) >= 48f * d) {
                tapCountMax = 0
                if (navActive) endNav()
                return
            }
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                tapCountMax = 1; tapStartMs = event.eventTime; tapMoved = false
                tapStartX = event.getX(0); tapStartY = event.getY(0)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                tapCountMax = maxOf(tapCountMax, event.pointerCount)
                if (event.pointerCount == 2 && !navActive) {
                    navP0Id = event.getPointerId(0); navP1Id = event.getPointerId(1)
                    val x0 = event.getX(0).toDouble(); val y0 = event.getY(0).toDouble()
                    val x1 = event.getX(1).toDouble(); val y1 = event.getY(1).toDouble()
                    navLastCx = (x0 + x1) * 0.5; navLastCy = (y0 + y1) * 0.5
                    navLastDist = hypot(x1 - x0, y1 - y0).coerceAtLeast(1.0)
                    navLastAngle = atan2(y1 - y0, x1 - x0)
                    navAccumAngle = 0.0
                    navRawAngleRad = camera.angleRad
                    navRotationUnlocked = abs(camera.angleRad) > 0.01
                    navRenderedCam = null
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && !navActive) {
                    if (hypot((event.getX(0) - tapStartX).toDouble(), (event.getY(0) - tapStartY).toDouble()) > 16.0 * d) {
                        tapMoved = true
                    }
                } else if (event.pointerCount >= 2) {
                    val i0 = event.findPointerIndex(navP0Id); val i1 = event.findPointerIndex(navP1Id)
                    if (i0 >= 0 && i1 >= 0) {
                        val x0 = event.getX(i0).toDouble(); val y0 = event.getY(i0).toDouble()
                        val x1 = event.getX(i1).toDouble(); val y1 = event.getY(i1).toDouble()
                        val cx = (x0 + x1) * 0.5; val cy = (y0 + y1) * 0.5
                        val dist = hypot(x1 - x0, y1 - y0).coerceAtLeast(1.0)
                        val ang = atan2(y1 - y0, x1 - x0)
                        var dAng = ang - navLastAngle
                        while (dAng > PI) dAng -= 2.0 * PI
                        while (dAng < -PI) dAng += 2.0 * PI

                        val moveDelta = hypot(cx - navLastCx, cy - navLastCy)
                        val distDelta = abs(dist - navLastDist)
                        if (!navActive && (moveDelta > 9.0 * d || distDelta > 9.0 * d || abs(dAng) > 0.06)) {
                            tapMoved = true
                            beginNav()
                        }
                        if (navActive) {
                            if (dist >= 32.0 * d) {
                                camera.panScreen(cx - navLastCx, cy - navLastCy)
                                val factor = (dist / navLastDist).coerceIn(0.5, 2.0)
                                val appliedRot = if (rotationLocked) 0.0 else {
                                    navAccumAngle += dAng
                                    if (!navRotationUnlocked && abs(navAccumAngle) > Math.toRadians(4.0)) {
                                        navRotationUnlocked = true
                                        navRawAngleRad = camera.angleRad
                                    }
                                    if (navRotationUnlocked) {
                                        navRawAngleRad += dAng
                                        val q = (navRawAngleRad / (PI * 0.5)).roundToInt() * (PI * 0.5)
                                        val snapped = if (abs(navRawAngleRad - q) < Math.toRadians(3.0)) q else navRawAngleRad
                                        val target = if (abs(snapped) < 1e-4) 0.0 else snapped
                                        target - camera.angleRad
                                    } else 0.0
                                }
                                camera.zoomAround(cx, cy, factor, appliedRot)
                                if (abs(camera.angleRad) < 1e-4) camera.angleRad = 0.0
                                scheduleInteractiveRedraw(null)
                            }
                            navLastCx = cx; navLastCy = cy; navLastDist = dist; navLastAngle = ang
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (navActive) {
                    val liftedId = event.getPointerId(event.actionIndex)
                    if (liftedId == navP0Id || liftedId == navP1Id || event.pointerCount <= 2) {
                        endNav()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                val dur = event.eventTime - tapStartMs
                val afterStylus = event.eventTime - lastStylusUpMs
                if (!navActive && !tapMoved && dur < 320L && afterStylus > 250L) {
                    when (tapCountMax) {
                        2 -> onTwoFingerUndo?.invoke()
                        3 -> onThreeFingerRedo?.invoke()
                    }
                }
                tapCountMax = 0
                if (navActive) endNav()
            }
            MotionEvent.ACTION_CANCEL -> {
                tapCountMax = 0
                if (navActive) endNav()
            }
        }
    }

    private fun scheduleInteractiveRedraw(bounds: WorldBounds?) {
        if (!viewReady) return
        if (bounds == null) {
            dirtyFull = true
        } else if (!dirtyFull) {
            val r = projectBounds(bounds)
            if (!r.isEmpty) dirtyRect.union(r)
        }
        // Unified 30 Hz (32 ms) E Ink frame pacing across ALL continuous canvas gestures so
        // frames never pile up behind BOOX's physical EPD refresh controller!
        val now = android.os.SystemClock.uptimeMillis()
        val elapsed = now - lastPacedRedrawMs
        if (elapsed >= EINK_FRAME_PACE_MS) {
            removeCallbacks(pacedRedrawRunnable)
            pacedRedrawPending = false
            lastPacedRedrawMs = now
            invalidate()
        } else if (!pacedRedrawPending) {
            pacedRedrawPending = true
            postDelayed(pacedRedrawRunnable, EINK_FRAME_PACE_MS - elapsed)
        }
    }

    private fun beginNav() {
        navActive = true
        navStartCam = camera.copy()
        lastPacedRedrawMs = 0L
        fastInk.onNavigationChanged(true, this)
        scheduleInteractiveRedraw(null)
    }

    private fun endNav() {
        navActive = false
        removeCallbacks(pacedRedrawRunnable)
        pacedRedrawPending = false
        navP0Id = MotionEvent.INVALID_POINTER_ID
        navP1Id = MotionEvent.INVALID_POINTER_ID
        navStartCam = null
        // Cardinal 0/90/180/270 deg magnetic snap happens live during ACTION_MOVE (never on lift).
        // If the unrendered tail delta in the final <32 ms of finger lift is tiny capacitive
        // pad-roll jitter, lock onto the exact last rendered frame so the canvas NEVER shifts
        // after you let go.
        val lastDrawn = navRenderedCam
        navRenderedCam = null
        if (lastDrawn != null && width > 0 && height > 0) {
            val cx = width * 0.5; val cy = height * 0.5
            val oldWx = lastDrawn.worldX(cx, cy); val oldWy = lastDrawn.worldY(cx, cy)
            val shiftPx = hypot(
                (camera.screenX(oldWx, oldWy) - cx).toDouble(),
                (camera.screenY(oldWx, oldWy) - cy).toDouble(),
            )
            val scaleRatio = abs(camera.scale / lastDrawn.scale - 1.0)
            val angleDelta = abs(camera.angleRad - lastDrawn.angleRad)
            val d = resources.displayMetrics.density
            if (shiftPx < 8.0 * d && scaleRatio < 0.02 && angleDelta < Math.toRadians(1.2)) {
                camera.left = lastDrawn.left
                camera.top = lastDrawn.top
                camera.scale = lastDrawn.scale
                camera.angleRad = lastDrawn.angleRad
            }
        }
        onCameraChanged?.invoke()
        sceneNodeDirty = true
        pendingAntiGhostSettle = true
        fastInk.onNavigationChanged(false, this)
        requestRedraw(null)
    }

    private fun ensureSceneNodeRecorded(hidden: Set<Long>) {
        val docHash = System.identityHashCode(document)
        val needsRecord = sceneNodeDirty || !sceneNode.hasDisplayList() ||
            docHash != sceneNodeDocHash || document.revision != sceneNodeRev ||
            hidden.size != sceneNodeHiddenCount || hidden.isNotEmpty()
        if (!needsRecord) return
        sceneNode.setPosition(0, 0, width, height)
        sceneNode.setUseCompositingLayer(width <= 4096 && height <= 4096, null)
        val rec = sceneNode.beginRecording(width, height)
        try {
            renderer.drawScene(rec, camera, width, height, document, toolState.paperTone, paperPattern, hidden)
        } finally {
            sceneNode.endRecording()
        }
        sceneNodeDirty = hidden.isNotEmpty()
        sceneNodeDocHash = docHash
        sceneNodeRev = document.revision
        sceneNodeHiddenCount = hidden.size
    }

    private fun sampleFrom(e: MotionEvent, pointerIdx: Int, applyRuler: Boolean = false): InputPoint {
        var sx = e.getX(pointerIdx).toDouble()
        var sy = e.getY(pointerIdx).toDouble()
        if (applyRuler && ruler.visible) {
            val proj = ruler.projectStylus(sx, sy, rulerLockedEdge, 26.0 * resources.displayMetrics.density)
            if (proj != null) {
                if (rulerLockedEdge == 0) rulerLockedEdge = proj.edgeSign
                sx = proj.sx; sy = proj.sy
            }
        }
        val rawP = e.getPressure(pointerIdx).coerceIn(0f, 1f)
        val tilt = e.getAxisValue(MotionEvent.AXIS_TILT, pointerIdx).coerceIn(0f, 1.57f)
        return InputPoint(camera.worldX(sx, sy), camera.worldY(sx, sy), e.eventTime, toolState.pressureFeel.calibrate(rawP, toolState.stylusProfile), tilt)
    }

    private fun sampleFromHistory(e: MotionEvent, pointerIdx: Int, histIdx: Int, applyRuler: Boolean = false): InputPoint {
        var sx = e.getHistoricalX(pointerIdx, histIdx).toDouble()
        var sy = e.getHistoricalY(pointerIdx, histIdx).toDouble()
        if (applyRuler && ruler.visible) {
            val proj = ruler.projectStylus(sx, sy, rulerLockedEdge, 26.0 * resources.displayMetrics.density)
            if (proj != null) {
                if (rulerLockedEdge == 0) rulerLockedEdge = proj.edgeSign
                sx = proj.sx; sy = proj.sy
            }
        }
        val rawP = e.getHistoricalPressure(pointerIdx, histIdx).coerceIn(0f, 1f)
        val tilt = e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointerIdx, histIdx).coerceIn(0f, 1.57f)
        return InputPoint(camera.worldX(sx, sy), camera.worldY(sx, sy), e.getHistoricalEventTime(histIdx), toolState.pressureFeel.calibrate(rawP, toolState.stylusProfile), tilt)
    }

    fun requestRedraw(bounds: WorldBounds?) {
        if (!viewReady) return
        removeCallbacks(pacedRedrawRunnable)
        pacedRedrawPending = false
        if (bounds == null) {
            dirtyFull = true
        } else if (!dirtyFull) {
            val r = projectBounds(bounds)
            if (!r.isEmpty) dirtyRect.union(r)
        }
        invalidate()
    }

    private fun projectBounds(b: WorldBounds): Rect {
        val x0 = camera.screenX(b.left, b.top); val y0 = camera.screenY(b.left, b.top)
        val x1 = camera.screenX(b.right, b.top); val y1 = camera.screenY(b.right, b.top)
        val x2 = camera.screenX(b.left, b.bottom); val y2 = camera.screenY(b.left, b.bottom)
        val x3 = camera.screenX(b.right, b.bottom); val y3 = camera.screenY(b.right, b.bottom)
        val pad = 4f
        val r = Rect(
            floor(minOf(x0, x1, x2, x3) - pad).toInt(),
            floor(minOf(y0, y1, y2, y3) - pad).toInt(),
            ceil(maxOf(x0, x1, x2, x3) + pad).toInt(),
            ceil(maxOf(y0, y1, y2, y3) + pad).toInt(),
        )
        if (!r.intersect(0, 0, width, height)) r.setEmpty()
        return r
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val reqRect = if (dirtyFull) null else if (!dirtyRect.isEmpty) Rect(dirtyRect) else null
        dirtyFull = false
        dirtyRect.setEmpty()

        if (navActive) {
            // Direct GPU vector draw with world-space cached paths: zero CPU bitmaps, zero
            // octaves, zero eviction — EVERY stroke stays crisp and visible at any zoom/rotation!
            renderer.drawScene(canvas, camera, width, height, document, toolState.paperTone, paperPattern)
            navRenderedCam = camera.copy()
            fastInk.onNavigationFrame(this)
            return
        }

        val hidden = if (dragSelection) selectedIds else eraserTool.pendingRemovedIds
        if (canvas.isHardwareAccelerated) {
            ensureSceneNodeRecorded(hidden)
            canvas.drawRenderNode(sceneNode)
        } else {
            renderer.drawScene(canvas, camera, width, height, document, toolState.paperTone, paperPattern, hidden)
        }
        drawOverlaysAndDrafts(canvas)

        val settle = pendingAntiGhostSettle
        pendingAntiGhostSettle = false
        val activeInteractive = activeTool != null || liveSnapDraft != null || shapeStart != null || lassoPoly.isNotEmpty() ||
            dragSelection || rulerDragMode != 0 || symmetryDragId != MotionEvent.INVALID_POINTER_ID
        fastInk.onWysiwygFramePosted(
            this,
            reqRect,
            activeContact = activeInteractive,
            clearGhosting = settle,
        )
    }

    private fun drawOverlaysAndDrafts(canvas: Canvas) {
        val d = resources.displayMetrics.density

        // 1. Dragged selection preview
        if (dragSelection && selectedIds.isNotEmpty()) {
            for (obj in document.objects) {
                if (obj.id in selectedIds) {
                    renderer.drawObject(canvas, obj.translated(dragDx, dragDy), camera, toolState.paperTone)
                }
            }
        }

        // 2. Live Freehand (or live hold-snapped shape preview while pen is still down!)
        val snap = liveSnapDraft
        if (snap != null) {
            for (batch in symmetry.mirrorBatches(snap.samples)) {
                renderer.drawStroke(canvas, batch, snap.brush, snap.color, snap.widthScale, camera, toolState.paperTone)
            }
        } else if (freehandTool.active) {
            val pts = freehandTool.draftPoints
            if (symmetry.active) {
                for (batch in symmetry.mirrorBatches(PackedSamples.from(pts))) {
                    renderer.drawStroke(canvas, batch, freehandTool.draftBrush, freehandTool.draftColor, freehandTool.draftWidthScale, camera, toolState.paperTone)
                }
            } else {
                renderer.drawDraft(canvas, pts, freehandTool.draftBrush, freehandTool.draftColor, freehandTool.draftWidthScale, camera, toolState.paperTone)
            }
        }

        // 3. Live Shape preview + length/angle readout
        val sStart = shapeStart; val sEnd = shapeEnd
        if (sStart != null && sEnd != null) {
            val pts = ShapeGenerator.build(shapeKind, sStart, sEnd, angleSnap)
            if (pts.size >= 2) {
                val worldScale = ProductBrush.worldScaleForZoom(toolState.widthScale, camera.scale)
                for (batch in symmetry.mirrorBatches(PackedSamples.from(pts))) {
                    renderer.drawStroke(canvas, batch, toolState.brush, toolState.color, worldScale, camera, toolState.paperTone)
                }
                val dx = sEnd.x - sStart.x; val dy = sEnd.y - sStart.y
                val len = hypot(dx, dy)
                if (len > 12.0) {
                    val deg = ((-Math.toDegrees(atan2(dy, dx))).roundToInt() + 360) % 180
                    val label = "$deg° · ${len.roundToInt()} px"
                    val mx = camera.screenX((sStart.x + sEnd.x) * 0.5, (sStart.y + sEnd.y) * 0.5)
                    val my = camera.screenY((sStart.x + sEnd.x) * 0.5, (sStart.y + sEnd.y) * 0.5) - 20f * d
                    drawBadge(canvas, mx, my, label, d)
                }
            }
        }

        // 4. Lasso trail
        if (lassoPoly.size >= 2) {
            val p = Path()
            p.moveTo(camera.screenX(lassoPoly[0].x, lassoPoly[0].y), camera.screenY(lassoPoly[0].x, lassoPoly[0].y))
            for (i in 1 until lassoPoly.size) {
                p.lineTo(camera.screenX(lassoPoly[i].x, lassoPoly[i].y), camera.screenY(lassoPoly[i].x, lassoPoly[i].y))
            }
            guideDashPaint.strokeWidth = 2f * d
            canvas.drawPath(p, guideDashPaint)
        }

        // 5. Selection bounding box
        val sb = selectionBounds()
        if (sb != null) {
            val l = camera.screenX(sb.left + dragDx, sb.top + dragDy)
            val t = camera.screenY(sb.left + dragDx, sb.top + dragDy)
            val r = camera.screenX(sb.right + dragDx, sb.bottom + dragDy)
            val b = camera.screenY(sb.right + dragDx, sb.bottom + dragDy)
            val box = RectF(minOf(l, r) - 8f * d, minOf(t, b) - 8f * d, maxOf(l, r) + 8f * d, maxOf(t, b) + 8f * d)
            guideDashPaint.strokeWidth = 1.8f * d
            canvas.drawRect(box, guideDashPaint)
        }

        // 6. Symmetry Guide axes & handle (projected through camera so mirror plane matches rotation!)
        if (symmetry.active) {
            val sx = camera.screenX(symmetry.axisX, symmetry.axisY)
            val sy = camera.screenY(symmetry.axisX, symmetry.axisY)
            val span = (hypot(width.toDouble(), height.toDouble()) / camera.scale.coerceAtLeast(0.05)) * 1.5
            guideDashPaint.strokeWidth = 1.6f * d
            if (symmetry.mode == SymmetryGuide.Mode.VERTICAL || symmetry.mode == SymmetryGuide.Mode.QUADRANT) {
                canvas.drawLine(
                    camera.screenX(symmetry.axisX, symmetry.axisY - span),
                    camera.screenY(symmetry.axisX, symmetry.axisY - span),
                    camera.screenX(symmetry.axisX, symmetry.axisY + span),
                    camera.screenY(symmetry.axisX, symmetry.axisY + span),
                    guideDashPaint,
                )
            }
            if (symmetry.mode == SymmetryGuide.Mode.HORIZONTAL || symmetry.mode == SymmetryGuide.Mode.QUADRANT) {
                canvas.drawLine(
                    camera.screenX(symmetry.axisX - span, symmetry.axisY),
                    camera.screenY(symmetry.axisX - span, symmetry.axisY),
                    camera.screenX(symmetry.axisX + span, symmetry.axisY),
                    camera.screenY(symmetry.axisX + span, symmetry.axisY),
                    guideDashPaint,
                )
            }
            val minHx = chromeInsets.left + 48f * d
            val maxHx = (width - chromeInsets.right - 64f * d).coerceAtLeast(minHx)
            val minHy = chromeInsets.top + 48f * d
            val maxHy = (height - chromeInsets.bottom - 48f * d).coerceAtLeast(minHy)
            val hx = sx.coerceIn(minHx, maxHx)
            val hy = sy.coerceIn(minHy, maxHy)
            guideStrokePaint.strokeWidth = 1.8f * d
            canvas.drawCircle(hx, hy, 14f * d, guideFillPaint)
            canvas.drawCircle(hx, hy, 14f * d, guideStrokePaint)
            guideTextPaint.textSize = 11f * d
            canvas.drawText("✥", hx, hy + 4f * d, guideTextPaint)
            val cx = hx + 36f * d
            canvas.drawCircle(cx, hy, 13f * d, guideFillPaint)
            canvas.drawCircle(cx, hy, 13f * d, guideStrokePaint)
            canvas.drawText("×", cx, hy + 4f * d, guideTextPaint)
        }

        // 7. Floating Industrial-Design Straightedge Ruler
        if (ruler.visible) {
            canvas.save()
            canvas.translate(ruler.centerX.toFloat(), ruler.centerY.toFloat())
            canvas.rotate(Math.toDegrees(ruler.angleRad).toFloat())
            val rect = RectF(-ruler.halfLength.toFloat(), -ruler.halfWidth.toFloat(), ruler.halfLength.toFloat(), ruler.halfWidth.toFloat())
            guideFillPaint.color = Color.argb(238, 255, 255, 255)
            canvas.drawRoundRect(rect, 6f * d, 6f * d, guideFillPaint)
            guideFillPaint.color = Color.WHITE
            guideStrokePaint.strokeWidth = 1.8f * d
            canvas.drawRoundRect(rect, 6f * d, 6f * d, guideStrokePaint)
            // Tick marks along top & bottom edges
            val step = 12f * d
            var x = -ruler.halfLength.toFloat() + step
            var idx = 1
            guideStrokePaint.strokeWidth = 1.1f * d
            while (x < ruler.halfLength.toFloat() - step) {
                val tick = if (idx % 5 == 0) 9f * d else 5f * d
                canvas.drawLine(x, -ruler.halfWidth.toFloat(), x, -ruler.halfWidth.toFloat() + tick, guideStrokePaint)
                canvas.drawLine(x, ruler.halfWidth.toFloat(), x, ruler.halfWidth.toFloat() - tick, guideStrokePaint)
                x += step; idx++
            }
            // Angle readout at center + 1-tap × close pill
            val deg = ((Math.toDegrees(ruler.angleRad).roundToInt() % 180) + 180) % 180
            guideTextPaint.textSize = 12f * d
            guideTextPaint.isFakeBoldText = true
            canvas.drawText("$deg°", 0f, 4.5f * d, guideTextPaint)
            val closeOffset = (ruler.halfLength * 0.42).toFloat()
            guideStrokePaint.strokeWidth = 1.6f * d
            canvas.drawCircle(closeOffset, 0f, 13f * d, guideFillPaint)
            canvas.drawCircle(closeOffset, 0f, 13f * d, guideStrokePaint)
            canvas.drawText("×", closeOffset, 4.5f * d, guideTextPaint)
            canvas.restore()
        }
    }

    private fun drawBadge(canvas: Canvas, cx: Float, cy: Float, text: String, d: Float) {
        guideTextPaint.textSize = 11.5f * d
        guideTextPaint.isFakeBoldText = true
        val tw = guideTextPaint.measureText(text)
        val rect = RectF(cx - tw * 0.5f - 10f * d, cy - 12f * d, cx + tw * 0.5f + 10f * d, cy + 10f * d)
        canvas.drawRoundRect(rect, 11f * d, 11f * d, guideFillPaint)
        guideStrokePaint.strokeWidth = 1.4f * d
        canvas.drawRoundRect(rect, 11f * d, 11f * d, guideStrokePaint)
        canvas.drawText(text, cx, cy + 3.5f * d, guideTextPaint)
    }

    companion object {
        private const val EINK_FRAME_PACE_MS = 32L // ~30 Hz physical EPD ceiling
    }
}
