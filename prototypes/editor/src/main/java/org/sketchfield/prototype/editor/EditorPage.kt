package org.sketchfield.prototype.editor

import android.graphics.Canvas
import android.graphics.Rect
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import org.sketchfield.prototype.editor.InkStageTimings.Stage.VECTOR_REPLAY
import kotlin.math.hypot
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.TwoFingerDoubleTap
import org.sketchfield.core.ink.ShapeInk
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.canvas.TwoFingerNavigation
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.document.PartialEraser
import org.sketchfield.core.document.EraseGesture
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.StrokeSample

/** The same page, input rules and bounds-culled replay on either kind of Android sheet. */
internal class EditorPage(private val view: View, val redraw: () -> Unit) {
    val camera = Viewport()
    val imageSelection = ImageSelection(view, camera, redraw)
    val strokeSelection = StrokeSelection(view, camera, redraw)
    private val images = CanvasImages(camera)
    private val grid = CanvasGrid(camera)
    private val navigation = TwoFingerNavigation(camera)
    var paperGrid = PaperGrid.NONE
        set(value) {
            if (field != value) {
                field = value
                redraw()
            }
        }
    private val navPreview = NavigationPreview()
    val isNavigating get() = navPreview.isActive
    val hasEraser get() = eraser != null
    var document: StrokeDocument? = null
        private set
    private var eraser: EraseGesture? = null // Only during an eraser contact, at its frozen scale.
    var eraseWithNib = false
    var partialErase = false
    var penSize = PenSize.MEDIUM
    var penStyle = InkStyle.PEN
    var inkColor = InkColor.BLACK
    private var draftSize = PenSize.MEDIUM
    private var draftStyle = InkStyle.PEN
    private var draftColor = InkColor.BLACK
    var lineTool = false
    var recognizeShapes = false
    val needsShapePreview get() = lineTool || recognizeShapes
    private var drawingLine = false
    private var drawingShape = false
    private var shape: List<StrokeSample>? = null
    private var holdPoint: StrokeSample? = null
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
    private val taps = TwoFingerDoubleTap(slop, ViewConfiguration.get(view.context).scaledDoubleTapSlop.toFloat(),
        ViewConfiguration.getDoubleTapTimeout())
    private val fingers = HashMap<Int, Pair<Float, Float>>(2)
    private val hold = Runnable {
        if (drawingShape && hasPenContact && live.size in 5..4096) {
            val previous = if (canRepairDraft()) draftBounds() else null
            shape = ShapeInk.recognize(live.map {
                it.copy(x = camera.viewX(it.x, it.y).toDouble(), y = camera.viewY(it.y, it.x).toDouble())
            }, 24.0 * view.resources.displayMetrics.density)?.map {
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
            navigation.rotationEnabled = value != null
        }
    var commitEdit: ((StrokeDocument) -> Unit) -> Unit = {}
    var redrawDamage: ((InkBounds) -> Unit)? = null
    var canRepairDraft: () -> Boolean = { false }
    var onShapeRecognized: (() -> Unit)? = null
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
        if (imageSelection.enabled) imageSelection.setEnabled(false)
        else if (strokeSelection.enabled) strokeSelection.setEnabled(false)
        else redraw()
    }

    var front: LiveStrokeSurface? = null
    private val pen = CanvasPen(camera)
    var inkTimings: InkStageTimings? = null
    private val translucentDraft by lazy { TranslucentDraft(pen, camera) { inkTimings } }
    internal val translucentPreviewSamples get() = translucentDraft.renderedSamples
    private val live = ArrayList<StrokeSample>()
    private var penId = MotionEvent.INVALID_POINTER_ID
    private var penTool = MotionEvent.TOOL_TYPE_UNKNOWN
    val hasPenContact get() = penId != MotionEvent.INVALID_POINTER_ID
    val topDraft get() = !imageSelection.enabled && !strokeSelection.enabled && document?.topDraft == true
    var onLayerBlocked: (() -> Unit)? = null
    val hasTranslucentDraft get() = live.isNotEmpty() && !drawingLine && shape == null &&
        draftStyle.isTranslucent && topDraft

    fun translucentBounds(start: Int = 0) = BasicPen.bounds(live.subList(maxOf(0, start - 1), live.size), draftSize, draftStyle)

    fun drawTranslucentDraft(canvas: Canvas) =
        translucentDraft.draw(canvas, view.width, view.height, live, draftSize, draftStyle, draftColor)

    fun translucentTerminalChanges(start: Int, pixels: Rect) =
        translucentDraft.appendChanges(view.width, view.height, live, start, draftSize, draftStyle, draftColor, pixels)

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
        return true
    }

    fun overview() {
        // A toolbar accessibility action can arrive even while the sheet owns the pointer stream.
        if (penId != MotionEvent.INVALID_POINTER_ID) return
        val ink = document?.sceneBounds()
        if (camera.fitInk(ink, view.paddingLeft, view.paddingTop, view.width - view.paddingRight, view.height - view.paddingBottom)) {
            navPreview.end()
            taps.cancel()
            navigation.cancel() // Do not bridge a resting pair's old centroid across this camera change.
            redraw()
        }
    }

