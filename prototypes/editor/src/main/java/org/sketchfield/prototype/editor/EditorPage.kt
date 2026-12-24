package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import org.sketchfield.prototype.editor.InkStageTimings.Stage.VECTOR_REPLAY
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.CanvasScale
import org.sketchfield.core.canvas.GridSnap
import org.sketchfield.core.canvas.MultiFingerTap
import org.sketchfield.core.canvas.OffscreenCompass
import org.sketchfield.core.canvas.PageFrame
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.PaperTone
import org.sketchfield.core.canvas.RulerGuide
import org.sketchfield.core.canvas.SymmetryGuide
import org.sketchfield.core.geometry.LassoSelection
import org.sketchfield.core.ink.AnchorPoint
import org.sketchfield.core.ink.DashPattern
import org.sketchfield.core.ink.DiagramShapes
import org.sketchfield.core.ink.InkColorMapper
import org.sketchfield.core.ink.ShapeInk
import org.sketchfield.core.ink.ShapeKind
import org.sketchfield.core.ink.SmartConnectors
import org.sketchfield.core.ink.StrokePredictor
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.canvas.TwoFingerNavigation
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.DocumentText
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.document.PartialEraser
import org.sketchfield.core.document.EraseGesture
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.PressureCurve
import org.sketchfield.core.ink.StrokeStabilizer
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.StrokeSample

/** The same page, input rules and bounds-culled replay on either kind of Android sheet. */
internal class EditorPage(private val view: View, val redraw: () -> Unit) {
    val camera = Viewport()
    val imageSelection = ImageSelection(view, camera, redraw)
    val strokeSelection = StrokeSelection(view, camera, redraw)
    private val images = CanvasImages(camera)
    private val grid = CanvasGrid(camera)
    private val canvasFrames = CanvasFrames(camera)
    private val navigation = TwoFingerNavigation(camera)
    var pageFrames: List<PageFrame> = emptyList()
        set(value) {
            if (field != value) {
                field = value
                redraw()
            }
        }
    var paperGrid = PaperGrid.NONE
        set(value) {
            if (field != value) {
                field = value
                redraw()
            }
        }
    var paperTone = PaperTone.WHITE
        set(value) {
            if (field != value) {
                field = value
                pen.invertBlackInk = value.invertBlackInk
                redraw()
            }
        }
    var canvasScale = CanvasScale.PIXELS
        set(value) {
            if (field != value) {
                field = value
                if (ruler.visible) redraw()
            }
        }
    var calligraphyNib = false
    private val navPreview = NavigationPreview()
    val isNavigating get() = navPreview.isActive
    fun navigationSnapshot(): Bitmap? = navPreview.bitmap
    fun applyNavigationTransform(image: android.widget.ImageView, width: Int, height: Int): Boolean =
        navPreview.applyToView(image, width, height, camera)
    val hasEraser get() = eraser != null
    var document: StrokeDocument? = null
        private set
    private var eraser: EraseGesture? = null // Only during an eraser contact, at its frozen scale.
    var eraseWithNib = false
    var partialErase = false
    enum class StylusButtonAction(val wire: Int) {
        ERASER(0), PARTIAL_ERASER(1), LASSO(2);
        companion object {
            fun fromWire(wire: Int) = entries.firstOrNull { it.wire == wire } ?: ERASER
        }
    }

