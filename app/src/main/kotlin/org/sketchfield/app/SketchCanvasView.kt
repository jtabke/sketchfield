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
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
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
import org.sketchfield.platform.android.MarkerDraftBuffer
import org.sketchfield.platform.android.StrokeRenderer
import org.sketchfield.platform.android.TiledSceneCache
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
import org.sketchfield.v2.tools.SymmetryGuide
import org.sketchfield.v2.tools.ToolState

/** Active top-level canvas interaction mode. */
enum class EditorMode { DRAW, ERASER, LASSO, SHAPE, TEXT }

/**
 * Clean v2 SurfaceView canvas combining:
 * - Zero-flash BOOX TouchHelper raw ink (~15 ms) for opaque brushes on white paper
 * - O(1) 512x512 TiledSceneCache + regional ANIMATION_QUALITY updates for Copic Marker, White highlights, & Tilt Pencil
 * - Instant snapshot-blitted 2-finger Pan + Pinch-Zoom + Canvas Spin (with 5° deadzone, 90° snap, and post-nav anti-ghosting settle!)
 * - Clean product-sketching tools: Lasso Select & Move, Shapes, Floating Ruler, Symmetry Mirror, and Text Callouts.
 */
class SketchCanvasView(
    context: Context,
    private val fastInk: FastInkBridge,
) : SurfaceView(context), SurfaceHolder.Callback {

    val camera = Camera()
    val renderer = StrokeRenderer()
    val tileCache = TiledSceneCache(renderer)
    val ruler = RulerGuide()
    val symmetry = SymmetryGuide()

    private val freehandTool = FreehandTool()
    private val eraserTool = EraserTool()
    private val markerDraft = MarkerDraftBuffer()

    var mode: EditorMode = EditorMode.DRAW
        set(value) {
            if (field != value) {
                field = value
                if (value != EditorMode.LASSO) clearSelection()
                syncFastInk()
                requestRedraw(null)
            }
        }

    var shapeKind: ShapeKind = ShapeKind.LINE
    var angleSnap: Boolean = true
    var rotationLocked: Boolean = false

    var document: SceneDocument = SceneDocument()
        set(value) {
            field = value
            selectedIds.clear()
            tileCache.clear()
            fastInk.onExternalSceneEdit(null)
            requestRedraw(null)
            syncFastInk()
        }

    var toolState: ToolState = ToolState()
        set(value) {
            val toneChanged = field.paperTone != value.paperTone
            field = value
            if (toneChanged) {
                tileCache.clear()
                requestRedraw(null)
            }
            syncFastInk()
        }

    var paperPattern: PaperPattern = PaperPattern.NONE
        set(value) {
            if (field != value) {
                field = value
                tileCache.clear()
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

    private var surfaceReady = false
    private var activeTool: CanvasTool? = null
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var rulerLockedEdge = 0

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
    private var navRotationUnlocked = false
    private var navSnapshot: Bitmap? = null
    private var navStartCam: Camera? = null
    private val navMatrix = Matrix()
    private val navPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var pendingAntiGhostSettle = false

    // Multi-finger tap Undo / Redo
    private var tapCountMax = 0
    private var tapStartMs = 0L
    private var tapMoved = false
    private var tapStartX = 0f; private var tapStartY = 0f
    private var lastStylusUpMs = 0L

    private var frameQueued = false
    private var dirtyFull = true
    private val dirtyRect = Rect()
    private var lastImmediateRenderMs = 0L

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

    private val postFrame = Runnable {
        frameQueued = false
        renderSurface()
    }

    init {
        holder.setFormat(PixelFormat.RGBA_8888)
        holder.addCallback(this)
        fastInk.bind(this, object : FastInkBridge.Callbacks {
            override fun onRawStrokeCommitted(brush: ProductBrush, color: PaletteColor, widthScale: Float, samples: PackedSamples) {
                val added = document.addStroke(brush, color, widthScale, samples)
                if (added != null) {
                    tileCache.invalidate(added.bounds)
                    onDocumentMutated?.invoke()
                }
            }

            override fun onRequestRepaint(bounds: WorldBounds?) {
                requestRedraw(bounds)
            }
        })
    }

    private fun mustBypassRawInk(): Boolean =
        mode != EditorMode.DRAW || ruler.visible || symmetry.active || hasSelection

    fun onHostResumed(resumed: Boolean) = fastInk.onResumed(resumed)
    fun onOverlayVisible(visible: Boolean) = fastInk.onOverlayVisible(visible)
    fun fullRefresh() = fastInk.fullRefresh(this)

    fun toggleRuler() {
        if (!ruler.visible && width > 0 && height > 0) ruler.reset(width, height, resources.displayMetrics.density)
        ruler.visible = !ruler.visible
        syncFastInk()
        requestRedraw(null)
        onGuidesChanged?.invoke()
    }

    fun setSymmetryMode(next: SymmetryGuide.Mode) {
        if (next != SymmetryGuide.Mode.OFF && !symmetry.active && width > 0 && height > 0) {
            symmetry.axisX = camera.worldX(width * 0.5, height * 0.5)
            symmetry.axisY = camera.worldY(width * 0.5, height * 0.5)
        }
        symmetry.mode = next
        syncFastInk()
        requestRedraw(null)
        onGuidesChanged?.invoke()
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

    fun notifyExternalEdit(damage: WorldBounds? = document.lastDamageBounds) {
        tileCache.invalidate(damage)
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
        onCameraChanged?.invoke()
        pendingAntiGhostSettle = true
        fastInk.onExternalSceneEdit(null)
        requestRedraw(null)
    }

    fun syncFastInk() {
        fastInk.onToolStateChanged(toolState, camera, document, forceBypass = mustBypassRawInk())
    }

    /** Render the current document into a crisp standalone Bitmap for PNG export. */
    fun renderExportBitmap(maxDim: Int = 2400): Bitmap {
        val snap = document.snapshot()
        val b = snap.totalBounds()?.expand(28.0) ?: camera.visibleWorldBounds(width.coerceAtLeast(800), height.coerceAtLeast(600))
        val scale = minOf(maxDim / b.width.coerceAtLeast(1.0), maxDim / b.height.coerceAtLeast(1.0), 2.5).coerceAtLeast(0.5)
        val outW = (b.width * scale).roundToInt().coerceIn(200, maxDim)
        val outH = (b.height * scale).roundToInt().coerceIn(200, maxDim)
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
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        fastInk.onWindowFocus(hasWindowFocus)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceReady = width > 0 && height > 0
        requestRedraw(null)
        syncFastInk()
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        removeCallbacks(postFrame)
        frameQueued = false
        recycleNavSnapshot()
        markerDraft.release()
        fastInk.release()
        tileCache.clear()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex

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
                            requestRedraw(null)
                        }
                        mode == EditorMode.SHAPE -> {
                            val pt = sampleFrom(event, idx)
                            shapeStart = pt; shapeEnd = pt
                            requestRedraw(null)
                        }
                        mode == EditorMode.TEXT -> {
                            activePointerId = MotionEvent.INVALID_POINTER_ID
                            onTextTap?.invoke(wx, wy)
                        }
                        else -> {
                            rulerLockedEdge = 0
                            activeTool = freehandTool
                            val pt = sampleFrom(event, idx, applyRuler = true)
                            if (toolState.brush == ProductBrush.MARKER && !symmetry.active) {
                                val sw = (toolState.brush.widthAt(0.5f, toolState.widthScale) * camera.scale).toFloat()
                                markerDraft.begin(
                                    width, height,
                                    camera.screenX(pt.x, pt.y), camera.screenY(pt.x, pt.y),
                                    sw, toolState.color, toolState.paperTone,
                                )
                            } else {
                                markerDraft.end()
                            }
                            fastInk.onWysiwygContactChanged(true, this)
                            freehandTool.onDown(pt, toolState, camera, document)?.let {
                                requestRedraw(it, immediate = true)
                            }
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
                        requestRedraw(null)
                    }
                    shapeStart != null -> {
                        shapeEnd = sampleFrom(event, pi)
                        requestRedraw(null)
                    }
                    lassoPoly.isNotEmpty() -> {
                        lassoPoly.add(sampleFrom(event, pi))
                        requestRedraw(null)
                    }
                    activeTool != null -> {
                        val tool = activeTool!!
                        var dmg: WorldBounds? = null
                        for (h in 0 until event.historySize) {
                            val pt = sampleFromHistory(event, pi, h, applyRuler = true)
                            tool.onMove(pt, toolState, camera, document)?.let {
                                if (markerDraft.isActive) markerDraft.append(camera.screenX(pt.x, pt.y), camera.screenY(pt.x, pt.y))
                                dmg = dmg?.union(it) ?: it
                            }
                        }
                        val pt = sampleFrom(event, pi, applyRuler = true)
                        tool.onMove(pt, toolState, camera, document)?.let {
                            if (markerDraft.isActive) markerDraft.append(camera.screenX(pt.x, pt.y), camera.screenY(pt.x, pt.y))
                            dmg = dmg?.union(it) ?: it
                        }
                        if (dmg != null) requestRedraw(if (symmetry.active) null else dmg, immediate = markerDraft.isActive)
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
                        val sb = selectionBounds()
                        if (sb != null && (abs(dragDx) > 0.5 || abs(dragDy) > 0.5)) {
                            val cx = (sb.left + sb.right) * 0.5; val cy = (sb.top + sb.bottom) * 0.5
                            if (document.transformObjects(selectedIds.toSet(), dragDx, dragDy, cx, cy)) {
                                tileCache.invalidate(document.lastDamageBounds)
                                onDocumentMutated?.invoke()
                            }
                        }
                        dragDx = 0.0; dragDy = 0.0
                        requestRedraw(null)
                    }
                    shapeStart != null -> {
                        val s = shapeStart!!; val e = sampleFrom(event, idx)
                        shapeStart = null; shapeEnd = null
                        val pts = ShapeGenerator.build(shapeKind, s, e, angleSnap)
                        if (pts.size >= 2) {
                            val batches = symmetry.mirrorBatches(PackedSamples.from(pts))
                            document.addStrokeBatch(toolState.brush, toolState.color, toolState.widthScale, batches)
                            tileCache.invalidate(document.lastDamageBounds)
                            onDocumentMutated?.invoke()
                        }
                        requestRedraw(null)
                    }
                    lassoPoly.isNotEmpty() -> {
                        lassoPoly.add(sampleFrom(event, idx))
                        val picked = LassoSelector.select(document, lassoPoly, tapTolerance = 16.0 / camera.scale)
                        lassoPoly.clear()
                        selectedIds.clear()
                        selectedIds.addAll(picked)
                        syncFastInk()
                        requestRedraw(null)
                        onSelectionChanged?.invoke()
                    }
                    activeTool != null -> {
                        val tool = activeTool!!
                        activeTool = null
                        val pt = sampleFrom(event, idx, applyRuler = true)
                        rulerLockedEdge = 0
                        markerDraft.end()
                        fastInk.onWysiwygContactChanged(false, this)
                        if (tool === freehandTool && symmetry.active) {
                            val draftPts = freehandTool.draftPoints.toMutableList().apply { add(pt) }
                            freehandTool.onCancel()
                            val raw = PackedSamples.from(draftPts)
                            val sm = if (toolState.smoothing > 0.01f && raw.size >= 4) raw.smoothed(toolState.smoothing) else raw
                            document.addStrokeBatch(toolState.brush, toolState.color, toolState.widthScale, symmetry.mirrorBatches(sm))
                            tileCache.invalidate(document.lastDamageBounds)
                            onDocumentMutated?.invoke()
                            requestRedraw(null)
                        } else {
                            val before = document.revision
                            val dmg = tool.onUp(pt, toolState, camera, document)
                            if (document.revision != before) {
                                tileCache.invalidate(dmg)
                                onDocumentMutated?.invoke()
                            }
                            requestRedraw(dmg, immediate = true)
                            syncFastInk()
                        }
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                activeTool?.onCancel(); activeTool = null
                markerDraft.end()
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
                    syncFastInk(); requestRedraw(null); onGuidesChanged?.invoke()
                    return true
                }
                if (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER && ruler.hitTestBody(sx, sy)) {
                    rulerDragMode = 1; rulerP0Id = event.getPointerId(0); rulerP0X = sx; rulerP0Y = sy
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
                        requestRedraw(null)
                    }
                    return true
                } else if (rulerDragMode == 2) {
                    val i0 = event.findPointerIndex(rulerP0Id); val i1 = event.findPointerIndex(rulerP1Id)
                    if (i0 >= 0 && i1 >= 0) {
                        val nx0 = event.getX(i0).toDouble(); val ny0 = event.getY(i0).toDouble()
                        val nx1 = event.getX(i1).toDouble(); val ny1 = event.getY(i1).toDouble()
                        ruler.transformTwoFinger(rulerP0X, rulerP0Y, rulerP1X, rulerP1Y, nx0, ny0, nx1, ny1, snap15 = angleSnap)
                        rulerP0X = nx0; rulerP0Y = ny0; rulerP1X = nx1; rulerP1Y = ny1
                        requestRedraw(null)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (rulerDragMode != 0) {
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL || event.pointerCount <= 1) {
                        rulerDragMode = 0; rulerP0Id = MotionEvent.INVALID_POINTER_ID; rulerP1Id = MotionEvent.INVALID_POINTER_ID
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
        val hx = camera.screenX(symmetry.axisX, symmetry.axisY).toDouble().coerceIn(48.0 * d, (width - 48.0 * d).coerceAtLeast(48.0 * d))
        val hy = camera.screenY(symmetry.axisX, symmetry.axisY).toDouble().coerceIn(48.0 * d, (height - 48.0 * d).coerceAtLeast(48.0 * d))
        val closeX = hx + 36.0 * d
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val sx = event.getX(0).toDouble(); val sy = event.getY(0).toDouble()
                if (hypot(sx - closeX, sy - hy) <= 24.0 * d) {
                    symmetry.mode = SymmetryGuide.Mode.OFF
                    syncFastInk(); requestRedraw(null); onGuidesChanged?.invoke()
                    return true
                }
                if (event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER && hypot(sx - hx, sy - hy) <= 26.0 * d) {
                    symmetryDragId = event.getPointerId(0)
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (symmetryDragId != MotionEvent.INVALID_POINTER_ID) {
                    val i = event.findPointerIndex(symmetryDragId)
                    if (i >= 0) {
                        symmetry.axisX = camera.worldX(event.getX(i).toDouble(), event.getY(i).toDouble())
                        symmetry.axisY = camera.worldY(event.getX(i).toDouble(), event.getY(i).toDouble())
                        requestRedraw(null)
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (symmetryDragId != MotionEvent.INVALID_POINTER_ID) {
                    symmetryDragId = MotionEvent.INVALID_POINTER_ID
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
                    navRotationUnlocked = abs(camera.angleRad) > 0.01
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
                            camera.panScreen(cx - navLastCx, cy - navLastCy)
                            val factor = (dist / navLastDist).coerceIn(0.5, 2.0)
                            val appliedRot = if (rotationLocked) 0.0 else {
                                navAccumAngle += dAng
                                if (!navRotationUnlocked && abs(navAccumAngle) > Math.toRadians(6.0)) {
                                    navRotationUnlocked = true
                                }
                                if (navRotationUnlocked) dAng else 0.0
                            }
                            camera.zoomAround(cx, cy, factor, appliedRot)
                            navLastCx = cx; navLastCy = cy; navLastDist = dist; navLastAngle = ang
                            onCameraChanged?.invoke()
                            requestRedraw(null)
                        }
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

    private fun beginNav() {
        navActive = true
        // Capture current screen once into a lightweight preview bitmap (zero tile baking mid-pan/spin!).
        if (width > 0 && height > 0) {
            val scaleDown = 0.5f
            val pw = (width * scaleDown).roundToInt().coerceAtLeast(1)
            val ph = (height * scaleDown).roundToInt().coerceAtLeast(1)
            recycleNavSnapshot()
            val bmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.scale(scaleDown, scaleDown)
            tileCache.drawCommitted(c, camera, width, height, document, toolState.paperTone, paperPattern)
            navSnapshot = bmp
            navStartCam = camera.copy()
        }
        fastInk.onNavigationChanged(true, this)
    }

    private fun endNav() {
        navActive = false
        navP0Id = MotionEvent.INVALID_POINTER_ID
        navP1Id = MotionEvent.INVALID_POINTER_ID
        recycleNavSnapshot()
        // Magnetic snap to 0/90/180/270 deg when within ±6 deg.
        if (!rotationLocked && abs(camera.angleRad) > 1e-4) {
            val q = (camera.angleRad / (PI * 0.5)).roundToInt() * (PI * 0.5)
            if (abs(camera.angleRad - q) < Math.toRadians(6.0)) {
                val cx = width * 0.5; val cy = height * 0.5
                camera.zoomAround(cx, cy, 1.0, q - camera.angleRad)
                if (abs(camera.angleRad) < 1e-4) camera.angleRad = 0.0
                onCameraChanged?.invoke()
            }
        }
        pendingAntiGhostSettle = true
        fastInk.onNavigationChanged(false, this)
        requestRedraw(null)
    }

    private fun recycleNavSnapshot() {
        navSnapshot?.recycle()
        navSnapshot = null
        navStartCam = null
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
        return InputPoint(camera.worldX(sx, sy), camera.worldY(sx, sy), e.eventTime, toolState.pressureFeel.calibrate(rawP), tilt)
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
        return InputPoint(camera.worldX(sx, sy), camera.worldY(sx, sy), e.getHistoricalEventTime(histIdx), toolState.pressureFeel.calibrate(rawP), tilt)
    }

    fun requestRedraw(bounds: WorldBounds?, immediate: Boolean = false) {
        if (!surfaceReady) return
        if (bounds == null) {
            dirtyFull = true
        } else if (!dirtyFull) {
            val r = projectBounds(bounds)
            if (!r.isEmpty) dirtyRect.union(r)
        }
        val now = SystemClock.uptimeMillis()
        if (immediate && now - lastImmediateRenderMs >= 10L) {
            if (frameQueued) {
                removeCallbacks(postFrame)
                frameQueued = false
            }
            lastImmediateRenderMs = now
            renderSurface()
            return
        }
        if (!frameQueued) {
            frameQueued = true
            postOnAnimation(postFrame)
        }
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

    private fun renderSurface() {
        if (!surfaceReady || width <= 0 || height <= 0) return
        if (!dirtyFull && dirtyRect.isEmpty) return
        val reqRect = if (dirtyFull) null else Rect(dirtyRect)
        dirtyFull = false
        dirtyRect.setEmpty()

        val lockRect = reqRect?.let { Rect(it) }
        val canvas = try { holder.lockCanvas(lockRect) } catch (_: Exception) { null } ?: return
        try {
            val snap = navSnapshot
            val startCam = navStartCam
            if (navActive && snap != null && startCam != null) {
                // Ultra-fast 60fps transformed snapshot during pan/zoom/spin!
                canvas.drawColor(toolState.paperTone.bgArgb)
                val ox = camera.screenX(startCam.left, startCam.top)
                val oy = camera.screenY(startCam.left, startCam.top)
                val scaleRatio = (camera.scale / startCam.scale).toFloat()
                val dDeg = Math.toDegrees(camera.angleRad - startCam.angleRad).toFloat()
                navMatrix.reset()
                navMatrix.postScale(width.toFloat() / snap.width, height.toFloat() / snap.height)
                navMatrix.postScale(scaleRatio, scaleRatio)
                navMatrix.postRotate(dDeg)
                navMatrix.postTranslate(ox, oy)
                canvas.drawBitmap(snap, navMatrix, navPaint)
            } else {
                val hidden = if (dragSelection) selectedIds else eraserTool.pendingRemovedIds
                tileCache.drawCommitted(canvas, camera, width, height, document, toolState.paperTone, paperPattern, hidden)
                drawOverlaysAndDrafts(canvas, reqRect)
            }
        } finally {
            try { holder.unlockCanvasAndPost(canvas) } catch (_: Exception) { }
        }

        if (navActive) {
            fastInk.onNavigationFrame(this)
        } else {
            val settle = pendingAntiGhostSettle
            pendingAntiGhostSettle = false
            fastInk.onWysiwygFramePosted(this, reqRect, activeContact = activeTool != null || shapeStart != null || lassoPoly.isNotEmpty(), clearGhosting = settle)
        }
    }

    private fun drawOverlaysAndDrafts(canvas: Canvas, clipRect: Rect?) {
        val d = resources.displayMetrics.density

        // 1. Dragged selection preview
        if (dragSelection && selectedIds.isNotEmpty()) {
            for (obj in document.objects) {
                if (obj.id in selectedIds) {
                    renderer.drawObject(canvas, obj.translated(dragDx, dragDy), camera, toolState.paperTone)
                }
            }
        }

        // 2. Live Freehand (O(1) MarkerDraftBuffer for Copic Marker, vector replay for symmetry/variable brushes)
        if (freehandTool.active) {
            if (markerDraft.isActive) {
                markerDraft.composite(canvas, clipRect)
            } else {
                val pts = freehandTool.draftPoints
                if (symmetry.active) {
                    for (batch in symmetry.mirrorBatches(PackedSamples.from(pts))) {
                        renderer.drawStroke(canvas, batch, freehandTool.draftBrush, freehandTool.draftColor, freehandTool.draftWidthScale, camera, toolState.paperTone)
                    }
                } else {
                    renderer.drawDraft(canvas, pts, freehandTool.draftBrush, freehandTool.draftColor, freehandTool.draftWidthScale, camera, toolState.paperTone)
                }
            }
        }

        // 3. Live Shape preview + length/angle readout
        val sStart = shapeStart; val sEnd = shapeEnd
        if (sStart != null && sEnd != null) {
            val pts = ShapeGenerator.build(shapeKind, sStart, sEnd, angleSnap)
            if (pts.size >= 2) {
                for (batch in symmetry.mirrorBatches(PackedSamples.from(pts))) {
                    renderer.drawStroke(canvas, batch, toolState.brush, toolState.color, toolState.widthScale, camera, toolState.paperTone)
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

        // 6. Symmetry Guide axes & handle
        if (symmetry.active) {
            val sx = camera.screenX(symmetry.axisX, symmetry.axisY)
            val sy = camera.screenY(symmetry.axisX, symmetry.axisY)
            guideDashPaint.strokeWidth = 1.6f * d
            if (symmetry.mode == SymmetryGuide.Mode.VERTICAL || symmetry.mode == SymmetryGuide.Mode.QUADRANT) {
                canvas.drawLine(sx, 0f, sx, height.toFloat(), guideDashPaint)
            }
            if (symmetry.mode == SymmetryGuide.Mode.HORIZONTAL || symmetry.mode == SymmetryGuide.Mode.QUADRANT) {
                canvas.drawLine(0f, sy, width.toFloat(), sy, guideDashPaint)
            }
            val hx = sx.coerceIn(48f * d, (width - 48f * d).coerceAtLeast(48f * d))
            val hy = sy.coerceIn(48f * d, (height - 48f * d).coerceAtLeast(48f * d))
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
}
