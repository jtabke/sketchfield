package org.sketchfield.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderNode
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import java.nio.ByteBuffer
import org.sketchfield.platform.android.FastInkBridge
import org.sketchfield.platform.android.StrokeRenderer
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.NavBackdropPolicy
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.EraserTool
import org.sketchfield.v2.tools.FloodFill
import org.sketchfield.v2.tools.FreehandTool
import org.sketchfield.v2.tools.HoldSnapMachine
import org.sketchfield.v2.tools.HoldSnapMoveAction
import org.sketchfield.v2.tools.LassoSelector
import org.sketchfield.v2.tools.PackedMask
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

    /** Mutually exclusive in-flight canvas gesture ownership state machine. */
    private sealed interface ActiveGesture {
        data object Idle : ActiveGesture

        class RulerDrag1(
            val p0Id: Int,
            var p0X: Double,
            var p0Y: Double,
        ) : ActiveGesture

        class RulerTransform2(
            val p0Id: Int,
            val p1Id: Int,
            var p0X: Double,
            var p0Y: Double,
            var p1X: Double,
            var p1Y: Double,
        ) : ActiveGesture

        class SymmetryDrag(
            val pointerId: Int,
            val grabStartWx: Double,
            val grabStartWy: Double,
            val origAxisX: Double,
            val origAxisY: Double,
        ) : ActiveGesture

        class FingerTapPending(
            val startMs: Long,
            val startX: Float,
            val startY: Float,
            var maxPointers: Int = 1,
            var moved: Boolean = false,
            var p0Id: Int = MotionEvent.INVALID_POINTER_ID,
            var p1Id: Int = MotionEvent.INVALID_POINTER_ID,
            var lastCx: Double = 0.0,
            var lastCy: Double = 0.0,
            var lastDist: Double = 1.0,
            var lastAngle: Double = 0.0,
        ) : ActiveGesture

        class Navigating(
            val p0Id: Int,
            val p1Id: Int,
            var lastCx: Double,
            var lastCy: Double,
            var lastDist: Double,
            var lastAngle: Double,
            var accumAngle: Double = 0.0,
            var navRawAngleRad: Double,
            var rotationUnlocked: Boolean,
            var navRenderedCam: Camera? = null,
        ) : ActiveGesture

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

    /** Explicit pending invalidation region for the next frame. */
    private sealed interface DirtyRegion {
        data object Clean : DirtyRegion
        data class Partial(val rect: Rect) : DirtyRegion
        data object Full : DirtyRegion
    }

    /** Explicit 30 Hz EPD frame-pacing state. */
    private enum class PaceState { IDLE, PENDING }

    /** Explicit GPU RenderNode backdrop cache state. */
    private sealed interface SceneNodeCache {
        data object Stale : SceneNodeCache
        data class Valid(val docHash: Int, val revision: Long, val hiddenCount: Int) : SceneNodeCache
    }

    /** Explicit GPU VRAM backdrop covering the sketch (or zoomed local window) for O(1) ~3 ms nav frames. */
    private sealed interface NavBackdrop {
        data object Empty : NavBackdrop
        data class Ready(
            val spec: NavBackdropPolicy.Spec,
            val docHash: Int,
            val docRev: Long,
        ) : NavBackdrop
    }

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
            selectedIds.clear()
            renderer.clearGeometryCache()
            sceneNodeCache = SceneNodeCache.Stale
            navBackdrop = NavBackdrop.Empty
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
                sceneNodeCache = SceneNodeCache.Stale
                navBackdrop = NavBackdrop.Empty
                requestRedraw(null)
            }
            syncFastInk()
        }

    var paperPattern: PaperPattern = PaperPattern.NONE
        set(value) {
            if (field != value) {
                field = value
                sceneNodeCache = SceneNodeCache.Stale
                navBackdrop = NavBackdrop.Empty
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
    var onFillUnenclosed: (() -> Unit)? = null
    var onGuidesChanged: (() -> Unit)? = null

    private var viewReady = false
    private var activeGesture: ActiveGesture = ActiveGesture.Idle
    private var lastStylusUpMs = 0L

    // Live hold-to-snap shape draft (shown BEFORE lifting pen for both BOOX raw ink and GPU tools!)
    private val holdSnap = HoldSnapMachine()
    private var liveSnapPreview: LiveSnapPreview = LiveSnapPreview.None
    private val gpuHoldSnapRunnable = Runnable { attemptGpuLiveHoldSnap() }

    // Unified 30 Hz (32 ms) E Ink frame pacer for ALL continuous canvas gestures (Pan/Zoom/Spin,
    // Marker/White/WYSIWYG drawing, Shape, Lasso, Selection drag, Floating Ruler, Symmetry handle)
    // so frames NEVER outrun BOOX's physical EPD refresh queue and cause trailing "momentum"!
    private var lastPacedRedrawMs = 0L
    private var paceState: PaceState = PaceState.IDLE
    private val pacedRedrawRunnable = Runnable {
        paceState = PaceState.IDLE
        lastPacedRedrawMs = SystemClock.uptimeMillis()
        invalidate()
    }
    private var pendingAntiGhostSettle = false

    // GPU VRAM RenderNode cache of the committed viewport (minSdk 29 HWUI compositing layer).
    // Recorded ONLY when document/camera/paper changes; blitted directly on the Adreno GPU in
    // ~0.08 ms during Marker, White, Shape, Lasso, Symmetry, AND 60fps Pan/Zoom/Spin with ZERO
    // CPU bitmap copying or 18 MiB texture uploads!
    private val sceneNode = RenderNode("committedScene")
    private var sceneNodeCache: SceneNodeCache = SceneNodeCache.Stale
    private val navNode = RenderNode("navBackdrop")
    private var navBackdrop: NavBackdrop = NavBackdrop.Empty
    private var dirtyRegion: DirtyRegion = DirtyRegion.Full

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
                liveSnapPreview = LiveSnapPreview.None
                val snapped = if (!alreadySnappedLive && shapeRecognition) {
                    ShapeRecognizer.recognizeHoldSnap(samples, camera.scale)
                } else null
                val finalSamples = snapped ?: samples
                val added = document.addStroke(brush, color, widthScale, finalSamples)
                if (added != null) {
                    sceneNodeCache = SceneNodeCache.Stale
                    navBackdrop = NavBackdrop.Empty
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
                    liveSnapPreview = LiveSnapPreview.None
                    return
                }
                val isFirstSnap = liveSnapPreview is LiveSnapPreview.None
                liveSnapPreview = LiveSnapPreview.Visible(brush, color, widthScale, samples)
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
        if (activeGesture is ActiveGesture.RulerDrag1 || activeGesture is ActiveGesture.RulerTransform2) {
            activeGesture = ActiveGesture.Idle
            fastInk.onWysiwygContactChanged(false, this)
        }
        pendingAntiGhostSettle = true
        syncFastInk()
        requestRedraw(null)
        onGuidesChanged?.invoke()
    }

    fun setSymmetryMode(next: SymmetryGuide.Mode) {
        if (next != SymmetryGuide.Mode.OFF && !symmetry.active && width > 0 && height > 0) {
            recenterSymmetryInternal()
        }
        symmetry.mode = next
        if (next == SymmetryGuide.Mode.OFF) symmetry.locked = false
        if (activeGesture is ActiveGesture.SymmetryDrag) {
            activeGesture = ActiveGesture.Idle
            fastInk.onWysiwygContactChanged(false, this)
        }
        pendingAntiGhostSettle = true
        syncFastInk()
        requestRedraw(null)
        onGuidesChanged?.invoke()
    }

    fun recenterSymmetry() {
        if (!symmetry.active || width <= 0 || height <= 0) return
        recenterSymmetryInternal()
        pendingAntiGhostSettle = true
        requestRedraw(null)
        onGuidesChanged?.invoke()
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
        val prev = activeGesture
        clearLiveSnap()
        when (prev) {
            ActiveGesture.Idle -> return
            is ActiveGesture.Navigating -> endNav(prev)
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
            is ActiveGesture.RulerDrag1,
            is ActiveGesture.RulerTransform2,
            is ActiveGesture.SymmetryDrag,
            is ActiveGesture.SelectionDrag,
            is ActiveGesture.ShapeDraw,
            is ActiveGesture.LassoDraw,
            -> {
                activeGesture = ActiveGesture.Idle
                fastInk.onWysiwygContactChanged(false, this)
                if (requestRedrawOnChange) requestRedraw(null)
            }
            is ActiveGesture.FingerTapPending -> {
                activeGesture = ActiveGesture.Idle
            }
        }
    }

    /** Release BOOX/GPU resources once on permanent Activity destruction (not on view reparent). */
    fun releaseResources() {
        cancelTransientGestures()
        removeCallbacks(pacedRedrawRunnable)
        paceState = PaceState.IDLE
        sceneNode.discardDisplayList()
        sceneNodeCache = SceneNodeCache.Stale
        navNode.discardDisplayList()
        navBackdrop = NavBackdrop.Empty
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
        sceneNodeCache = SceneNodeCache.Stale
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
        sceneNodeCache = SceneNodeCache.Stale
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
        sceneNodeCache = SceneNodeCache.Stale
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
            sceneNodeCache = SceneNodeCache.Stale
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
        sceneNodeCache = SceneNodeCache.Stale
        navBackdrop = NavBackdrop.Empty
        requestRedraw(null)
        syncFastInk()
    }

    override fun onDetachedFromWindow() {
        viewReady = false
        removeCallbacks(pacedRedrawRunnable)
        paceState = PaceState.IDLE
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

        // 1. Floating Ruler handle & 1-tap close (fingers or tap on ×)
        val allowGuideGrab = activeGesture is ActiveGesture.Idle ||
            activeGesture is ActiveGesture.RulerDrag1 ||
            activeGesture is ActiveGesture.RulerTransform2 ||
            activeGesture is ActiveGesture.FingerTapPending
        if (ruler.visible && allowGuideGrab && handleRulerTouch(event)) return true

        // 2. Symmetry handle & 1-tap close
        val allowSymGrab = activeGesture is ActiveGesture.Idle || activeGesture is ActiveGesture.SymmetryDrag
        if (symmetry.active && allowSymGrab && handleSymmetryTouch(event)) return true

        // 3. BOOX zero-flash raw ink path for eligible opaque stylus strokes (~15 ms!)
        val allowRawInk = activeGesture is ActiveGesture.Idle || activeGesture is ActiveGesture.FingerTapPending
        if (allowRawInk && !mustBypassRawInk() &&
            fastInk.dispatchTouch(event, toolState, camera, document, forceBypass = false)) {
            if (activeGesture is ActiveGesture.FingerTapPending) activeGesture = ActiveGesture.Idle
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) {
                lastStylusUpMs = event.eventTime
            }
            return true
        }

        // 4. Two/three-finger Pan + Zoom + Spin + Tap Undo/Redo
        val allFingers = (0 until event.pointerCount).all { event.getToolType(it) == MotionEvent.TOOL_TYPE_FINGER }
        val inFingerNavFamily = activeGesture is ActiveGesture.Idle ||
            activeGesture is ActiveGesture.FingerTapPending ||
            activeGesture is ActiveGesture.Navigating
        if (inFingerNavFamily && allFingers) {
            handleFingerGesture(event)
            return true
        }

        // 5. Stylus (or single-finger when dragging selection) WYSIWYG tools
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val tt = event.getToolType(idx)
                val isStylus = tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER
                val canStartTool = activeGesture is ActiveGesture.Idle ||
                    activeGesture is ActiveGesture.FingerTapPending ||
                    activeGesture is ActiveGesture.Navigating
                if (canStartTool && (isStylus || hasSelection)) {
                    (activeGesture as? ActiveGesture.Navigating)?.let(::endNav)
                    if (activeGesture is ActiveGesture.FingerTapPending) activeGesture = ActiveGesture.Idle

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
                                sceneNodeCache = SceneNodeCache.Stale
                                onDocumentMutated?.invoke()
                            }
                        }
                        pendingAntiGhostSettle = true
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
                            sceneNodeCache = SceneNodeCache.Stale
                            onDocumentMutated?.invoke()
                        }
                        pendingAntiGhostSettle = true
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
                        pendingAntiGhostSettle = true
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
                                sceneNodeCache = SceneNodeCache.Stale
                                onDocumentMutated?.invoke()
                                if (snapped != null) pendingAntiGhostSettle = true
                                requestRedraw(null)
                            } else {
                                val added = document.addStroke(b, col, sc, finalSamples)
                                if (added != null) {
                                    sceneNodeCache = SceneNodeCache.Stale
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
                    }
                    is ActiveGesture.EraserSweep -> {
                        if (liftedId != g.pointerId) return true
                        activeGesture = ActiveGesture.Idle
                        lastStylusUpMs = event.eventTime
                        val pt = sampleFrom(event, idx)
                        val before = document.revision
                        val dmg = eraserTool.onUp(pt, toolState, camera, document)
                        if (document.revision != before) {
                            sceneNodeCache = SceneNodeCache.Stale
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
                    activeGesture = ActiveGesture.RulerDrag1(event.getPointerId(0), sx, sy)
                    fastInk.onWysiwygContactChanged(true, this)
                    return true
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount == 2 && event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER &&
                    event.getToolType(1) == MotionEvent.TOOL_TYPE_FINGER) {
                    val x0 = event.getX(0).toDouble(); val y0 = event.getY(0).toDouble()
                    val x1 = event.getX(1).toDouble(); val y1 = event.getY(1).toDouble()
                    val alreadyDragging = activeGesture is ActiveGesture.RulerDrag1 || activeGesture is ActiveGesture.RulerTransform2
                    if (alreadyDragging || ruler.hitTestBody(x0, y0) || ruler.hitTestBody(x1, y1)) {
                        activeGesture = ActiveGesture.RulerTransform2(
                            event.getPointerId(0), event.getPointerId(1), x0, y0, x1, y1,
                        )
                        fastInk.onWysiwygContactChanged(true, this)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                when (val g = activeGesture) {
                    is ActiveGesture.RulerDrag1 -> {
                        val i0 = event.findPointerIndex(g.p0Id)
                        if (i0 >= 0) {
                            val nx = event.getX(i0).toDouble(); val ny = event.getY(i0).toDouble()
                            ruler.translate(nx - g.p0X, ny - g.p0Y)
                            g.p0X = nx; g.p0Y = ny
                            scheduleInteractiveRedraw(null)
                        }
                        return true
                    }
                    is ActiveGesture.RulerTransform2 -> {
                        val i0 = event.findPointerIndex(g.p0Id); val i1 = event.findPointerIndex(g.p1Id)
                        if (i0 >= 0 && i1 >= 0) {
                            val nx0 = event.getX(i0).toDouble(); val ny0 = event.getY(i0).toDouble()
                            val nx1 = event.getX(i1).toDouble(); val ny1 = event.getY(i1).toDouble()
                            ruler.transformTwoFinger(g.p0X, g.p0Y, g.p1X, g.p1Y, nx0, ny0, nx1, ny1, snap15 = angleSnap)
                            g.p0X = nx0; g.p0Y = ny0; g.p1X = nx1; g.p1Y = ny1
                            scheduleInteractiveRedraw(null)
                        }
                        return true
                    }
                    else -> Unit
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                when (val g = activeGesture) {
                    is ActiveGesture.RulerDrag1 -> {
                        val liftedId = event.getPointerId(event.actionIndex)
                        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                            liftedId == g.p0Id || event.pointerCount <= 2) {
                            activeGesture = ActiveGesture.Idle
                            fastInk.onWysiwygContactChanged(false, this)
                            pendingAntiGhostSettle = true
                            requestRedraw(null)
                        }
                        return true
                    }
                    is ActiveGesture.RulerTransform2 -> {
                        val liftedId = event.getPointerId(event.actionIndex)
                        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                            liftedId == g.p0Id || liftedId == g.p1Id || event.pointerCount <= 2) {
                            activeGesture = ActiveGesture.Idle
                            fastInk.onWysiwygContactChanged(false, this)
                            pendingAntiGhostSettle = true
                            requestRedraw(null)
                        }
                        return true
                    }
                    else -> Unit
                }
            }
        }
        return false
    }

    private sealed interface SymmetryControlsLayout {
        data class OnAxis(val hx: Float, val hy: Float, val closeX: Float, val closeY: Float) : SymmetryControlsLayout
        data class OffScreenPill(val recenterRect: RectF, val closeRect: RectF) : SymmetryControlsLayout
    }

    private fun computeSymmetryControlsLayout(): SymmetryControlsLayout {
        val d = resources.displayMetrics.density
        val minHx = chromeInsets.left + 44f * d
        val maxHx = (width - chromeInsets.right - 84f * d).coerceAtLeast(minHx)
        val minHy = chromeInsets.top + 44f * d
        val maxHy = (height - chromeInsets.bottom - 44f * d).coerceAtLeast(minHy)

        val ax = camera.screenX(symmetry.axisX, symmetry.axisY)
        val ay = camera.screenY(symmetry.axisX, symmetry.axisY)

        if (ax in minHx..maxHx && ay in minHy..maxHy) {
            return SymmetryControlsLayout.OnAxis(ax, ay, ax + 36f * d, ay)
        }

        // For single-axis symmetry, slide the handle strictly along the axis line so it never
        // detaches into empty space when zoomed in or rotated.
        if (symmetry.mode == SymmetryGuide.Mode.VERTICAL || symmetry.mode == SymmetryGuide.Mode.HORIZONTAL) {
            val isVert = symmetry.mode == SymmetryGuide.Mode.VERTICAL
            val dirWx = if (isVert) symmetry.vertDirX() else symmetry.horizDirX()
            val dirWy = if (isVert) symmetry.vertDirY() else symmetry.horizDirY()
            val bx = camera.screenX(symmetry.axisX + dirWx * 100.0, symmetry.axisY + dirWy * 100.0)
            val by = camera.screenY(symmetry.axisX + dirWx * 100.0, symmetry.axisY + dirWy * 100.0)
            val dx = (bx - ax).toDouble()
            val dy = (by - ay).toDouble()
            val seg = clipInfiniteLineToRect(
                ax.toDouble(), ay.toDouble(), dx, dy,
                minHx.toDouble(), minHy.toDouble(), maxHx.toDouble(), maxHy.toDouble(),
            )
            if (seg != null) {
                val t = 0.0.coerceIn(seg.first, seg.second)
                val hx = (ax + t * dx).toFloat()
                val hy = (ay + t * dy).toFloat()
                return SymmetryControlsLayout.OnAxis(hx, hy, hx + 36f * d, hy)
            }
        }

        // Axis (or 4-way center) is scrolled off-screen: show a compact corner Recenter + Close pill.
        val pillH = 32f * d
        val closeW = 32f * d
        val recenterW = 104f * d
        val right = width - chromeInsets.right - 12f * d
        val top = chromeInsets.top + 12f * d
        val closeRect = RectF(right - closeW, top, right, top + pillH)
        val recenterRect = RectF(closeRect.left - 6f * d - recenterW, top, closeRect.left - 6f * d, top + pillH)
        return SymmetryControlsLayout.OffScreenPill(recenterRect, closeRect)
    }

    private fun clipInfiniteLineToRect(
        px: Double, py: Double, dx: Double, dy: Double,
        minX: Double, minY: Double, maxX: Double, maxY: Double,
    ): Pair<Double, Double>? {
        var tMin = Double.NEGATIVE_INFINITY
        var tMax = Double.POSITIVE_INFINITY
        fun clipAxis(p: Double, d: Double, lo: Double, hi: Double): Boolean {
            if (abs(d) < 1e-9) return p in lo..hi
            var t1 = (lo - p) / d
            var t2 = (hi - p) / d
            if (t1 > t2) { val tmp = t1; t1 = t2; t2 = tmp }
            if (t1 > tMin) tMin = t1
            if (t2 < tMax) tMax = t2
            return tMin <= tMax
        }
        if (!clipAxis(px, dx, minX, maxX)) return null
        if (!clipAxis(py, dy, minY, maxY)) return null
        return tMin to tMax
    }

    private fun handleSymmetryTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val d = resources.displayMetrics.density
        val layout = computeSymmetryControlsLayout()
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val sx = event.getX(0).toDouble(); val sy = event.getY(0).toDouble()
                when (layout) {
                    is SymmetryControlsLayout.OnAxis -> {
                        if (hypot(sx - layout.closeX, sy - layout.closeY) <= 26.0 * d) {
                            setSymmetryMode(SymmetryGuide.Mode.OFF)
                            return true
                        }
                        if (!symmetry.locked && event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER &&
                            hypot(sx - layout.hx, sy - layout.hy) <= 28.0 * d
                        ) {
                            val wx = camera.worldX(sx, sy); val wy = camera.worldY(sx, sy)
                            activeGesture = ActiveGesture.SymmetryDrag(
                                pointerId = event.getPointerId(0),
                                grabStartWx = wx,
                                grabStartWy = wy,
                                origAxisX = symmetry.axisX,
                                origAxisY = symmetry.axisY,
                            )
                            fastInk.onWysiwygContactChanged(true, this)
                            return true
                        }
                    }
                    is SymmetryControlsLayout.OffScreenPill -> {
                        val pad = 8f * d
                        if (sx >= layout.closeRect.left - pad && sx <= layout.closeRect.right + pad &&
                            sy >= layout.closeRect.top - pad && sy <= layout.closeRect.bottom + pad
                        ) {
                            setSymmetryMode(SymmetryGuide.Mode.OFF)
                            return true
                        }
                        if (sx >= layout.recenterRect.left - pad && sx <= layout.recenterRect.right + pad &&
                            sy >= layout.recenterRect.top - pad && sy <= layout.recenterRect.bottom + pad
                        ) {
                            recenterSymmetry()
                            return true
                        }
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // If a 2nd finger lands while grabbing the handle, yield cleanly to 2-finger pan/zoom.
                if (activeGesture is ActiveGesture.SymmetryDrag && event.pointerCount >= 2) {
                    activeGesture = ActiveGesture.Idle
                    fastInk.onWysiwygContactChanged(false, this)
                    return false
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val g = activeGesture as? ActiveGesture.SymmetryDrag ?: return false
                val i = event.findPointerIndex(g.pointerId)
                if (i >= 0) {
                    val wx = camera.worldX(event.getX(i).toDouble(), event.getY(i).toDouble())
                    val wy = camera.worldY(event.getX(i).toDouble(), event.getY(i).toDouble())
                    symmetry.axisX = g.origAxisX + (wx - g.grabStartWx)
                    symmetry.axisY = g.origAxisY + (wy - g.grabStartWy)
                    scheduleInteractiveRedraw(null)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                val g = activeGesture as? ActiveGesture.SymmetryDrag ?: return false
                if (action != MotionEvent.ACTION_POINTER_UP || event.getPointerId(event.actionIndex) == g.pointerId) {
                    activeGesture = ActiveGesture.Idle
                    fastInk.onWysiwygContactChanged(false, this)
                    pendingAntiGhostSettle = true
                    requestRedraw(null)
                }
                return true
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
                when (val g = activeGesture) {
                    is ActiveGesture.Navigating -> endNav(g)
                    is ActiveGesture.FingerTapPending -> activeGesture = ActiveGesture.Idle
                    else -> Unit
                }
                return
            }
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                activeGesture = ActiveGesture.FingerTapPending(
                    startMs = event.eventTime,
                    startX = event.getX(0),
                    startY = event.getY(0),
                )
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val pending = (activeGesture as? ActiveGesture.FingerTapPending) ?: run {
                    if (activeGesture is ActiveGesture.Idle) {
                        ActiveGesture.FingerTapPending(event.eventTime, event.getX(0), event.getY(0)).also {
                            activeGesture = it
                        }
                    } else null
                } ?: return
                pending.maxPointers = maxOf(pending.maxPointers, event.pointerCount)
                if (event.pointerCount == 2) {
                    pending.p0Id = event.getPointerId(0); pending.p1Id = event.getPointerId(1)
                    val x0 = event.getX(0).toDouble(); val y0 = event.getY(0).toDouble()
                    val x1 = event.getX(1).toDouble(); val y1 = event.getY(1).toDouble()
                    pending.lastCx = (x0 + x1) * 0.5; pending.lastCy = (y0 + y1) * 0.5
                    pending.lastDist = hypot(x1 - x0, y1 - y0).coerceAtLeast(1.0)
                    pending.lastAngle = atan2(y1 - y0, x1 - x0)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                when (val g = activeGesture) {
                    is ActiveGesture.FingerTapPending -> {
                        if (event.pointerCount == 1) {
                            if (hypot((event.getX(0) - g.startX).toDouble(), (event.getY(0) - g.startY).toDouble()) > 16.0 * d) {
                                g.moved = true
                            }
                        } else if (event.pointerCount >= 2) {
                            val i0 = event.findPointerIndex(g.p0Id); val i1 = event.findPointerIndex(g.p1Id)
                            if (i0 >= 0 && i1 >= 0) {
                                val x0 = event.getX(i0).toDouble(); val y0 = event.getY(i0).toDouble()
                                val x1 = event.getX(i1).toDouble(); val y1 = event.getY(i1).toDouble()
                                val cx = (x0 + x1) * 0.5; val cy = (y0 + y1) * 0.5
                                val dist = hypot(x1 - x0, y1 - y0).coerceAtLeast(1.0)
                                val ang = atan2(y1 - y0, x1 - x0)
                                val dAng = wrapAngleDelta(ang - g.lastAngle)
                                val moveDelta = hypot(cx - g.lastCx, cy - g.lastCy)
                                val distDelta = abs(dist - g.lastDist)
                                if (moveDelta > 9.0 * d || distDelta > 9.0 * d || abs(dAng) > 0.06) {
                                    val nav = beginNav(g)
                                    applyNavMove(nav, cx, cy, dist, ang, dAng, d)
                                }
                            }
                        }
                    }
                    is ActiveGesture.Navigating -> {
                        if (event.pointerCount >= 2) {
                            val i0 = event.findPointerIndex(g.p0Id); val i1 = event.findPointerIndex(g.p1Id)
                            if (i0 >= 0 && i1 >= 0) {
                                val x0 = event.getX(i0).toDouble(); val y0 = event.getY(i0).toDouble()
                                val x1 = event.getX(i1).toDouble(); val y1 = event.getY(i1).toDouble()
                                val cx = (x0 + x1) * 0.5; val cy = (y0 + y1) * 0.5
                                val dist = hypot(x1 - x0, y1 - y0).coerceAtLeast(1.0)
                                val ang = atan2(y1 - y0, x1 - x0)
                                val dAng = wrapAngleDelta(ang - g.lastAngle)
                                applyNavMove(g, cx, cy, dist, ang, dAng, d)
                            }
                        }
                    }
                    else -> Unit
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val nav = activeGesture as? ActiveGesture.Navigating ?: return
                val liftedId = event.getPointerId(event.actionIndex)
                if (liftedId == nav.p0Id || liftedId == nav.p1Id || event.pointerCount <= 2) {
                    endNav(nav)
                }
            }
            MotionEvent.ACTION_UP -> {
                when (val g = activeGesture) {
                    is ActiveGesture.FingerTapPending -> {
                        activeGesture = ActiveGesture.Idle
                        val dur = event.eventTime - g.startMs
                        val afterStylus = event.eventTime - lastStylusUpMs
                        if (!g.moved && dur < 320L && afterStylus > 250L) {
                            when (g.maxPointers) {
                                2 -> onTwoFingerUndo?.invoke()
                                3 -> onThreeFingerRedo?.invoke()
                            }
                        }
                    }
                    is ActiveGesture.Navigating -> endNav(g)
                    else -> Unit
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                when (val g = activeGesture) {
                    is ActiveGesture.Navigating -> endNav(g)
                    is ActiveGesture.FingerTapPending -> activeGesture = ActiveGesture.Idle
                    else -> Unit
                }
            }
        }
    }

    private fun wrapAngleDelta(delta: Double): Double {
        var dAng = delta
        while (dAng > PI) dAng -= 2.0 * PI
        while (dAng < -PI) dAng += 2.0 * PI
        return dAng
    }

    private fun applyNavMove(
        nav: ActiveGesture.Navigating,
        cx: Double,
        cy: Double,
        dist: Double,
        ang: Double,
        dAng: Double,
        density: Float,
    ) {
        if (dist >= 32.0 * density) {
            camera.panScreen(cx - nav.lastCx, cy - nav.lastCy)
            val factor = (dist / nav.lastDist).coerceIn(0.5, 2.0)
            val appliedRot = if (rotationLocked) 0.0 else {
                nav.accumAngle += dAng
                if (!nav.rotationUnlocked && abs(nav.accumAngle) > Math.toRadians(4.0)) {
                    nav.rotationUnlocked = true
                    nav.navRawAngleRad = camera.angleRad
                }
                if (nav.rotationUnlocked) {
                    nav.navRawAngleRad += dAng
                    val q = (nav.navRawAngleRad / (PI * 0.5)).roundToInt() * (PI * 0.5)
                    val snapped = if (abs(nav.navRawAngleRad - q) < Math.toRadians(3.0)) q else nav.navRawAngleRad
                    val target = if (abs(snapped) < 1e-4) 0.0 else snapped
                    target - camera.angleRad
                } else 0.0
            }
            camera.zoomAround(cx, cy, factor, appliedRot)
            if (abs(camera.angleRad) < 1e-4) camera.angleRad = 0.0
            scheduleInteractiveRedraw(null)
        }
        nav.lastCx = cx; nav.lastCy = cy; nav.lastDist = dist; nav.lastAngle = ang
    }

    private fun mergeDirty(bounds: WorldBounds?) {
        if (bounds == null) {
            dirtyRegion = DirtyRegion.Full
            return
        }
        val r = projectBounds(bounds)
        if (r.isEmpty) return
        dirtyRegion = when (val cur = dirtyRegion) {
            DirtyRegion.Full -> DirtyRegion.Full
            DirtyRegion.Clean -> DirtyRegion.Partial(r)
            is DirtyRegion.Partial -> {
                cur.rect.union(r)
                cur
            }
        }
    }

    private fun scheduleInteractiveRedraw(bounds: WorldBounds?) {
        if (!viewReady) return
        mergeDirty(bounds)
        // Unified 30 Hz (32 ms) E Ink frame pacing across ALL continuous canvas gestures so
        // frames never pile up behind BOOX's physical EPD refresh controller!
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastPacedRedrawMs
        if (elapsed >= EINK_FRAME_PACE_MS) {
            removeCallbacks(pacedRedrawRunnable)
            paceState = PaceState.IDLE
            lastPacedRedrawMs = now
            invalidate()
        } else if (paceState == PaceState.IDLE) {
            paceState = PaceState.PENDING
            postDelayed(pacedRedrawRunnable, EINK_FRAME_PACE_MS - elapsed)
        }
    }

    private fun beginNav(pending: ActiveGesture.FingerTapPending): ActiveGesture.Navigating {
        val nav = ActiveGesture.Navigating(
            p0Id = pending.p0Id,
            p1Id = pending.p1Id,
            lastCx = pending.lastCx,
            lastCy = pending.lastCy,
            lastDist = pending.lastDist,
            lastAngle = pending.lastAngle,
            navRawAngleRad = camera.angleRad,
            rotationUnlocked = abs(camera.angleRad) > 0.01,
        )
        activeGesture = nav
        lastPacedRedrawMs = 0L
        fastInk.onNavigationChanged(true, this)
        scheduleInteractiveRedraw(null)
        return nav
    }

    private fun endNav(nav: ActiveGesture.Navigating) {
        activeGesture = ActiveGesture.Idle
        removeCallbacks(pacedRedrawRunnable)
        paceState = PaceState.IDLE
        // Cardinal 0/90/180/270 deg magnetic snap happens live during ACTION_MOVE (never on lift).
        // If the unrendered tail delta in the final <32 ms of finger lift is tiny capacitive
        // pad-roll jitter, lock onto the exact last rendered frame so the canvas NEVER shifts
        // after you let go.
        val lastDrawn = nav.navRenderedCam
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
        sceneNodeCache = SceneNodeCache.Stale
        pendingAntiGhostSettle = true
        fastInk.onNavigationChanged(false, this)
        requestRedraw(null)
    }

    private fun ensureNavBackdropRecorded(totalBounds: WorldBounds, vis: WorldBounds): NavBackdrop.Ready? {
        val needWorld = NavBackdropPolicy.intersect(vis, totalBounds) ?: return null
        val docHash = System.identityHashCode(document)
        val existing = navBackdrop as? NavBackdrop.Ready
        if (existing != null &&
            navNode.hasDisplayList() &&
            existing.docHash == docHash &&
            existing.docRev == document.revision &&
            NavBackdropPolicy.covers(existing.spec, camera.scale, needWorld)
        ) {
            return existing
        }

        val spec = NavBackdropPolicy.computeCapture(camera.scale, totalBounds, vis) ?: return null
        navNode.setPosition(0, 0, spec.texW, spec.texH)
        navNode.setUseCompositingLayer(true, null)
        val rec = navNode.beginRecording(spec.texW, spec.texH)
        try {
            renderer.drawScene(rec, spec.captureCam, spec.texW, spec.texH, document, toolState.paperTone, paperPattern)
        } finally {
            navNode.endRecording()
        }
        return NavBackdrop.Ready(spec = spec, docHash = docHash, docRev = document.revision)
            .also { navBackdrop = it }
    }

    private fun ensureSceneNodeRecorded(hidden: Set<Long>) {
        val docHash = System.identityHashCode(document)
        val valid = sceneNodeCache as? SceneNodeCache.Valid
        val isUpToDate = valid != null &&
            sceneNode.hasDisplayList() &&
            valid.docHash == docHash &&
            valid.revision == document.revision &&
            valid.hiddenCount == hidden.size &&
            hidden.isEmpty()
        if (isUpToDate) return
        sceneNode.setPosition(0, 0, width, height)
        sceneNode.setUseCompositingLayer(width <= 4096 && height <= 4096, null)
        val rec = sceneNode.beginRecording(width, height)
        try {
            renderer.drawScene(rec, camera, width, height, document, toolState.paperTone, paperPattern, hidden)
        } finally {
            sceneNode.endRecording()
        }
        sceneNodeCache = if (hidden.isNotEmpty()) {
            SceneNodeCache.Stale
        } else {
            SceneNodeCache.Valid(docHash, document.revision, hidden.size)
        }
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
        if (!viewReady) return
        removeCallbacks(pacedRedrawRunnable)
        paceState = PaceState.IDLE
        mergeDirty(bounds)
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
        val reqRect = when (val dirty = dirtyRegion) {
            DirtyRegion.Full, DirtyRegion.Clean -> null
            is DirtyRegion.Partial -> if (!dirty.rect.isEmpty) Rect(dirty.rect) else null
        }
        dirtyRegion = DirtyRegion.Clean

        val nav = activeGesture as? ActiveGesture.Navigating
        if (nav != null) {
            if (canvas.isHardwareAccelerated) {
                canvas.drawColor(toolState.paperTone.bgArgb)
                if (paperPattern != PaperPattern.NONE) {
                    renderer.drawPaperPattern(canvas, camera, width, height, toolState.paperTone, paperPattern)
                }
                val totalBounds = document.snapshot().totalBounds()?.expand(24.0)
                if (totalBounds != null) {
                    val vis = camera.visibleWorldBounds(width, height)
                    val backdrop = ensureNavBackdropRecorded(totalBounds, vis)
                    if (backdrop != null) {
                        val cap = backdrop.spec.captureCam
                        val ox = camera.screenX(cap.left, cap.top)
                        val oy = camera.screenY(cap.left, cap.top)
                        val relScale = (camera.scale / cap.scale).toFloat()
                        val relDeg = Math.toDegrees(camera.angleRad - cap.angleRad).toFloat()
                        canvas.save()
                        canvas.translate(ox, oy)
                        if (relDeg != 0f) canvas.rotate(relDeg)
                        canvas.scale(relScale, relScale)
                        canvas.drawRenderNode(navNode)
                        canvas.restore()
                    }
                }
            } else {
                renderer.drawScene(canvas, camera, width, height, document, toolState.paperTone, paperPattern)
            }
            if (symmetry.active) {
                drawSymmetryOverlay(canvas, showControls = false)
            }
            nav.navRenderedCam = camera.copy()
            fastInk.onNavigationFrame(this)
            return
        }

        val hidden = if (activeGesture is ActiveGesture.SelectionDrag) selectedIds else eraserTool.pendingRemovedIds
        if (canvas.isHardwareAccelerated) {
            ensureSceneNodeRecorded(hidden)
            canvas.drawRenderNode(sceneNode)
        } else {
            renderer.drawScene(canvas, camera, width, height, document, toolState.paperTone, paperPattern, hidden)
        }
        drawOverlaysAndDrafts(canvas)

        val settle = pendingAntiGhostSettle
        pendingAntiGhostSettle = false
        val activeInteractive = liveSnapPreview is LiveSnapPreview.Visible ||
            (activeGesture !is ActiveGesture.Idle && activeGesture !is ActiveGesture.FingerTapPending)
        fastInk.onWysiwygFramePosted(
            this,
            reqRect,
            activeContact = activeInteractive,
            clearGhosting = settle,
        )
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
                for (batch in symmetry.mirrorBatches(snap.samples)) {
                    renderer.drawStroke(canvas, batch, snap.brush, snap.color, snap.widthScale, camera, toolState.paperTone)
                }
            }
            LiveSnapPreview.None -> if (freehandTool.active) {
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
        val shape = activeGesture as? ActiveGesture.ShapeDraw
        if (shape != null) {
            val sStart = shape.start; val sEnd = shape.end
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
        val lasso = activeGesture as? ActiveGesture.LassoDraw
        if (lasso != null && lasso.poly.size >= 2) {
            val p = Path()
            p.moveTo(camera.screenX(lasso.poly[0].x, lasso.poly[0].y), camera.screenY(lasso.poly[0].x, lasso.poly[0].y))
            for (i in 1 until lasso.poly.size) {
                p.lineTo(camera.screenX(lasso.poly[i].x, lasso.poly[i].y), camera.screenY(lasso.poly[i].x, lasso.poly[i].y))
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

        // 6. Symmetry Guide axes & handle (world-locked, infinite edge-to-edge projection)
        if (symmetry.active) {
            drawSymmetryOverlay(canvas, showControls = true)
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

    private fun drawSymmetryOverlay(canvas: Canvas, showControls: Boolean) {
        val d = resources.displayMetrics.density
        val refWx = camera.worldX(width * 0.5, height * 0.5)
        val refWy = camera.worldY(width * 0.5, height * 0.5)
        val halfSpan = (hypot(width.toDouble(), height.toDouble()) / camera.scale.coerceAtLeast(0.05)) * 1.25
        guideDashPaint.strokeWidth = 1.6f * d
        if (symmetry.mode == SymmetryGuide.Mode.VERTICAL || symmetry.mode == SymmetryGuide.Mode.QUADRANT) {
            val seg = symmetry.axisSegmentNear(refWx, refWy, halfSpan, isVertical = true)
            canvas.drawLine(
                camera.screenX(seg.x0, seg.y0), camera.screenY(seg.x0, seg.y0),
                camera.screenX(seg.x1, seg.y1), camera.screenY(seg.x1, seg.y1),
                guideDashPaint,
            )
        }
        if (symmetry.mode == SymmetryGuide.Mode.HORIZONTAL || symmetry.mode == SymmetryGuide.Mode.QUADRANT) {
            val seg = symmetry.axisSegmentNear(refWx, refWy, halfSpan, isVertical = false)
            canvas.drawLine(
                camera.screenX(seg.x0, seg.y0), camera.screenY(seg.x0, seg.y0),
                camera.screenX(seg.x1, seg.y1), camera.screenY(seg.x1, seg.y1),
                guideDashPaint,
            )
        }
        if (!showControls) return

        when (val layout = computeSymmetryControlsLayout()) {
            is SymmetryControlsLayout.OnAxis -> {
                guideStrokePaint.strokeWidth = 1.8f * d
                if (!symmetry.locked) {
                    canvas.drawCircle(layout.hx, layout.hy, 14f * d, guideFillPaint)
                    canvas.drawCircle(layout.hx, layout.hy, 14f * d, guideStrokePaint)
                    guideTextPaint.textSize = 11f * d
                    guideTextPaint.isFakeBoldText = false
                    canvas.drawText("✥", layout.hx, layout.hy + 4f * d, guideTextPaint)
                }
                canvas.drawCircle(layout.closeX, layout.closeY, 13f * d, guideFillPaint)
                canvas.drawCircle(layout.closeX, layout.closeY, 13f * d, guideStrokePaint)
                guideTextPaint.textSize = 11.5f * d
                guideTextPaint.isFakeBoldText = true
                canvas.drawText("×", layout.closeX, layout.closeY + 4f * d, guideTextPaint)
            }
            is SymmetryControlsLayout.OffScreenPill -> {
                val r = 10f * d
                guideStrokePaint.strokeWidth = 1.6f * d
                canvas.drawRoundRect(layout.recenterRect, r, r, guideFillPaint)
                canvas.drawRoundRect(layout.recenterRect, r, r, guideStrokePaint)
                guideTextPaint.textSize = 11f * d
                guideTextPaint.isFakeBoldText = true
                canvas.drawText(
                    "⌖ Recenter",
                    layout.recenterRect.centerX(),
                    layout.recenterRect.centerY() + 4f * d,
                    guideTextPaint,
                )
                canvas.drawRoundRect(layout.closeRect, r, r, guideFillPaint)
                canvas.drawRoundRect(layout.closeRect, r, r, guideStrokePaint)
                canvas.drawText(
                    "×",
                    layout.closeRect.centerX(),
                    layout.closeRect.centerY() + 4f * d,
                    guideTextPaint,
                )
            }
        }
    }

    private fun performFillAt(wx: Double, wy: Double) {
        if (!document.canEditActive || width <= 0 || height <= 0) return
        val total = document.snapshot().totalBounds()
        if (total == null) {
            onFillUnenclosed?.invoke()
            return
        }
        val vis = camera.visibleWorldBounds(width, height)
        val pad = maxOf(vis.width, vis.height) * 0.25
        val visExpanded = vis.expand(pad)
        val totalPadded = total.expand(32.0)
        // Prefer covering the whole sketch if it fits within ~2.5x viewport so partially off-screen
        // enclosed shapes still fill cleanly; otherwise fill within an expanded local viewport.
        val fillWorld = if (totalPadded.width <= vis.width * 2.5 && totalPadded.height <= vis.height * 2.5) {
            visExpanded.union(totalPadded)
        } else {
            visExpanded
        }
        val fillScale = minOf(
            camera.scale,
            FILL_MAX_BUF_DIM / maxOf(fillWorld.width, fillWorld.height).coerceAtLeast(1.0),
        ).coerceAtLeast(0.05)
        val bufW = ceil(fillWorld.width * fillScale).toInt().coerceIn(32, FILL_MAX_BUF_DIM)
        val bufH = ceil(fillWorld.height * fillScale).toInt().coerceIn(32, FILL_MAX_BUF_DIM)
        val fillCam = Camera(left = fillWorld.left, top = fillWorld.top, scale = fillScale, angleRad = 0.0)

        val bmp = Bitmap.createBitmap(bufW, bufH, Bitmap.Config.ALPHA_8)
        val blocked = ByteArray(bufW * bufH)
        try {
            val c = Canvas(bmp)
            renderer.drawFillBoundaries(c, fillCam, document)
            bmp.copyPixelsToBuffer(ByteBuffer.wrap(blocked))
        } finally {
            bmp.recycle()
        }
        for (i in blocked.indices) {
            blocked[i] = if ((blocked[i].toInt() and 0xFF) >= 40) 1 else 0
        }

        val seeds = symmetry.mirrorPoints(wx, wy)
        val results = ArrayList<Pair<WorldBounds, PackedMask>>(seeds.size)
        val seenKeys = HashSet<Long>(seeds.size)
        var anyUnenclosed = false
        for ((sxW, syW) in seeds) {
            val sx = fillCam.screenX(sxW, syW).roundToInt()
            val sy = fillCam.screenY(sxW, syW).roundToInt()
            when (val res = FloodFill.fill(blocked, bufW, bufH, sx, sy, bleedPx = 2)) {
                is FloodFill.Result.Filled -> {
                    val key = (res.minX.toLong() shl 32) xor (res.minY.toLong() shl 16) xor (res.width.toLong() shl 8) xor res.height.toLong()
                    if (seenKeys.add(key)) {
                        val b = WorldBounds(
                            fillCam.worldX(res.minX.toDouble(), res.minY.toDouble()),
                            fillCam.worldY(res.minX.toDouble(), res.minY.toDouble()),
                            fillCam.worldX((res.minX + res.width).toDouble(), (res.minY + res.height).toDouble()),
                            fillCam.worldY((res.minX + res.width).toDouble(), (res.minY + res.height).toDouble()),
                        )
                        results.add(b to res.mask)
                    }
                }
                FloodFill.Result.Unenclosed -> anyUnenclosed = true
                FloodFill.Result.BlockedSeed -> Unit
            }
        }

        if (results.isNotEmpty()) {
            val added = document.addFillBatch(results, toolState.color)
            if (added.isNotEmpty()) {
                sceneNodeCache = SceneNodeCache.Stale
                navBackdrop = NavBackdrop.Empty
                pendingAntiGhostSettle = true
                requestRedraw(document.lastDamageBounds)
                onDocumentMutated?.invoke()
            }
        } else if (anyUnenclosed) {
            onFillUnenclosed?.invoke()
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
        private const val FILL_MAX_BUF_DIM = 840
    }
}