    fun cancelGesture() {
        imageSelection.cancelDrag()
        strokeSelection.cancelDrag()
        resetGesture(keepTap = false)
    }

    private fun resetGesture(keepTap: Boolean) {
        view.removeCallbacks(hold)
        shape = null
        holdPoint = null
        drawingLine = false
        drawingShape = false
        if (!keepTap) taps.cancel()
        fingers.clear()
        front?.finish()
        val inkDraft = live.isNotEmpty()
        if (inkDraft && draftStyle.isTranslucent) translucentDraft.reset()
        val preview = eraser?.previewBounds
        live.clear()
        eraser = null // Dropping the pending sweep restores its preview; nothing was committed.
        penId = MotionEvent.INVALID_POINTER_ID
        val settledNav = navPreview.end()
        navigation.cancel()
        if (inkDraft || settledNav) redraw() else preview?.let(::repaint)
    }

    fun touch(event: MotionEvent, prepared: StylusSampleBatch? = null): Boolean {
        val doc = document ?: return true // No editable page during (or after failed) recovery.
        if (imageSelection.enabled) {
            imageSelection.touch(event, doc) { id, bounds -> commitEdit { it.moveImage(id, bounds) } }
            return true
        }
        if (strokeSelection.enabled) {
            if (event.pointerCount == 2 && !strokeSelection.hasSelection) {
                navigate(event)
            } else {
                strokeSelection.touch(event, doc) { ids, dx, dy, px, py, scale, angleRad ->
                    commitEdit { it.transformStrokes(ids, dx, dy, px, py, scale, angleRad) }
                }
            }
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
        if (undoGesture != null && !hasPenContact) trackTaps(event)
        if (down && penId == MotionEvent.INVALID_POINTER_ID) {
            val tool = event.getToolType(index)
            if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
                navigation.cancel() // Including fingers already resting on the sheet, even after pen lift.
                if (!doc.canEditActive) {
                    onLayerBlocked?.invoke()
                    return true
                }
                if (event.getX(index) >= 0 && event.getX(index) < view.width &&
                    event.getY(index) >= 0 && event.getY(index) < view.height) {
                    penId = event.getPointerId(index)
                    penTool = tool
                    if (Build.VERSION.SDK_INT < 30) view.requestUnbufferedDispatch(event)
                    // Latch mode and convert the 8-view-pixel eraser radius once at contact.
                    if (eraseWithNib || partialErase || tool == MotionEvent.TOOL_TYPE_ERASER ||
                        event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY != 0) {
                        val radius = camera.worldLength(8.0)
                        eraser = if (partialErase) PartialEraser(doc, radius) else StrokeEraser(doc, radius)
                    } else {
                        draftSize = penSize
                        draftStyle = penStyle
                        draftColor = inkColor
                        drawingLine = lineTool
                        drawingShape = recognizeShapes && !drawingLine
                        if (topDraft && !drawingLine && front != null) {
                            front?.begin()
                        }
                    }
                }
            }
        }

        val canceledUp = up && Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0
        if (penId == MotionEvent.INVALID_POINTER_ID) {
            if (canceledUp) { navigation.cancel(); taps.cancel() } else if (!taps.pending) navigate(event)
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
            val changed = appendSamples(event, i, sweep, prepared) ?: run { cancelGesture(); return true }
            if (drawingShape) updateHold(ending)
            if (ending) {
                val before = doc.revision
                val count = doc.strokeCount
                val preview = sweep?.previewBounds
                commitEdit { document ->
                    val fitted = shape
                    when {
                        sweep != null -> sweep.commit()
                        fitted != null -> document.addRecognizedStroke(live, fitted, draftSize, draftStyle, draftColor)
                        else -> document.addStroke(draft(), draftSize, draftStyle, draftColor)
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
                penId = MotionEvent.INVALID_POINTER_ID
                eraser = null
                if (doc.revision != before) {
                    if (!retained) {
                        previous?.let(::repaint) // The final endpoint may move away from the last preview.
                        redrawEdit(before)
                    }
                } else if (sweep != null) preview?.let(::repaint)
                else if (changed) redraw()
            } else if (front?.active == true) {
                front?.append(camera, live, start, draftSize, draftStyle, draftColor)
            } else if (sweep != null) sweep.takeDamage()?.let(::repaint)
            else if (changed) {
                if (replacing) {
                    val bounds = checkNotNull(draftBounds())
                    repaint(previous?.union(bounds) ?: bounds)
                } else if (!drawingLine && shape == null && canRepairDraft()) {
                    // The prefix didn't change. Include its last point for the joining segment.
                    repaint(BasicPen.bounds(live.subList(maxOf(0, start - 1), live.size), draftSize, draftStyle))
                } else redraw()
            }
        }
        return true
    }

    // Null discards a malformed contact; never commit a partial stroke or bridge an invalid sweep.
    private fun appendSamples(event: MotionEvent, i: Int, sweep: EraseGesture?, prepared: StylusSampleBatch?): Boolean? {
        var redraw = false
        fun append(x: Float, y: Float, time: Long, pressure: Float): Boolean {
            val wx = camera.worldX(x.toDouble(), y.toDouble())
            val wy = camera.worldY(y.toDouble(), x.toDouble())
            if (!wx.isFinite() || !wy.isFinite() || !pressure.isFinite()) return false
            if (sweep == null) {
                val sample = StrokeSample(wx, wy, time, pressure)
                if (drawingLine && live.size == 2) live[1] = sample else live.add(sample)
                if (drawingShape && live.size > 1) {
                    val anchor = holdPoint
                    if (anchor != null && hypot(wx - anchor.x, wy - anchor.y) > camera.worldLength(slop.toDouble())) {
                        view.removeCallbacks(hold)
                        shape = null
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
        drawingLine && live.size > 1 -> ShapeInk.line(live.first(), live.last())
        else -> live
    }

    private fun draftBounds(): InkBounds? = draft().takeIf { it.isNotEmpty() }?.let {
        BasicPen.bounds(it, draftSize, draftStyle)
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
        if (event.pointerCount > 2 || (0 until event.pointerCount).any {
                event.getToolType(it) != MotionEvent.TOOL_TYPE_FINGER
            } || (Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0)) {
            taps.cancel()
            return
        }
        if (action == MotionEvent.ACTION_DOWN) {
            taps.begin(event.eventTime, event.getX(i), event.getY(i))
            fingers[event.getPointerId(i)] = event.getX(i) to event.getY(i)
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            taps.join(event.eventTime)
            fingers[event.getPointerId(i)] = event.getX(i) to event.getY(i)
        }
        if (!taps.pending) return
        for (j in 0 until event.pointerCount) {
            val (x, y) = fingers[event.getPointerId(j)] ?: continue
            if (!taps.inside(event.getX(j), event.getY(j), x, y) ||
                (0 until event.historySize).any { h ->
                    !taps.inside(event.getHistoricalX(j, h), event.getHistoricalY(j, h), x, y)
                }) taps.move(false)
        }
        if (action == MotionEvent.ACTION_POINTER_UP) taps.leave(event.eventTime)
        if (action == MotionEvent.ACTION_UP) {
            navigation.clearPair()
            if (taps.end(event.eventTime)) undoGesture?.invoke()
        }
    }

    private fun navigate(event: MotionEvent) {
        fun settleNav() {
            if (navPreview.end()) redraw()
        }
        fun pair(a: Int, b: Int, allowPreview: Boolean = false) {
            if (event.getToolType(a) != MotionEvent.TOOL_TYPE_FINGER || event.getToolType(b) != MotionEvent.TOOL_TYPE_FINGER) {
                navigation.clearPair()
                settleNav()
            } else {
                if (allowPreview && !navPreview.isActive) {
                    val doc = document
                    if (doc != null) {
                        navPreview.begin(view.width, view.height, camera, doc) { target ->
                            drawCommitted(target, doc, null, false)
                        }
                    }
                }
                if (navigation.update(event.getPointerId(a), event.getX(a), event.getY(a),
                        event.getPointerId(b), event.getX(b), event.getY(b))) redraw()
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
            pen.draw(canvas, draft(), draftSize, style = draftStyle, color = draftColor)
            true
        }
    }

    private fun drawCommitted(canvas: Canvas, document: StrokeDocument, sweep: EraseGesture?, insertDraftInStack: Boolean): Boolean {
        // SurfaceHolder may expand the requested damage; redraw its actual clip in painter order.
        grid.draw(canvas, paperGrid)
        val clip = canvas.clipBounds
        val bounds = camera.worldBounds(clip.left - 1.0, clip.top - 1.0, clip.right + 1.0, clip.bottom + 1.0)
        var pendingDraft = insertDraftInStack
        inkTimings.measure(VECTOR_REPLAY) {
            fun beforeLayer(id: Long) {
                if (insertDraftInStack && pendingDraft && document.isAboveActive(id)) {
                    pen.draw(canvas, draft(), draftSize, style = draftStyle, color = draftColor)
                    pendingDraft = false
                }
            }
            val strokes = document.visibleStrokesIn(bounds.left, bounds.top, bounds.right, bounds.bottom)
            val imageRows = if (document.hasImages) document.images else emptyList()
            replayScene(document.layers, imageRows, strokes, { image ->
                val area = imageSelection.bounds(image)
                if (area.intersects(bounds)) {
                    beforeLayer(image.layerId)
                    images.draw(canvas, image, area)
                }
            }, { stroke ->
                beforeLayer(stroke.layerId)
                val visible = if (sweep == null) stroke else sweep.preview(stroke)
                if (visible != null) pen.draw(canvas, if (strokeSelection.enabled) strokeSelection.preview(visible) else visible)
            })
        }
        return pendingDraft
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
            val cached = hasTranslucentDraft && drawTranslucentDraft(canvas)
            if (!cached) pen.draw(canvas, draft(), draftSize, style = draftStyle, color = draftColor)
        }
        if (imageSelection.enabled) imageSelection.draw(canvas, document)
        if (strokeSelection.enabled) strokeSelection.draw(canvas, document)
    }
}