    var penSize = PenSize.MEDIUM
    var penStyle = InkStyle.PEN
    var inkColor = InkColor.BLACK
    var zoomRelativeSize = false
    var customWidthMultiplier = 1f
    var strokeSmoothing = 0f
    var pressureCurve = PressureCurve.LINEAR
    var angleSnap = true
    var gridSnap = false
    val ruler = RulerGuide()
    private val canvasRuler = CanvasRuler(camera)
    val symmetry = SymmetryGuide()
    private val canvasSymmetry = CanvasSymmetry(camera)
    private var symmetryDragPointerId = MotionEvent.INVALID_POINTER_ID
    private var symmetryClosingPointerId = MotionEvent.INVALID_POINTER_ID
    private var rulerLockedEdge = 0
    private var rulerDragMode = 0 // 0=none, 1=single-finger drag, 2=two-finger rotate+drag
    private var rulerClosingPointerId = MotionEvent.INVALID_POINTER_ID
    private var rulerP0Id = MotionEvent.INVALID_POINTER_ID
    private var rulerP1Id = MotionEvent.INVALID_POINTER_ID
    private var rulerP0X = 0.0
    private var rulerP0Y = 0.0
    private var rulerP1X = 0.0
    private var rulerP1Y = 0.0
    var stylusButtonAction = StylusButtonAction.ERASER
    var rotationLocked = false
        set(value) {
            field = value
            navigation.rotationEnabled = undoGesture != null && !value
        }
    fun currentWidthScale(): Float {
        val zoom = if (zoomRelativeSize) (1.0 / camera.scale).toFloat() else 1f
        return (zoom * customWidthMultiplier).coerceIn(Stroke.MIN_WIDTH_SCALE, Stroke.MAX_WIDTH_SCALE)
    }
    private var draftSize = PenSize.MEDIUM
    private var draftStyle = InkStyle.PEN
    private var draftColor = InkColor.BLACK
    private var draftWidthScale = 1f
    var lineTool = false
    var shapeKind = ShapeKind.LINE
    var shapeFilled = false
    var dashPattern = DashPattern.SOLID
    var dimImagesForTracing = false
    var eraserRadiusDp = 10f
    var eyedropperMode = false
    var onEyedropperColor: ((InkColor?) -> Unit)? = null
    private var connectorAnchors: List<AnchorPoint> = emptyList()
    private var snappedAnchor: AnchorPoint? = null
    private val anchorRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.BLACK
        strokeWidth = 3f
    }
    var textTool = false
    var recognizeShapes = false
    val needsShapePreview get() = lineTool || recognizeShapes || ruler.visible || symmetry.active
    var onTextTapped: ((existing: DocumentText?, wx: Double, wy: Double) -> Unit)? = null
    var selectedTextId: Long? = null
        private set
    fun clearTextSelection() {
        if (selectedTextId != null || textDrag != null) {
            selectedTextId = null
            textDrag = null
            onToolModeChanged?.invoke()
            redraw()
        }
    }

    /** Screen-space bounding box of the selected text label, or null when none or actively dragging. */
    fun selectedTextScreenBounds(doc: StrokeDocument): RectF? {
        val id = selectedTextId ?: return null
        if (textDrag != null) return null
        val item = doc.editableText(id) ?: return null
        val b = item.inkBounds
        val xs = floatArrayOf(
            camera.viewX(b.left, b.top), camera.viewX(b.right, b.top),
            camera.viewX(b.left, b.bottom), camera.viewX(b.right, b.bottom),
        )
        val ys = floatArrayOf(
            camera.viewY(b.top, b.left), camera.viewY(b.top, b.right),
            camera.viewY(b.bottom, b.left), camera.viewY(b.bottom, b.right),
        )
        return RectF(xs.min(), ys.min(), xs.max(), ys.max())
    }

    /** True when the pointer at [pointerIndex] lands on the selected text box or its resize handle. */
    fun hitsSelectedText(event: MotionEvent, pointerIndex: Int, doc: StrokeDocument): Boolean {
        val id = selectedTextId ?: return false
        val item = doc.editableText(id) ?: return false
        if (pointerIndex !in 0 until event.pointerCount) return false
        val vx = event.getX(pointerIndex)
        val vy = event.getY(pointerIndex)
        val wx = camera.worldX(vx.toDouble(), vy.toDouble())
        val wy = camera.worldY(vy.toDouble(), vx.toDouble())
        if (!wx.isFinite() || !wy.isFinite()) return false
        val d = view.resources.displayMetrics.density
        val b = item.inkBounds
        if (hypot(vx - camera.viewX(b.right, b.bottom), vy - camera.viewY(b.bottom, b.right)) <= 28f * d) return true
        val pad = camera.worldLength(10.0 * d)
        return wx in (b.left - pad)..(b.right + pad) && wy in (b.top - pad)..(b.bottom + pad)
    }
    private data class TextDrag(
        val item: DocumentText,
        val pointerId: Int,
        val startViewX: Float,
        val startViewY: Float,
        val startWorldX: Double,
        val startWorldY: Double,
        val resize: Boolean = false,
        var dx: Double = 0.0,
        var dy: Double = 0.0,
        var previewFontSize: Float = item.fontSize,
        var moved: Boolean = false,
    )
    private var textDrag: TextDrag? = null
    private var textTapPointerId = MotionEvent.INVALID_POINTER_ID
    private var textTapX = 0f
    private var textTapY = 0f
    private val textFramePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var fingerTapId = MotionEvent.INVALID_POINTER_ID
    private var fingerTapX = 0f
    private var fingerTapY = 0f
    private var fingerTapTime = 0L
    private var lastStylusUpTime = 0L
    private var drawingLine = false
    private var drawingShape = false
    private var shape: List<StrokeSample>? = null
    private var holdPoint: StrokeSample? = null
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
    private val multiTap = MultiFingerTap(moveLimitPx = slop * 1.4f)
    private var cachedBoundsDoc: StrokeDocument? = null
    private var cachedBoundsRev = Long.MIN_VALUE
    private var cachedBoundsLayers: Any? = null
    private var cachedSceneBounds: InkBounds? = null
    private val lineBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val lineBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(23, 23, 23)
    }
    private val lineBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(23, 23, 23)
        textAlign = Paint.Align.CENTER
    }
    private val hold = Runnable {
        if (drawingShape && hasPenContact && live.size in 5..4096) {
            val previous = if (canRepairDraft()) draftBounds() else null
            val recognized = ShapeInk.recognize(live.map {
                it.copy(x = camera.viewX(it.x, it.y).toDouble(), y = camera.viewY(it.y, it.x).toDouble())
            }, 24.0 * view.resources.displayMetrics.density)
            val snapped = if (recognized != null && angleSnap && recognized.size == 2) {
                ShapeInk.snapLine(recognized[0], recognized[1])
            } else recognized
            shape = snapped?.map {
                it.copy(x = camera.worldX(it.x, it.y), y = camera.worldY(it.y, it.x))
            }
            if (shape != null) {
                onShapeRecognized?.invoke()
                if (previous != null) repaint(previous.union(checkNotNull(draftBounds()))) else redraw()
            }
        }
    }
    var undoGesture: (() -> Unit)? = null
        set(value) {
            field = value
            navigation.rotationEnabled = value != null && !rotationLocked
        }
    var redoGesture: (() -> Unit)? = null
    var onToolModeChanged: (() -> Unit)? = null
    var commitEdit: ((StrokeDocument) -> Unit) -> Unit = {}
    var redrawDamage: ((InkBounds) -> Unit)? = null
    var canRepairDraft: () -> Boolean = { false }
    var onShapeRecognized: (() -> Unit)? = null
    var onShapeCommitted: ((Long) -> Unit)? = null
    var onNavigationChanged: ((Boolean) -> Unit)? = null
    var onViewportChanged: (() -> Unit)? = null
    var captureCachedScene: ((Canvas, Int, Int) -> Boolean)? = null
    private var navigatingGesture = false
    // Optional surface optimization. Called only after an editable append has been accepted.
    var retainTranslucentLift: ((beforeRevision: Long, terminalStart: Int) -> Boolean)? = null

    private fun repaint(bounds: InkBounds) = redrawDamage?.invoke(bounds) ?: redraw()

    fun redrawEdit(before: Long?) {
        val doc = document ?: return
        if (doc.revision != before) doc.lastEditBounds?.let(::repaint) ?: redraw()
    }

    fun display(document: StrokeDocument?) {
        if (this.document === document) return
        cancelGesture()
        this.document = document
        selectedTextId = null
        if (imageSelection.enabled) imageSelection.setEnabled(false)
        else if (strokeSelection.enabled) strokeSelection.setEnabled(false)
        else redraw()
    }

    var front: LiveStrokeSurface? = null
    private val pen = CanvasPen(camera)
    private val texts = CanvasTexts(camera)
    var inkTimings: InkStageTimings? = null
    private val translucentDraft by lazy { TranslucentDraft(pen, camera) { inkTimings } }
    internal val translucentPreviewSamples get() = translucentDraft.renderedSamples
    private val live = ArrayList<StrokeSample>()
    private var penId = MotionEvent.INVALID_POINTER_ID
    private var penTool = MotionEvent.TOOL_TYPE_UNKNOWN
    val hasPenContact get() = penId != MotionEvent.INVALID_POINTER_ID
    val topDraft get() = !imageSelection.enabled && !strokeSelection.enabled && selectedTextId == null && document?.topDraft == true
    var onLayerBlocked: (() -> Unit)? = null
    val hasTranslucentDraft get() = live.isNotEmpty() && !drawingLine && shape == null &&
        draftStyle.isTranslucent && topDraft

    fun translucentBounds(start: Int = 0) =
        BasicPen.bounds(live.subList(maxOf(0, start - 1), live.size), draftSize, draftStyle, draftWidthScale)

    fun drawTranslucentDraft(canvas: Canvas) =
        translucentDraft.draw(canvas, view.width, view.height, live, draftSize, draftStyle, draftColor, draftWidthScale)

    fun translucentTerminalChanges(start: Int, pixels: Rect) =
        translucentDraft.appendChanges(view.width, view.height, live, start, draftSize, draftStyle, draftColor, pixels, draftWidthScale)

    private val hasSheetArea get() = view.isLaidOut && view.width > 0 && view.height > 0

    fun captureView(): ViewPng.Region? {
        if (!hasSheetArea) return null
        return ViewPng.Region(view.width, view.height, camera.worldX(0.0), camera.worldY(0.0), camera.scale, camera.angle)
    }

    fun captureCenter(): Viewport.Center? = if (hasSheetArea) camera.center(view.width, view.height) else null

    // Call before displaying the named document. False means first layout is still needed;
    // an invalid center, like a missing one, leaves the default camera in place.
    fun restoreCenter(center: Viewport.Center): Boolean {
        if (!hasSheetArea) return false
        camera.restoreCenter(center, view.width, view.height)
        onViewportChanged?.invoke()
        return true
    }

    fun sceneBoundsCached(): InkBounds? {
        val doc = document ?: return null
        if (doc === cachedBoundsDoc && doc.revision == cachedBoundsRev && doc.layers === cachedBoundsLayers) {
            return cachedSceneBounds
        }
        val b = doc.sceneBounds()
        cachedBoundsDoc = doc
        cachedBoundsRev = doc.revision
        cachedBoundsLayers = doc.layers
        cachedSceneBounds = b
        return b
    }

    /**
     * Returns a directional arrow ("↑", "↗", ..., "↖") when the document has visible marks
     * completely outside the current viewport, or null when marks are visible or the sheet is blank.
     */
    fun offscreenArrow(): String? = if (!hasSheetArea) null else {
        OffscreenCompass.directionArrow(camera, view.width, view.height, sceneBoundsCached())
    }

    /** Pan the viewport center directly to a world coordinate (used by the interactive minimap). */
    fun panToWorld(wx: Double, wy: Double): Boolean {
        if (penId != MotionEvent.INVALID_POINTER_ID || !hasSheetArea || !wx.isFinite() || !wy.isFinite()) return false
        val current = camera.center(view.width, view.height)
        if (camera.restoreCenter(current.copy(x = wx, y = wy), view.width, view.height)) {
            endNavigation(redrawNow = true)
            cancelMultiTap()
            navigation.cancel()
            onViewportChanged?.invoke()
            redraw()
            return true
        }
        return false
    }

    fun resetZoomTo100(): Boolean {
        if (penId != MotionEvent.INVALID_POINTER_ID || !hasSheetArea) return false
        val current = camera.center(view.width, view.height)
        if (current.scale == 1.0 && current.angle == 0.0) return false
        if (camera.restoreCenter(current.copy(scale = 1.0, angle = 0.0), view.width, view.height)) {
            endNavigation(redrawNow = true)
            cancelMultiTap()
            navigation.cancel()
            onViewportChanged?.invoke()
            redraw()
            return true
        }
        return false
    }

    fun fitPageFrame(frame: PageFrame) = fitWorldRect(frame.left, frame.top, frame.right, frame.bottom)

    fun fitWorldRect(left: Double, top: Double, right: Double, bottom: Double) {
        if (penId != MotionEvent.INVALID_POINTER_ID || !hasSheetArea) return
        val bounds = org.sketchfield.core.ink.BasicPen.bounds(
            listOf(
                StrokeSample(left, top, 0L, 0.5f),
                StrokeSample(right, bottom, 0L, 0.5f),
            ),
            style = InkStyle.FINELINER,
        )
        if (camera.fitInk(bounds, view.paddingLeft, view.paddingTop, view.width - view.paddingRight, view.height - view.paddingBottom)) {
            endNavigation(redrawNow = true)
            cancelMultiTap()
            navigation.cancel()
            onViewportChanged?.invoke()
            redraw()
        }
    }

    fun overview() {
        // A toolbar accessibility action can arrive even while the sheet owns the pointer stream.
        if (penId != MotionEvent.INVALID_POINTER_ID) return
        val ink = document?.sceneBounds()
        if (camera.fitInk(ink, view.paddingLeft, view.paddingTop, view.width - view.paddingRight, view.height - view.paddingBottom)) {
            endNavigation(redrawNow = true)
            cancelMultiTap()
            navigation.cancel() // Do not bridge a resting pair's old centroid across this camera change.
            onViewportChanged?.invoke()
            redraw()
        }
    }

    private fun cancelMultiTap() = multiTap.cancel()

    fun cancelGesture() {
        imageSelection.cancelDrag()
        strokeSelection.cancelDrag()
        val hadTextDrag = textDrag?.moved == true
        textDrag = null
        textTapPointerId = MotionEvent.INVALID_POINTER_ID
        fingerTapId = MotionEvent.INVALID_POINTER_ID
        resetGesture(keepTap = false)
        if (hadTextDrag) redraw()
    }

    private fun resetGesture(keepTap: Boolean) {
        view.removeCallbacks(hold)
        shape = null
        holdPoint = null
        drawingLine = false
        drawingShape = false
        connectorAnchors = emptyList()
        snappedAnchor = null
        rulerLockedEdge = 0
        rulerDragMode = 0
        rulerClosingPointerId = MotionEvent.INVALID_POINTER_ID
        symmetryDragPointerId = MotionEvent.INVALID_POINTER_ID
        symmetryClosingPointerId = MotionEvent.INVALID_POINTER_ID
        rulerP0Id = MotionEvent.INVALID_POINTER_ID
        rulerP1Id = MotionEvent.INVALID_POINTER_ID
        if (!keepTap) {
            cancelMultiTap()
        }
        front?.finish()
        val inkDraft = live.isNotEmpty()
        if (inkDraft && draftStyle.isTranslucent) translucentDraft.reset()
        val preview = eraser?.previewBounds
        live.clear()
        eraser = null // Dropping the pending sweep restores its preview; nothing was committed.
        penId = MotionEvent.INVALID_POINTER_ID
        val settledNav = endNavigation(redrawNow = true)
        navigation.cancel()
        if (inkDraft && !settledNav) redraw() else if (!settledNav) preview?.let(::repaint)
    }

    fun touch(event: MotionEvent, prepared: StylusSampleBatch? = null): Boolean {
        val doc = document ?: return true // No editable page during (or after failed) recovery.
        if (eyedropperMode) {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val idx = event.actionIndex
                val wx = camera.worldX(event.getX(idx).toDouble(), event.getY(idx).toDouble())
                val wy = camera.worldY(event.getY(idx).toDouble(), event.getX(idx).toDouble())
                eyedropperMode = false
                val picked = if (wx.isFinite() && wy.isFinite()) sampleColorAt(doc, wx, wy) else null
                onEyedropperColor?.invoke(picked)
            }
            return true
        }
        if (imageSelection.enabled) {
            imageSelection.touch(event, doc) { id, bounds -> commitEdit { it.moveImage(id, bounds) } }
            return true
        }
        if (strokeSelection.enabled) {
            val action0 = event.actionMasked
            val idx0 = event.actionIndex
            // In quick-select mode (entered by finger tap), starting a stylus stroke outside the
            // selection frame immediately dismisses selection and draws seamlessly.
            if (strokeSelection.quickSelect &&
                (action0 == MotionEvent.ACTION_DOWN || action0 == MotionEvent.ACTION_POINTER_DOWN) &&
                event.getToolType(idx0) == MotionEvent.TOOL_TYPE_STYLUS &&
                !strokeSelection.hitsSelectionOrHandles(event, idx0, doc)) {
                strokeSelection.setEnabled(false)
                onToolModeChanged?.invoke()
            } else {
                val twoFingers = event.pointerCount == 2 &&
                    event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER &&
                    event.getToolType(1) == MotionEvent.TOOL_TYPE_FINGER
                if (twoFingers && !strokeSelection.isDragging && !strokeSelection.isDrawingLasso) {
                    navigate(event)
                } else {
                    if ((action0 == MotionEvent.ACTION_DOWN || action0 == MotionEvent.ACTION_POINTER_DOWN) &&
                        event.getToolType(idx0) == MotionEvent.TOOL_TYPE_STYLUS) {
                        navigation.cancel()
                    }
                    strokeSelection.touch(event, doc) { ids, dx, dy, px, py, scale, angleRad ->
                        commitStrokeTransform(doc, ids, dx, dy, px, py, scale, angleRad)
                    }
                    if (!strokeSelection.enabled) onToolModeChanged?.invoke()
                }
                return true
            }
        }
        if (selectedTextId != null && !textTool) {
            if (handleSelectedTextTouch(event, doc)) return true
        }
        if (textTool) {
            return handleTextToolTouch(event, doc)
        }
        if (ruler.visible && handleRulerFingerTouch(event)) {
            return true
        }
        if (symmetry.active && handleSymmetryTouch(event)) {
            return true
        }
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            cancelGesture()
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) {
            resetGesture(keepTap = true)
            navigation.startContact()
        }
        val index = event.actionIndex
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        val up = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
        if ((undoGesture != null || redoGesture != null) && !hasPenContact) trackTaps(event)
        // Palm-safe quick single-finger tap to select & resize vector strokes, text labels, or images.
        if (!hasPenContact && !eraseWithNib && !partialErase && !lineTool && !textTool && doc.canEditActive) {
            val density = view.resources.displayMetrics.density
            when (action) {
                MotionEvent.ACTION_DOWN -> {
                    val isFinger = event.pointerCount == 1 && event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
                    val major = event.getTouchMajor(0)
                    val smallContact = major <= 0f || major < 48f * density
                    if (isFinger && smallContact && event.eventTime - lastStylusUpTime >= 250L) {
                        fingerTapId = event.getPointerId(0)
                        fingerTapX = event.getX(0)
                        fingerTapY = event.getY(0)
                        fingerTapTime = event.eventTime
                    } else {
                        fingerTapId = MotionEvent.INVALID_POINTER_ID
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> fingerTapId = MotionEvent.INVALID_POINTER_ID
                MotionEvent.ACTION_MOVE -> if (fingerTapId != MotionEvent.INVALID_POINTER_ID) {
                    val fi = event.findPointerIndex(fingerTapId)
                    if (fi < 0 || hypot((event.getX(fi) - fingerTapX).toDouble(),
                            (event.getY(fi) - fingerTapY).toDouble()) > slop) {
                        fingerTapId = MotionEvent.INVALID_POINTER_ID
                    }
                }
                MotionEvent.ACTION_UP -> if (fingerTapId != MotionEvent.INVALID_POINTER_ID &&
                    event.getPointerId(index) == fingerTapId) {
                    val elapsed = event.eventTime - fingerTapTime
                    fingerTapId = MotionEvent.INVALID_POINTER_ID
                    val canceled = Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0
                    if (!canceled && elapsed in 0..320L && !navPreview.isActive) {
                        val vx = event.getX(index).toDouble()
                        val vy = event.getY(index).toDouble()
                        val wx = camera.worldX(vx, vy)
                        val wy = camera.worldY(vy, vx)
                        if (wx.isFinite() && wy.isFinite() && tryFingerQuickSelect(doc, wx, wy, event.eventTime)) {
                            return true
                        }
                    }
                }
            }
        }
        if (down && penId == MotionEvent.INVALID_POINTER_ID) {
            val tool = event.getToolType(index)
            if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
                fingerTapId = MotionEvent.INVALID_POINTER_ID
                navigation.cancel() // Including fingers already resting on the sheet, even after pen lift.
                if (!doc.canEditActive) {
                    onLayerBlocked?.invoke()
                    return true
                }
                val primaryButton = event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0
                if (tool == MotionEvent.TOOL_TYPE_STYLUS && primaryButton &&
                    stylusButtonAction == StylusButtonAction.LASSO) {
                    eraseWithNib = false
                    partialErase = false
                    lineTool = false
                    strokeSelection.setEnabled(true)
                    onToolModeChanged?.invoke()
                    strokeSelection.touch(event, doc) { ids, dx, dy, px, py, scale, angleRad ->
                        commitStrokeTransform(doc, ids, dx, dy, px, py, scale, angleRad)
                    }
                    return true
                }
                if (event.getX(index) >= 0 && event.getX(index) < view.width &&
                    event.getY(index) >= 0 && event.getY(index) < view.height) {
                    penId = event.getPointerId(index)
                    penTool = tool
                    if (Build.VERSION.SDK_INT < 30) view.requestUnbufferedDispatch(event)
                    // Latch mode and convert the 8-view-pixel eraser radius once at contact.
                    val buttonPartial = primaryButton && stylusButtonAction == StylusButtonAction.PARTIAL_ERASER
                    val buttonErase = primaryButton && stylusButtonAction == StylusButtonAction.ERASER
                    if (eraseWithNib || partialErase || tool == MotionEvent.TOOL_TYPE_ERASER ||
                        buttonErase || buttonPartial) {
                        val radius = camera.worldLength(eraserRadiusDp.toDouble() * view.resources.displayMetrics.density)
                        eraser = if (partialErase || buttonPartial) PartialEraser(doc, radius) else StrokeEraser(doc, radius)
                    } else {
                        draftSize = penSize
                        draftStyle = penStyle
                        draftColor = inkColor
                        draftWidthScale = currentWidthScale()
                        drawingLine = lineTool
                        drawingShape = recognizeShapes && !drawingLine
                        connectorAnchors = if (drawingLine && shapeKind.isDirectional) SmartConnectors.anchorsFor(doc) else emptyList()
                        snappedAnchor = null
                        if (topDraft && !drawingLine && front != null) {
                            front?.begin()
                        }
                    }
                }
            }
        }

        val canceledUp = up && Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0
        if (penId == MotionEvent.INVALID_POINTER_ID) {
            if (canceledUp) { navigation.cancel(); cancelMultiTap() }
            else if (!multiTap.active || multiTap.moved) navigate(event)
            else if (action == MotionEvent.ACTION_POINTER_DOWN) navigate(event) // Seed the pair without moving.
            return true
        }
        val i = event.findPointerIndex(penId)
        val ending = up && index == i
        if (i < 0 || (ending && canceledUp) || event.getToolType(i) != penTool) {
            // Never append an eraser-reported point to ink, or start erasing halfway through a contact.
            cancelGesture()
            return true
        }
        if (down || action == MotionEvent.ACTION_MOVE || up) {
            val sweep = eraser
            val start = live.size
            val replacing = sweep == null && (drawingLine || shape != null) && canRepairDraft()
            val previous = if (replacing) draftBounds() else null
            val changed = appendSamples(event, i, sweep, prepared, ending) ?: run { cancelGesture(); return true }
            if (drawingShape) updateHold(ending)
            if (ending) {
                val before = doc.revision
                val count = doc.strokeCount
                val preview = sweep?.previewBounds
                val committedShape = shape != null
                commitEdit { document ->
                    val fitted = shape
                    when {
                        sweep != null -> sweep.commit()
                        fitted != null -> {
                            if (symmetry.active) {
                                document.addStrokeBatch(
                                    listOf(fitted, symmetry.mirrorSamples(fitted)),
                                    draftSize, draftStyle, draftColor, widthScale = draftWidthScale,
                                )
                            } else {
                                document.addRecognizedStroke(live, fitted, draftSize, draftStyle, draftColor, draftWidthScale)
                            }
                        }
                        else -> {
                            val rawDraft = draft()
                            val stabilized = if (!drawingLine && rulerLockedEdge == 0 && strokeSmoothing > 0.01f && rawDraft.size >= 4) {
                                StrokeStabilizer.smooth(rawDraft, strokeSmoothing)
                            } else rawDraft
                            val committed = if (calligraphyNib && !drawingLine &&
                                (draftStyle == InkStyle.PEN || draftStyle == InkStyle.BRUSH) && stabilized.size >= 2) {
                                StrokeStabilizer.applyCalligraphyNib(stabilized)
                            } else stabilized
                            val dashed = if ((drawingLine || rulerLockedEdge != 0) && dashPattern != DashPattern.SOLID) {
                                DiagramShapes.applyDash(committed, dashPattern, camera.worldLength(12.0 * view.resources.displayMetrics.density))
                            } else null
                            val finalPts = dashed?.samples ?: committed
                            val finalBreaks = dashed?.breaks ?: emptySet()
                            if (symmetry.active) {
                                document.addStrokeBatch(
                                    listOf(finalPts, symmetry.mirrorSamples(finalPts)),
                                    draftSize, draftStyle, draftColor, widthScale = draftWidthScale,
                                )
                            } else if (drawingLine && shapeFilled && !shapeKind.isDirectional && live.size >= 2) {
                                val fillPts = SmartConnectors.generateShapeFill(shapeKind, live.first(), live.last())
                                if (fillPts.size >= 2) {
                                    val fillStroke = document.addStroke(fillPts, PenSize.MEDIUM, InkStyle.HIGHLIGHTER, draftColor)
                                    val outlineStroke = document.addStroke(finalPts, draftSize, draftStyle, draftColor, breaks = finalBreaks, widthScale = draftWidthScale)
                                    document.groupStrokes(setOf(fillStroke.id, outlineStroke.id))
                                } else {
                                    document.addStroke(finalPts, draftSize, draftStyle, draftColor, breaks = finalBreaks, widthScale = draftWidthScale)
                                }
                            } else {
                                document.addStroke(finalPts, draftSize, draftStyle, draftColor, breaks = finalBreaks, widthScale = draftWidthScale)
                            }
                        }
                    }
                }
                val retained = document === doc && doc.revision == before + 1 && doc.strokeCount == count + 1 &&
                    hasTranslucentDraft && retainTranslucentLift?.invoke(before, start) == true
                // Always keep the UP batch in the document, even if it did not change displayed pixels.
                front?.finish()
                if (draftStyle.isTranslucent) translucentDraft.reset()
                live.clear()
                shape = null
                holdPoint = null
                drawingLine = false
                drawingShape = false
                connectorAnchors = emptyList()
                snappedAnchor = null
                penId = MotionEvent.INVALID_POINTER_ID
                lastStylusUpTime = event.eventTime
                eraser = null
                if (doc.revision != before) {
                    if (committedShape) {
                        // Full redraw guarantees no residual pixels from the raw freehand preview remain.
                        redraw()
                        onShapeCommitted?.invoke(doc.revision)
                    } else if (!retained) {
                        previous?.let(::repaint) // The final endpoint may move away from the last preview.
                        redrawEdit(before)
                    }
                } else if (sweep != null) preview?.let(::repaint)
                else if (changed) redraw()
            } else if (front?.active == true) {
                front?.append(camera, live, start, draftSize, draftStyle, draftColor, draftWidthScale)
            } else if (sweep != null) sweep.takeDamage()?.let(::repaint)
            else if (changed) {
                if (replacing) {
                    val bounds = checkNotNull(draftBounds())
                    repaint(previous?.union(bounds) ?: bounds)
                } else if (!drawingLine && shape == null && !symmetry.active && canRepairDraft()) {
                    // The prefix didn't change. Include its last point for the joining segment.
                    repaint(BasicPen.bounds(live.subList(maxOf(0, start - 1), live.size), draftSize, draftStyle, draftWidthScale))
                } else redraw()
            }
        }
        return true
    }

    private fun tryFingerQuickSelect(doc: StrokeDocument, wx: Double, wy: Double, timeMs: Long): Boolean {
        val density = view.resources.displayMetrics.density
        val hits = LassoSelection.select(doc, listOf(StrokeSample(wx, wy, timeMs, 0.5f)),
            camera.worldLength(18.0 * density))
        if (hits.isNotEmpty()) {
            selectedTextId = null
            strokeSelection.selectQuick(hits)
            onToolModeChanged?.invoke()
            return true
        }
        val textHit = doc.textAt(wx, wy, 14.0 / camera.scale)
        if (textHit != null) {
            selectedTextId = textHit.id
            onToolModeChanged?.invoke()
            redraw()
            return true
        }
        val activeLayer = doc.activeLayerId
        val imageHit = doc.images.lastOrNull {
            it.layerId == activeLayer && wx in it.bounds.left..it.bounds.right && wy in it.bounds.top..it.bounds.bottom
        }
        if (imageHit != null) {
            selectedTextId = null
            imageSelection.setEnabled(true, imageHit.id)
            onToolModeChanged?.invoke()
            return true
        }
        return false
    }

    /** Handle move, corner font-size resize, tap-to-edit, or dismiss for a finger-selected text label. */
    private fun handleSelectedTextTouch(event: MotionEvent, doc: StrokeDocument): Boolean {
        val id = selectedTextId ?: return false
        val item = doc.editableText(id) ?: run {
            selectedTextId = null
            redraw()
            return false
        }
        val action = event.actionMasked
        val idx = event.actionIndex
        if (action == MotionEvent.ACTION_CANCEL) {
            textDrag = null
            redraw()
            return true
        }
        if (event.pointerCount >= 2 &&
            event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER &&
            event.getToolType(1) == MotionEvent.TOOL_TYPE_FINGER) {
            textDrag = null
            navigate(event)
            return true
        }
        if (navPreview.isActive) {
            navigate(event)
            return true
        }
        val density = view.resources.displayMetrics.density
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (textDrag != null) return true
                val tool = event.getToolType(idx)
                val vx = event.getX(idx)
                val vy = event.getY(idx)
                val wx = camera.worldX(vx.toDouble(), vy.toDouble())
                val wy = camera.worldY(vy.toDouble(), vx.toDouble())
                val b = item.inkBounds
                val handleDist = hypot(vx - camera.viewX(b.right, b.bottom), vy - camera.viewY(b.bottom, b.right))
                val onHandle = handleDist <= 28f * density
                val pad = camera.worldLength(10.0 * density)
                val inside = wx in (b.left - pad)..(b.right + pad) && wy in (b.top - pad)..(b.bottom + pad)
                if (onHandle || inside) {
                    textDrag = TextDrag(item, event.getPointerId(idx), vx, vy, wx, wy, resize = onHandle)
                    onToolModeChanged?.invoke()
                    return true
                }
                // Outside: dismiss selection. Stylus falls through immediately to draw; finger may select another object.
                selectedTextId = null
                textDrag = null
                onToolModeChanged?.invoke()
                if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
                    redraw()
                    return false
                }
                if (tool == MotionEvent.TOOL_TYPE_FINGER && wx.isFinite() && wy.isFinite()) {
                    tryFingerQuickSelect(doc, wx, wy, event.eventTime)
                }
                redraw()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val drag = textDrag ?: return true
                val pi = event.findPointerIndex(drag.pointerId)
                if (pi >= 0) {
                    val vx = event.getX(pi)
                    val vy = event.getY(pi)
                    if (!drag.moved && hypot((vx - drag.startViewX).toDouble(), (vy - drag.startViewY).toDouble()) > slop) {
                        drag.moved = true
                    }
                    if (drag.moved) {
                        val wx = camera.worldX(vx.toDouble(), vy.toDouble())
                        val wy = camera.worldY(vy.toDouble(), vx.toDouble())
                        if (drag.resize) {
                            val b = drag.item.inkBounds
                            val startDist = hypot(drag.startWorldX - b.left, drag.startWorldY - b.top).coerceAtLeast(1.0)
                            val curDist = hypot(wx - b.left, wy - b.top)
                            val factor = (curDist / startDist).coerceIn(0.25, 6.0)
                            drag.previewFontSize = (drag.item.fontSize * factor).toFloat()
                                .coerceIn(DocumentText.MIN_FONT_SIZE, DocumentText.MAX_FONT_SIZE)
                        } else {
                            drag.dx = wx - drag.startWorldX
                            drag.dy = wy - drag.startWorldY
                        }
                        redraw()
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val drag = textDrag ?: return true
                if (event.getPointerId(idx) == drag.pointerId) {
                    textDrag = null
                    if (drag.moved) {
                        if (drag.resize) {
                            commitEdit { it.updateText(drag.item.id, fontSize = drag.previewFontSize) }
                        } else {
                            commitEdit { it.moveText(drag.item.id, drag.dx, drag.dy) }
                        }
                        onToolModeChanged?.invoke()
                        redraw()
                    } else {
                        onToolModeChanged?.invoke()
                        onTextTapped?.invoke(drag.item, drag.item.x, drag.item.y)
                    }
                }
                return true
            }
        }
        return true
    }

    private fun drawSelectedTextFrame(canvas: Canvas, doc: StrokeDocument) {
        val id = selectedTextId ?: return
        val base = doc.editableText(id) ?: return
        val drag = textDrag?.takeIf { it.moved && it.item.id == id }
        val item = if (drag == null) base else base.copy(
            x = base.x + drag.dx,
            y = base.y + drag.dy,
            fontSize = if (drag.resize) drag.previewFontSize else base.fontSize,
        )
        val b = item.inkBounds
        val d = view.resources.displayMetrics.density
        val saved = canvas.save()
        canvas.translate(camera.viewX(b.left, b.top), camera.viewY(b.top, b.left))
        canvas.rotate(Math.toDegrees(camera.angle).toFloat())
        val w = camera.viewLength(b.right - b.left)
        val h = camera.viewLength(b.bottom - b.top)
        textFramePaint.style = Paint.Style.STROKE
        textFramePaint.color = Color.WHITE
        textFramePaint.strokeWidth = 4f * d
        canvas.drawRect(0f, 0f, w, h, textFramePaint)
        textFramePaint.color = Color.BLACK
        textFramePaint.strokeWidth = 2f * d
        canvas.drawRect(0f, 0f, w, h, textFramePaint)
        textFramePaint.style = Paint.Style.FILL
        textFramePaint.color = Color.BLACK
        canvas.drawCircle(w, h, 8.5f * d, textFramePaint)
        textFramePaint.color = Color.WHITE
        canvas.drawCircle(w, h, 5.5f * d, textFramePaint)
        canvas.restoreToCount(saved)
    }

    private fun handleTextToolTouch(event: MotionEvent, doc: StrokeDocument): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL) {
            textDrag = null
            textTapPointerId = MotionEvent.INVALID_POINTER_ID
            navigation.cancel()
            endNavigation(redrawNow = true)
            redraw()
            return true
        }
        if (event.pointerCount >= 2 &&
            event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER &&
            event.getToolType(1) == MotionEvent.TOOL_TYPE_FINGER) {
            textDrag = null
            textTapPointerId = MotionEvent.INVALID_POINTER_ID
            navigate(event)
            return true
        }
        if (navPreview.isActive) {
            navigate(event)
            return true
        }
        val idx = event.actionIndex
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                navigation.startContact()
                if (!doc.canEditActive) {
                    onLayerBlocked?.invoke()
                    return true
                }
                val vx = event.getX(0)
                val vy = event.getY(0)
                val wx = camera.worldX(vx.toDouble(), vy.toDouble())
                val wy = camera.worldY(vy.toDouble(), vx.toDouble())
                val pid = event.getPointerId(0)
                val hit = doc.textAt(wx, wy, 14.0 / camera.scale)
                if (hit != null) {
                    textDrag = TextDrag(hit, pid, vx, vy, wx, wy)
                    textTapPointerId = MotionEvent.INVALID_POINTER_ID
                } else {
                    textDrag = null
                    textTapPointerId = pid
                    textTapX = vx
                    textTapY = vy
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val drag = textDrag
                if (drag != null) {
                    val i = event.findPointerIndex(drag.pointerId)
                    if (i >= 0) {
                        val vx = event.getX(i)
                        val vy = event.getY(i)
                        if (!drag.moved && hypot((vx - drag.startViewX).toDouble(), (vy - drag.startViewY).toDouble()) > slop) {
                            drag.moved = true
                        }
                        if (drag.moved) {
                            val wx = camera.worldX(vx.toDouble(), vy.toDouble())
                            val wy = camera.worldY(vy.toDouble(), vx.toDouble())
                            drag.dx = wx - drag.startWorldX
                            drag.dy = wy - drag.startWorldY
                            redraw()
                        }
                    }
                } else if (textTapPointerId != MotionEvent.INVALID_POINTER_ID) {
                    val i = event.findPointerIndex(textTapPointerId)
                    if (i >= 0 && hypot((event.getX(i) - textTapX).toDouble(), (event.getY(i) - textTapY).toDouble()) > slop * 2.0) {
                        textTapPointerId = MotionEvent.INVALID_POINTER_ID
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pid = event.getPointerId(idx)
                val drag = textDrag
                if (drag != null && drag.pointerId == pid) {
                    textDrag = null
                    if (drag.moved) {
                        commitEdit { it.moveText(drag.item.id, drag.dx, drag.dy) }
                        redraw()
                    } else {
                        onTextTapped?.invoke(drag.item, drag.item.x, drag.item.y)
                    }
                } else if (textTapPointerId == pid) {
                    textTapPointerId = MotionEvent.INVALID_POINTER_ID
                    val vx = event.getX(idx)
                    val vy = event.getY(idx)
                    val wx = camera.worldX(vx.toDouble(), vy.toDouble())
                    val wy = camera.worldY(vy.toDouble(), vx.toDouble())
                    onTextTapped?.invoke(null, wx, wy)
                }
            }
        }
        return true
    }

    /** Handle 1-tap `×` close (finger or stylus) plus 1-finger drag and 2-finger rotate+translate on the Straightedge Ruler. */
    private fun handleRulerFingerTouch(event: MotionEvent): Boolean {
        if (hasPenContact) return false
        val action = event.actionMasked
        // 1-tap `×` close works with either finger or stylus without leaving a stray ink dot.
        if (rulerClosingPointerId != MotionEvent.INVALID_POINTER_ID) {
            when (action) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val idx = event.actionIndex
                    if (event.getPointerId(idx) == rulerClosingPointerId) {
                        val hit = ruler.hitTestClose(event.getX(idx).toDouble(), event.getY(idx).toDouble(), marginPx = 28.0)
                        rulerClosingPointerId = MotionEvent.INVALID_POINTER_ID
                        if (hit) {
                            ruler.visible = false
                            rulerLockedEdge = 0
                            rulerDragMode = 0
                            onToolModeChanged?.invoke()
                            redraw()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> rulerClosingPointerId = MotionEvent.INVALID_POINTER_ID
            }
            return true
        }
        if (action == MotionEvent.ACTION_DOWN && ruler.hitTestClose(event.getX(0).toDouble(), event.getY(0).toDouble())) {
            rulerClosingPointerId = event.getPointerId(0)
            return true
        }
        // Never steal stylus touches — stylus draws along the ruler edge.
        for (i in 0 until event.pointerCount) {
            if (event.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) {
                if (rulerDragMode != 0) {
                    rulerDragMode = 0
                    rulerP0Id = MotionEvent.INVALID_POINTER_ID
                    rulerP1Id = MotionEvent.INVALID_POINTER_ID
                }
                return false
            }
        }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.getX(0).toDouble()
                val y = event.getY(0).toDouble()
                if (ruler.hitTestBody(x, y)) {
                    rulerDragMode = 1
                    rulerP0Id = event.getPointerId(0)
                    rulerP0X = x
                    rulerP0Y = y
                    rulerP1Id = MotionEvent.INVALID_POINTER_ID
                    return true
                }
                return false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount == 2) {
                    val x0 = event.getX(0).toDouble(); val y0 = event.getY(0).toDouble()
                    val x1 = event.getX(1).toDouble(); val y1 = event.getY(1).toDouble()
                    if (rulerDragMode != 0 || ruler.hitTestBody(x0, y0) || ruler.hitTestBody(x1, y1)) {
                        rulerDragMode = 2
                        rulerP0Id = event.getPointerId(0); rulerP0X = x0; rulerP0Y = y0
                        rulerP1Id = event.getPointerId(1); rulerP1X = x1; rulerP1Y = y1
                        navigation.cancel()
                        return true
                    }
                }
                return rulerDragMode != 0
            }
            MotionEvent.ACTION_MOVE -> {
                if (rulerDragMode == 0) return false
                if (rulerDragMode == 1) {
                    val i0 = event.findPointerIndex(rulerP0Id)
                    if (i0 >= 0) {
                        val nx = event.getX(i0).toDouble(); val ny = event.getY(i0).toDouble()
                        ruler.translate(nx - rulerP0X, ny - rulerP0Y)
                        rulerP0X = nx; rulerP0Y = ny
                        redraw()
                    }
                } else if (rulerDragMode == 2) {
                    val i0 = event.findPointerIndex(rulerP0Id)
                    val i1 = event.findPointerIndex(rulerP1Id)
                    if (i0 >= 0 && i1 >= 0) {
                        val nx0 = event.getX(i0).toDouble(); val ny0 = event.getY(i0).toDouble()
                        val nx1 = event.getX(i1).toDouble(); val ny1 = event.getY(i1).toDouble()
                        ruler.transformTwoFinger(rulerP0X, rulerP0Y, rulerP1X, rulerP1Y, nx0, ny0, nx1, ny1, magneticSnap = angleSnap)
                        rulerP0X = nx0; rulerP0Y = ny0; rulerP1X = nx1; rulerP1Y = ny1
                        redraw()
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (rulerDragMode == 0) return false
                val liftedId = event.getPointerId(event.actionIndex)
                if (rulerDragMode == 2) {
                    val keepId = if (liftedId == rulerP0Id) rulerP1Id else rulerP0Id
                    val keepIdx = event.findPointerIndex(keepId)
                    if (keepIdx >= 0) {
                        rulerDragMode = 1
                        rulerP0Id = keepId
                        rulerP0X = event.getX(keepIdx).toDouble()
                        rulerP0Y = event.getY(keepIdx).toDouble()
                        rulerP1Id = MotionEvent.INVALID_POINTER_ID
                    } else {
                        rulerDragMode = 0
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (rulerDragMode == 0) return false
                rulerDragMode = 0
                rulerP0Id = MotionEvent.INVALID_POINTER_ID
                rulerP1Id = MotionEvent.INVALID_POINTER_ID
                return true
            }
        }
        return rulerDragMode != 0
    }

    /** Handle 1-tap `×` close (finger or stylus) and 1-finger drag of the Symmetry axis handle pill. */
    private fun handleSymmetryTouch(event: MotionEvent): Boolean {
        if (hasPenContact) return false
        val action = event.actionMasked
        val (cx, cy) = canvasSymmetry.closeCenter(symmetry, view.width, view.height)
        if (symmetryClosingPointerId != MotionEvent.INVALID_POINTER_ID) {
            when (action) {
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    val idx = event.actionIndex
                    if (event.getPointerId(idx) == symmetryClosingPointerId) {
                        val hit = symmetry.hitTestPoint(event.getX(idx).toDouble(), event.getY(idx).toDouble(), cx.toDouble(), cy.toDouble(), 38.0)
                        symmetryClosingPointerId = MotionEvent.INVALID_POINTER_ID
                        if (hit) {
                            symmetry.mode = SymmetryGuide.Mode.OFF
                            onToolModeChanged?.invoke()
                            redraw()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> symmetryClosingPointerId = MotionEvent.INVALID_POINTER_ID
            }
            return true
        }
        if (action == MotionEvent.ACTION_DOWN &&
            symmetry.hitTestPoint(event.getX(0).toDouble(), event.getY(0).toDouble(), cx.toDouble(), cy.toDouble(), 30.0)) {
            symmetryClosingPointerId = event.getPointerId(0)
            return true
        }
        if (symmetryDragPointerId != MotionEvent.INVALID_POINTER_ID) {
            when (action) {
                MotionEvent.ACTION_MOVE -> {
                    val idx = event.findPointerIndex(symmetryDragPointerId)
                    if (idx >= 0) {
                        val wx = camera.worldX(event.getX(idx).toDouble(), event.getY(idx).toDouble())
                        val wy = camera.worldY(event.getY(idx).toDouble(), event.getX(idx).toDouble())
                        symmetry.centerAt(wx, wy)
                        redraw()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                    if (action == MotionEvent.ACTION_CANCEL || event.getPointerId(event.actionIndex) == symmetryDragPointerId) {
                        symmetryDragPointerId = MotionEvent.INVALID_POINTER_ID
                    }
                }
            }
            return true
        }
        if (action == MotionEvent.ACTION_DOWN && event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER) {
            val (hx, hy) = canvasSymmetry.handleCenter(symmetry, view.width, view.height)
            if (symmetry.hitTestPoint(event.getX(0).toDouble(), event.getY(0).toDouble(), hx.toDouble(), hy.toDouble(), 34.0)) {
                symmetryDragPointerId = event.getPointerId(0)
                return true
            }
        }
        return false
    }

    // Null discards a malformed contact; never commit a partial stroke or bridge an invalid sweep.
    private fun appendSamples(event: MotionEvent, i: Int, sweep: EraseGesture?, prepared: StylusSampleBatch?, ending: Boolean): Boolean? {
        var redraw = false
        val tiltBoost = if (sweep == null && draftStyle == InkStyle.PENCIL) {
            StrokeStabilizer.pencilTiltMultiplier(event.getAxisValue(MotionEvent.AXIS_TILT, i))
        } else 1f
        fun append(x: Float, y: Float, time: Long, pressure: Float): Boolean {
            var vx = x.toDouble()
            var vy = y.toDouble()
            if (sweep == null && ruler.visible) {
                val proj = if (live.isEmpty()) {
                    ruler.projectStylus(vx, vy, lockedEdge = 0)?.also { rulerLockedEdge = it.edgeSign }
                } else if (rulerLockedEdge != 0) {
                    ruler.projectStylus(vx, vy, lockedEdge = rulerLockedEdge)
                } else null
                if (proj != null) {
                    vx = proj.x
                    vy = proj.y
                }
            }
            var wx = camera.worldX(vx, vy)
            var wy = camera.worldY(vy, vx)
            if (!wx.isFinite() || !wy.isFinite() || !pressure.isFinite()) return false
            if (sweep == null && drawingLine && shapeKind.isDirectional && connectorAnchors.isNotEmpty()) {
                val snapRadius = camera.worldLength(18.0 * view.resources.displayMetrics.density)
                val magnet = SmartConnectors.snapEndpoint(wx, wy, connectorAnchors, snapRadius)
                if (magnet != null) {
                    wx = magnet.x
                    wy = magnet.y
                }
                snappedAnchor = magnet
            } else if (sweep == null && rulerLockedEdge == 0 && gridSnap && paperGrid != PaperGrid.NONE) {
                if (drawingLine || live.isEmpty() || ending) {
                    val snapped = GridSnap.snap(wx, wy, paperGrid, camera.scale)
                    wx = snapped.x
                    wy = snapped.y
                }
            }
            val effectivePressure = if (sweep == null) {
                val shaped = pressureCurve.shape(pressure)
                if (tiltBoost > 1f) (shaped * tiltBoost).coerceAtMost(1f) else shaped
            } else pressure
            if (sweep == null) {
                if (shape != null) {
                    // Once a shape has snapped on hold, never let lift flick or tiny tremor revert it.
                    if (ending) return true
                    val anchor = holdPoint
                    if (anchor != null && hypot(wx - anchor.x, wy - anchor.y) > camera.worldLength(slop * 3.5)) {
                        view.removeCallbacks(hold)
                        shape = null
                        holdPoint = null
                    } else {
                        return true
                    }
                }
                val sample = StrokeSample(wx, wy, time, effectivePressure)
                if (drawingLine && live.size == 2) live[1] = sample else live.add(sample)
                if (drawingShape && live.size > 1) {
                    val anchor = holdPoint
                    if (anchor != null && hypot(wx - anchor.x, wy - anchor.y) > camera.worldLength(slop.toDouble())) {
                        view.removeCallbacks(hold)
                        holdPoint = null
                    }
                }
                redraw = true
            } else if (sweep.moveTo(wx, wy)) redraw = true
            return true
        }
        if (prepared != null && prepared.pointerId == penId) {
            for (h in 0 until prepared.size) {
                if (!append(prepared.x(h), prepared.y(h), prepared.time(h), prepared.pressure(h))) return null
            }
            return redraw
        }
        for (h in 0 until event.historySize) {
            if (!append(event.getHistoricalX(i, h), event.getHistoricalY(i, h),
                    event.getHistoricalEventTime(h), event.getHistoricalPressure(i, h))) return null
        }
        if (!append(event.getX(i), event.getY(i), event.eventTime, event.getPressure(i))) return null
        return redraw
    }

    private fun draft(): List<StrokeSample> = when {
        shape != null -> checkNotNull(shape)
        drawingLine && live.size > 1 -> {
            val a = live.first()
            val b = live.last()
            if (shapeKind.isDirectional) {
                val endPt = if (angleSnap && paperGrid == PaperGrid.ISOMETRIC) {
                    val snapped = GridSnap.snapLineEndpoint(a.x, a.y, b.x, b.y, paperGrid)
                    b.copy(x = snapped.x, y = snapped.y)
                } else if (angleSnap) {
                    val va = a.copy(x = camera.viewX(a.x, a.y).toDouble(), y = camera.viewY(a.y, a.x).toDouble())
                    val vb = b.copy(x = camera.viewX(b.x, b.y).toDouble(), y = camera.viewY(b.y, b.x).toDouble())
                    val snappedEnd = ShapeInk.snapLine(va, vb).last()
                    b.copy(x = camera.worldX(snappedEnd.x, snappedEnd.y), y = camera.worldY(snappedEnd.y, snappedEnd.x))
                } else b
                DiagramShapes.generate(shapeKind, a, endPt)
            } else {
                DiagramShapes.generate(shapeKind, a, b)
            }
        }
        else -> live
    }

    private fun draftBounds(): InkBounds? = draft().takeIf { it.isNotEmpty() }?.let {
        BasicPen.bounds(it, draftSize, draftStyle, draftWidthScale)
    }

    private fun updateHold(ending: Boolean) {
        if (ending) view.removeCallbacks(hold)
        else if (holdPoint == null && live.size in 1..4096) {
            holdPoint = live.last()
            view.postDelayed(hold, 500L)
        }
    }

    private fun trackTaps(event: MotionEvent) {
        val i = event.actionIndex
        val action = event.actionMasked
        val density = view.resources.displayMetrics.density
        val palmRejected = (0 until event.pointerCount).any { idx ->
            val major = event.getTouchMajor(idx)
            major > 0f && major >= 48f * density
        }
        if (event.pointerCount > 3 || palmRejected || (0 until event.pointerCount).any {
                event.getToolType(it) != MotionEvent.TOOL_TYPE_FINGER
            } || (Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0)) {
            multiTap.cancel()
            return
        }
        if (action == MotionEvent.ACTION_DOWN) {
            multiTap.begin(event.getPointerId(i), event.getX(i), event.getY(i), event.eventTime, lastStylusUpTime, navPreview.isActive)
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            multiTap.join(event.getPointerId(i), event.getX(i), event.getY(i), event.eventTime, event.pointerCount)
        }
        if (!multiTap.active) return
        for (j in 0 until event.pointerCount) {
            val id = event.getPointerId(j)
            if (multiTap.checkMove(id, event.getX(j), event.getY(j))) return
            for (h in 0 until event.historySize) {
                if (multiTap.checkMove(id, event.getHistoricalX(j, h), event.getHistoricalY(j, h))) return
            }
        }
        if (action == MotionEvent.ACTION_UP) {
            navigation.clearPair()
            when (multiTap.end(event.eventTime, navPreview.isActive)) {
                MultiFingerTap.Action.REDO -> redoGesture?.invoke()
                MultiFingerTap.Action.UNDO -> undoGesture?.invoke()
                null -> Unit
            }
        }
    }

    private fun endNavigation(redrawNow: Boolean): Boolean {
        val settled = navPreview.end()
        if (redrawNow && settled) redraw()
        if (navigatingGesture) {
            navigatingGesture = false
            onNavigationChanged?.invoke(false)
            onViewportChanged?.invoke()
        }
        return settled
    }

    private fun navigate(event: MotionEvent) {
        fun settleNav() {
            val snapped = !rotationLocked && navigation.rotationEnabled &&
                camera.snapAngle(view.width, view.height)
            if (snapped) onViewportChanged?.invoke()
            val settled = endNavigation(redrawNow = true)
            if (snapped && !settled) redraw()
        }
        fun pair(a: Int, b: Int, allowPreview: Boolean = false) {
            if (event.getToolType(a) != MotionEvent.TOOL_TYPE_FINGER || event.getToolType(b) != MotionEvent.TOOL_TYPE_FINGER) {
                navigation.clearPair()
                settleNav()
            } else {
                if (allowPreview) {
                    if (!navPreview.isActive) {
                        val doc = document
                        if (doc != null) {
                            navPreview.begin(view.width, view.height, camera, doc, paperGrid, captureCachedScene) { target ->
                                drawCommitted(target, doc, null, false)
                            }
                        }
                    }
                    if (!navigatingGesture) {
                        navigatingGesture = true
                        onNavigationChanged?.invoke(true)
                    }
                }
                if (navigation.update(event.getPointerId(a), event.getX(a), event.getY(a),
                        event.getPointerId(b), event.getX(b), event.getY(b))) {
                    onViewportChanged?.invoke()
                    redraw()
                }
            }
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> {
                navigation.clearPair()
                if (event.pointerCount == 2) pair(0, 1)
                else settleNav()
            }
            MotionEvent.ACTION_MOVE -> if (event.pointerCount == 2) pair(0, 1, allowPreview = true) else {
                navigation.clearPair()
                settleNav()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // A resampled MOVE can overshoot. Settle the active pair at the real lift positions.
                if (event.pointerCount == 2) pair(0, 1)
                navigation.clearPair()
                if (event.pointerCount == 3) {
                    val lifted = event.actionIndex
                    pair(if (lifted == 0) 1 else 0, if (lifted == 2) 1 else 2) // Baseline for the remaining two.
                } else settleNav()
            }
            else -> {
                navigation.clearPair()
                settleNav()
            }
        }
    }

    /** Draw only the active top-layer draft over an already-rendered committed page cache. */
    fun drawTopDraftOnly(canvas: Canvas): Boolean {
        if (live.isEmpty()) return true
        return if (hasTranslucentDraft) drawTranslucentDraft(canvas)
        else {
            pen.draw(canvas, draft(), draftSize, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
            true
        }
    }

    private fun commitStrokeTransform(
        doc: StrokeDocument,
        ids: Set<Long>,
        dx: Double,
        dy: Double,
        px: Double,
        py: Double,
        scale: Double,
        angleRad: Double,
    ) {
        val tol = camera.worldLength(18.0 * view.resources.displayMetrics.density)
        val attached = if (scale == 1.0 && angleRad == 0.0) SmartConnectors.findAttached(doc, ids, tol) else emptyList()
        val updates = if (attached.isNotEmpty()) SmartConnectors.computeUpdatedSamples(attached, dx, dy) else emptyMap()
        commitEdit {
            if (updates.isNotEmpty()) {
                it.transformStrokesWithUpdates(ids, dx, dy, px, py, scale, angleRad, updates)
            } else {
                it.transformStrokes(ids, dx, dy, px, py, scale, angleRad)
            }
        }
    }

    private fun sampleColorAt(doc: StrokeDocument, wx: Double, wy: Double): InkColor? {
        val density = view.resources.displayMetrics.density
        val hitRadius = camera.worldLength(20.0 * density)
        val hits = LassoSelection.select(doc, listOf(StrokeSample(wx, wy, 0L, 0.5f)), hitRadius)
        if (hits.isNotEmpty()) {
            for (i in doc.strokeCount - 1 downTo 0) {
                val s = doc[i]
                if (s.id in hits) return s.color
            }
        }
        doc.textAt(wx, wy, hitRadius)?.let { return it.color }
        // Fall back to sampling the topmost visible imported image / PDF page pixel under the tap.
        for (i in doc.images.lastIndex downTo 0) {
            val img = doc.images[i]
            val b = img.bounds
            if (wx in b.left..b.right && wy in b.top..b.bottom) {
                val bmp = ImageRaster.cached(img.asset) ?: continue
                val u = ((wx - b.left) / (b.right - b.left)).coerceIn(0.0, 0.9999)
                val v = ((wy - b.top) / (b.bottom - b.top)).coerceIn(0.0, 0.9999)
                val px = (u * bmp.width).toInt().coerceIn(0, bmp.width - 1)
                val py = (v * bmp.height).toInt().coerceIn(0, bmp.height - 1)
                return InkColorMapper.nearest(bmp.getPixel(px, py))
            }
        }
        return null
    }

    private fun drawCommitted(canvas: Canvas, document: StrokeDocument, sweep: EraseGesture?, insertDraftInStack: Boolean): Boolean {
        // SurfaceHolder may expand the requested damage; redraw its actual clip in painter order.
        if (paperTone != PaperTone.WHITE) canvas.drawColor(paperTone.backgroundArgb)
        grid.draw(canvas, paperGrid, paperTone)
        if (pageFrames.isNotEmpty()) canvasFrames.draw(canvas, pageFrames, view.resources.displayMetrics.density)
        val clip = canvas.clipBounds
        val bounds = camera.worldBounds(clip.left - 1.0, clip.top - 1.0, clip.right + 1.0, clip.bottom + 1.0)
        var pendingDraft = insertDraftInStack
        inkTimings.measure(VECTOR_REPLAY) {
            fun beforeLayer(id: Long) {
                if (insertDraftInStack && pendingDraft && document.isAboveActive(id)) {
                    pen.draw(canvas, draft(), draftSize, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
                    pendingDraft = false
                }
            }
            val strokes = document.visibleStrokesIn(bounds.left, bounds.top, bounds.right, bounds.bottom)
            val imageRows = if (document.hasImages) document.images else emptyList()
            val textRows = if (document.textCount > 0) {
                val drag = textDrag?.takeIf { it.moved }
                val raw = document.visibleTexts(bounds.left, bounds.top, bounds.right, bounds.bottom)
                if (drag == null) raw else raw.map { t ->
                    if (t.id == drag.item.id) t.copy(
                        x = t.x + drag.dx,
                        y = t.y + drag.dy,
                        fontSize = if (drag.resize) drag.previewFontSize else t.fontSize,
                    ) else t
                }
            } else emptyList()
            val hasTranslucentLayer = document.layers.any { it.visible && it.opacity < 1f }
            if (!hasTranslucentLayer) {
                replayScene(document.layers, imageRows, strokes, { image ->
                    val area = imageSelection.bounds(image)
                    if (area.intersects(bounds)) {
                        beforeLayer(image.layerId)
                        images.draw(canvas, image, area, alpha = if (dimImagesForTracing) 102 else 255)
                    }
                }, { stroke ->
                    beforeLayer(stroke.layerId)
                    val visible = if (sweep == null) stroke else sweep.preview(stroke)
                    if (visible != null) pen.draw(canvas, if (strokeSelection.enabled) strokeSelection.preview(visible) else visible)
                })
                if (textRows.isNotEmpty()) {
                    for (layer in document.layers) {
                        if (layer.visible) texts.draw(canvas, textRows, layer.id)
                    }
                }
            } else {
                var strokeIdx = 0
                val layerProj = FloatArray(4)
                for (layer in document.layers) {
                    if (!layer.visible) {
                        while (strokeIdx < strokes.size && strokes[strokeIdx].layerId == layer.id) strokeIdx++
                        continue
                    }
                    val layerStrokeStart = strokeIdx
                    while (strokeIdx < strokes.size && strokes[strokeIdx].layerId == layer.id) strokeIdx++
                    val layerHasDraft = insertDraftInStack && pendingDraft && layer.id == document.activeLayerId
                    val alpha = if (layer.opacity < 1f) (layer.opacity * 255f).roundToInt().coerceIn(0, 255) else 255
                    var saved = -1
                    if (alpha < 255) {
                        // Compute tight visible bounds for this translucent layer so empty regions skip
                        // saveLayerAlpha completely and partial repaints allocate minimal CPU scratch.
                        var minL = Float.POSITIVE_INFINITY; var minT = Float.POSITIVE_INFINITY
                        var maxR = Float.NEGATIVE_INFINITY; var maxB = Float.NEGATIVE_INFINITY
                        fun includeRect(left: Double, top: Double, right: Double, bottom: Double) {
                            camera.projectBounds(left, top, right, bottom, layerProj)
                            if (layerProj[0] < minL) minL = layerProj[0]
                            if (layerProj[1] < minT) minT = layerProj[1]
                            if (layerProj[2] > maxR) maxR = layerProj[2]
                            if (layerProj[3] > maxB) maxB = layerProj[3]
                        }
                        for (image in imageRows) {
                            if (image.layerId != layer.id) continue
                            val area = imageSelection.bounds(image)
                            if (area.intersects(bounds)) includeRect(area.left, area.top, area.right, area.bottom)
                        }
                        for (k in layerStrokeStart until strokeIdx) {
                            val b = strokes[k].inkBounds
                            includeRect(b.left, b.top, b.right, b.bottom)
                        }
                        for (t in textRows) {
                            val b = t.inkBounds
                            if (t.layerId == layer.id && b.intersects(bounds.left, bounds.top, bounds.right, bounds.bottom)) {
                                includeRect(b.left, b.top, b.right, b.bottom)
                            }
                        }
                        if (layerHasDraft) draftBounds()?.let { includeRect(it.left, it.top, it.right, it.bottom) }
                        val l = maxOf(clip.left.toFloat(), minL - 4f)
                        val t = maxOf(clip.top.toFloat(), minT - 4f)
                        val r = minOf(clip.right.toFloat(), maxR + 4f)
                        val b = minOf(clip.bottom.toFloat(), maxB + 4f)
                        if (!(l < r && t < b)) {
                            if (layerHasDraft) pendingDraft = false
                            continue
                        }
                        saved = canvas.saveLayerAlpha(l, t, r, b, alpha)
                    }
                    try {
                        for (image in imageRows) {
                            if (image.layerId != layer.id) continue
                            val area = imageSelection.bounds(image)
                            if (area.intersects(bounds)) {
                                images.draw(canvas, image, area, alpha = if (dimImagesForTracing) 102 else 255)
                            }
                        }
                        for (k in layerStrokeStart until strokeIdx) {
                            val stroke = strokes[k]
                            val visible = if (sweep == null) stroke else sweep.preview(stroke)
                            if (visible != null) pen.draw(canvas, if (strokeSelection.enabled) strokeSelection.preview(visible) else visible)
                        }
                        if (textRows.isNotEmpty()) texts.draw(canvas, textRows, layer.id)
                        if (layerHasDraft) {
                            val d = draft()
                            pen.draw(canvas, d, draftSize, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
                            if (symmetry.active) {
                                pen.draw(canvas, symmetry.mirrorSamples(d), draftSize, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
                            }
                            pendingDraft = false
                        }
                    } finally {
                        if (saved != -1) canvas.restoreToCount(saved)
                    }
                }
            }
        }
        return pendingDraft
    }

    fun drawNavigationPreview(canvas: Canvas, width: Int, height: Int): Boolean =
        navPreview.isActive && navPreview.draw(canvas, width, height, camera)

    /** Draw only the in-progress stroke over an already-blitted committed scene cache (O(1) WYSIWYG). */
    fun drawActiveDraft(canvas: Canvas) {
        if (live.isEmpty()) return
        val cached = !symmetry.active && hasTranslucentDraft && drawTranslucentDraft(canvas)
        if (!cached) {
            val d = draft()
            val dashedPreview = if ((drawingLine || rulerLockedEdge != 0) && dashPattern != DashPattern.SOLID && d.size >= 2) {
                DiagramShapes.applyDash(d, dashPattern, camera.worldLength(12.0 * view.resources.displayMetrics.density))
            } else null
            if (dashedPreview != null) {
                pen.draw(canvas, dashedPreview.samples, draftSize, breaks = dashedPreview.breaks, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
            } else {
                pen.draw(canvas, d, draftSize, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
            }
            if (!drawingLine && shape == null && !symmetry.active && !ruler.visible && hasPenContact && d.size >= 3) {
                val maxJump = camera.worldLength(22.0 * view.resources.displayMetrics.density)
                val pred = StrokePredictor.predictNext(d, maxJump)
                if (pred != null) {
                    pen.draw(canvas, listOf(d.last(), pred), draftSize, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
                }
            }
            if (symmetry.active) {
                pen.draw(canvas, symmetry.mirrorSamples(d), draftSize, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
            }
        }
    }

    fun draw(canvas: Canvas, showDraft: Boolean = true) {
        val document = document ?: return
        if (navPreview.isActive && navPreview.draw(canvas, view.width, view.height, camera)) return
        val pendingDraft = showDraft && live.isNotEmpty()
        val insertDraftInStack = pendingDraft && !document.topDraft
        val stillPending = if (insertDraftInStack) drawCommitted(canvas, document, eraser, true)
        else {
            drawCommitted(canvas, document, eraser, false)
            pendingDraft
        }
        if (stillPending) {
            val cached = !symmetry.active && hasTranslucentDraft && drawTranslucentDraft(canvas)
            if (!cached) {
                val d = draft()
                val dashedPreview = if ((drawingLine || rulerLockedEdge != 0) && dashPattern != DashPattern.SOLID && d.size >= 2) {
                    DiagramShapes.applyDash(d, dashPattern, camera.worldLength(12.0 * view.resources.displayMetrics.density))
                } else null
                if (dashedPreview != null) {
                    pen.draw(canvas, dashedPreview.samples, draftSize, breaks = dashedPreview.breaks, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
                } else {
                    pen.draw(canvas, d, draftSize, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
                }
                if (!drawingLine && shape == null && !symmetry.active && !ruler.visible && hasPenContact && d.size >= 3) {
                    val maxJump = camera.worldLength(22.0 * view.resources.displayMetrics.density)
                    val pred = StrokePredictor.predictNext(d, maxJump)
                    if (pred != null) {
                        pen.draw(canvas, listOf(d.last(), pred), draftSize, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
                    }
                }
                if (symmetry.active) {
                    pen.draw(canvas, symmetry.mirrorSamples(d), draftSize, style = draftStyle, color = draftColor, widthScale = draftWidthScale)
                }
            }
            if (drawingLine && live.size >= 2) {
                drawLineReadoutBadge(canvas)
                snappedAnchor?.let { a ->
                    val d = view.resources.displayMetrics.density
                    anchorRingPaint.strokeWidth = 2f * d
                    canvas.drawCircle(camera.viewX(a.x, a.y), camera.viewY(a.y, a.x), 8f * d, anchorRingPaint)
                }
            }
        }
        if (imageSelection.enabled) imageSelection.draw(canvas, document)
        if (strokeSelection.enabled) strokeSelection.draw(canvas, document)
        if (selectedTextId != null) drawSelectedTextFrame(canvas, document)
        if (symmetry.active) canvasSymmetry.draw(canvas, symmetry, view.width, view.height)
        if (ruler.visible) canvasRuler.draw(canvas, ruler, canvasScale)
    }

    private fun drawLineReadoutBadge(canvas: Canvas) {
        val pts = draft()
        if (pts.size < 2) return
        val a = pts.first()
        val b = pts.last()
        val x0 = camera.viewX(a.x, a.y)
        val y0 = camera.viewY(a.y, a.x)
        val x1 = camera.viewX(b.x, b.y)
        val y1 = camera.viewY(b.y, b.x)
        val dx = x1 - x0
        val dy = y1 - y0
        val viewLen = hypot(dx.toDouble(), dy.toDouble())
        val d = view.resources.displayMetrics.density
        if (viewLen < 24.0 * d) return

        val distText = canvasScale.formatDistance(hypot(b.x - a.x, b.y - a.y))
        val rawDeg = (-atan2(dy.toDouble(), dx.toDouble()) * 180.0 / PI + 360.0) % 180.0
        val deg = rawDeg.roundToInt().let { if (it == 180) 0 else it }
        val snapped = angleSnap && (deg % 15 == 0 || abs(rawDeg - deg) < 0.35 && deg % 15 == 0)
        val label = if (snapped) "${deg}\u00B0 \u00B7 $distText" else "${deg}\u00B0 \u00B7 $distText"

        lineBadgeTextPaint.textSize = 11.5f * d
        lineBadgeTextPaint.isFakeBoldText = snapped
        lineBadgeStrokePaint.strokeWidth = (if (snapped) 1.5f else 1f) * d
        val textW = lineBadgeTextPaint.measureText(label)
        val padH = 9f * d
        val pillW = textW + padH * 2f
        val pillH = 24f * d

        val mx = (x0 + x1) * 0.5f
        val my = (y0 + y1) * 0.5f
        // Offset perpendicular to line so the badge never covers the active stroke.
        val nx = (-dy / viewLen).toFloat()
        val ny = (dx / viewLen).toFloat()
        val offset = 24f * d
        val preferUp = if (ny <= 0f) 1f else -1f
        val cx = (mx + nx * offset * preferUp).coerceIn(pillW * 0.5f + 8f * d, (view.width - pillW * 0.5f - 8f * d).coerceAtLeast(pillW * 0.5f))
        val cy = (my + ny * offset * preferUp).coerceIn(pillH * 0.5f + 8f * d, (view.height - pillH * 0.5f - 8f * d).coerceAtLeast(pillH * 0.5f))
        val rect = RectF(cx - pillW * 0.5f, cy - pillH * 0.5f, cx + pillW * 0.5f, cy + pillH * 0.5f)
        val r = pillH * 0.5f
        canvas.drawRoundRect(rect, r, r, lineBadgeBgPaint)
        canvas.drawRoundRect(rect, r, r, lineBadgeStrokePaint)
        val fm = lineBadgeTextPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(label, cx, baseline, lineBadgeTextPaint)
    }
}
