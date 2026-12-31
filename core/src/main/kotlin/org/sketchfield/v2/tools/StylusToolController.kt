package org.sketchfield.v2.tools

import kotlin.math.abs
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush

/** Pure-Kotlin mirror of top-level stylus interaction mode. */
enum class StylusToolMode {
    DRAW,
    ERASER,
    FILL,
    LASSO,
    SHAPE,
    TEXT,
}

/** Mutually exclusive in-flight stylus/selection tool gesture state. */
sealed interface StylusGesture {
    data object Idle : StylusGesture

    class SelectionDrag(
        val pointerId: Int,
        val startWx: Double,
        val startWy: Double,
        var dx: Double = 0.0,
        var dy: Double = 0.0,
    ) : StylusGesture

    class ShapeDraw(
        val pointerId: Int,
        val start: InputPoint,
        var end: InputPoint,
    ) : StylusGesture

    class LassoDraw(
        val pointerId: Int,
        val poly: ArrayList<InputPoint>,
    ) : StylusGesture

    class FreehandDraw(
        val pointerId: Int,
        var rulerLockedEdge: Int = 0,
    ) : StylusGesture

    class EraserSweep(
        val pointerId: Int,
    ) : StylusGesture
}

/** Explicit live hold-to-snap preview state (shared by BOOX raw ink and GPU freehand). */
sealed interface LiveSnapPreview {
    data object None : LiveSnapPreview
    data class Visible(
        val brush: ProductBrush,
        val color: PaletteColor,
        val widthScale: Float,
        val samples: PackedSamples,
    ) : LiveSnapPreview
}

/** Side effects returned by [StylusToolController] for the host view to execute. */
data class StylusEffect(
    val wysiwygContactChanged: Boolean? = null,
    val redrawNow: Boolean = false,
    val redrawBounds: WorldBounds? = null,
    val interactiveRedraw: Boolean = false,
    val interactiveBounds: WorldBounds? = null,
    val antiGhostSettle: Boolean = false,
    val invalidateScene: Boolean = false,
    val clearNavBackdrop: Boolean = false,
    val documentMutated: Boolean = false,
    val selectionChanged: Boolean = false,
    val syncFastInk: Boolean = false,
    val scheduleHoldSnapTimer: Boolean = false,
    val cancelHoldSnapTimer: Boolean = false,
    val textTapWorld: Pair<Double, Double>? = null,
    val fillTapWorld: Pair<Double, Double>? = null,
) {
    companion object {
        val NONE = StylusEffect()
    }
}

/**
 * Pure-Kotlin state machine owning all stylus/WYSIWYG tool interactions:
 * [FreehandTool], symmetry-aware [EraserTool], [ShapeGenerator], [LassoSelector],
 * selection dragging, and live [HoldSnapMachine] previews.
 */
class StylusToolController {
    val freehandTool = FreehandTool()
    val eraserTool = EraserTool()
    val holdSnap = HoldSnapMachine()
    val selectedIds = LinkedHashSet<Long>()

    var gesture: StylusGesture = StylusGesture.Idle
        private set
    var liveSnapPreview: LiveSnapPreview = LiveSnapPreview.None

    val isIdle: Boolean get() = gesture is StylusGesture.Idle
    val hasSelection: Boolean get() = selectedIds.isNotEmpty()
    val hiddenObjectIds: Set<Long>
        get() = if (gesture is StylusGesture.SelectionDrag) selectedIds else eraserTool.pendingRemovedIds

    fun clearLiveSnap() {
        holdSnap.reset()
        liveSnapPreview = LiveSnapPreview.None
    }

    fun selectionBounds(document: SceneDocument): WorldBounds? {
        var acc: WorldBounds? = null
        for (obj in document.objects) {
            if (obj.id in selectedIds) acc = acc?.union(obj.bounds) ?: obj.bounds
        }
        return acc
    }

    fun clearSelection(): StylusEffect {
        val dragging = gesture is StylusGesture.SelectionDrag
        if (selectedIds.isEmpty() && !dragging) return StylusEffect.NONE
        selectedIds.clear()
        if (dragging) gesture = StylusGesture.Idle
        return StylusEffect(
            wysiwygContactChanged = if (dragging) false else null,
            syncFastInk = true,
            redrawNow = true,
            selectionChanged = true,
        )
    }

    fun cancel(requestRedrawOnChange: Boolean): StylusEffect {
        clearLiveSnap()
        return when (gesture) {
            StylusGesture.Idle -> StylusEffect(cancelHoldSnapTimer = true)
            is StylusGesture.FreehandDraw -> {
                gesture = StylusGesture.Idle
                freehandTool.onCancel()
                StylusEffect(
                    wysiwygContactChanged = false,
                    cancelHoldSnapTimer = true,
                    redrawNow = requestRedrawOnChange,
                )
            }
            is StylusGesture.EraserSweep -> {
                gesture = StylusGesture.Idle
                eraserTool.onCancel()
                StylusEffect(
                    wysiwygContactChanged = false,
                    cancelHoldSnapTimer = true,
                    redrawNow = requestRedrawOnChange,
                )
            }
            is StylusGesture.SelectionDrag,
            is StylusGesture.ShapeDraw,
            is StylusGesture.LassoDraw,
            -> {
                gesture = StylusGesture.Idle
                StylusEffect(
                    wysiwygContactChanged = false,
                    cancelHoldSnapTimer = true,
                    redrawNow = requestRedrawOnChange,
                )
            }
        }
    }

    fun onHoldSnapTimeout(shapeRecognition: Boolean, cameraScale: Double): StylusEffect {
        if (!shapeRecognition || gesture !is StylusGesture.FreehandDraw || !freehandTool.active || holdSnap.isSnapped) {
            return StylusEffect.NONE
        }
        val pts = freehandTool.draftPoints
        if (pts.size < 5) return StylusEffect.NONE
        val snapped = holdSnap.onHoldTimeout(PackedSamples.from(pts), cameraScale) ?: return StylusEffect.NONE
        liveSnapPreview = LiveSnapPreview.Visible(
            freehandTool.draftBrush,
            freehandTool.draftColor,
            freehandTool.draftWidthScale,
            snapped,
        )
        return StylusEffect(antiGhostSettle = true, redrawNow = true)
    }

    fun onDown(
        pointerId: Int,
        sx: Float,
        sy: Float,
        wx: Double,
        wy: Double,
        isStylus: Boolean,
        isEraser: Boolean,
        mode: StylusToolMode,
        shapeRecognition: Boolean,
        toolState: ToolState,
        camera: Camera,
        document: SceneDocument,
        symmetry: SymmetryGuide,
        sampleProvider: (StylusGesture.FreehandDraw?) -> InputPoint,
    ): StylusEffect {
        val sb = selectionBounds(document)
        if (sb != null && sb.expand(16.0 / camera.scale).intersects(wx, wy, wx, wy)) {
            gesture = StylusGesture.SelectionDrag(pointerId, wx, wy)
            return StylusEffect(wysiwygContactChanged = true)
        }
        var clearedSelection = false
        if (hasSelection && isStylus && mode != StylusToolMode.LASSO) {
            selectedIds.clear()
            clearedSelection = true
        }
        if (!isStylus) {
            return if (clearedSelection) {
                StylusEffect(syncFastInk = true, redrawNow = true, selectionChanged = true)
            } else {
                StylusEffect.NONE
            }
        }

        return when {
            isEraser -> {
                gesture = StylusGesture.EraserSweep(pointerId)
                val dmg = eraserTool.onDown(sampleProvider(null), toolState, camera, document, symmetry)
                StylusEffect(
                    wysiwygContactChanged = true,
                    redrawNow = dmg != null || clearedSelection,
                    redrawBounds = if (clearedSelection || symmetry.active) null else dmg,
                    syncFastInk = clearedSelection,
                    selectionChanged = clearedSelection,
                )
            }
            mode == StylusToolMode.LASSO -> {
                val poly = ArrayList<InputPoint>(64).apply { add(sampleProvider(null)) }
                gesture = StylusGesture.LassoDraw(pointerId, poly)
                StylusEffect(
                    wysiwygContactChanged = true,
                    redrawNow = true,
                    syncFastInk = clearedSelection,
                    selectionChanged = clearedSelection,
                )
            }
            mode == StylusToolMode.SHAPE -> {
                val pt = sampleProvider(null)
                gesture = StylusGesture.ShapeDraw(pointerId, pt, pt)
                StylusEffect(
                    wysiwygContactChanged = true,
                    redrawNow = true,
                    syncFastInk = clearedSelection,
                    selectionChanged = clearedSelection,
                )
            }
            mode == StylusToolMode.TEXT -> StylusEffect(
                textTapWorld = wx to wy,
                syncFastInk = clearedSelection,
                redrawNow = clearedSelection,
                selectionChanged = clearedSelection,
            )
            mode == StylusToolMode.FILL -> StylusEffect(
                fillTapWorld = wx to wy,
                syncFastInk = clearedSelection,
                redrawNow = clearedSelection,
                selectionChanged = clearedSelection,
            )
            else -> {
                clearLiveSnap()
                val fh = StylusGesture.FreehandDraw(pointerId)
                gesture = fh
                val pt = sampleProvider(fh)
                val dmg = freehandTool.onDown(pt, toolState, camera, document)
                val startSnap = holdSnap.start(sx, sy, shapeRecognition)
                StylusEffect(
                    wysiwygContactChanged = true,
                    redrawNow = dmg != null || clearedSelection,
                    redrawBounds = if (clearedSelection || symmetry.active) null else dmg,
                    syncFastInk = clearedSelection,
                    selectionChanged = clearedSelection,
                    cancelHoldSnapTimer = !startSnap,
                    scheduleHoldSnapTimer = startSnap,
                )
            }
        }
    }

    fun onMoveSelection(wx: Double, wy: Double): StylusEffect {
        val g = gesture as? StylusGesture.SelectionDrag ?: return StylusEffect.NONE
        g.dx = wx - g.startWx
        g.dy = wy - g.startWy
        return StylusEffect(interactiveRedraw = true)
    }

    fun onMoveShape(pt: InputPoint): StylusEffect {
        val g = gesture as? StylusGesture.ShapeDraw ?: return StylusEffect.NONE
        g.end = pt
        return StylusEffect(interactiveRedraw = true)
    }

    fun onMoveLasso(pt: InputPoint): StylusEffect {
        val g = gesture as? StylusGesture.LassoDraw ?: return StylusEffect.NONE
        g.poly.add(pt)
        return StylusEffect(interactiveRedraw = true)
    }

    fun onMoveFreehand(
        sx: Float,
        sy: Float,
        samples: List<InputPoint>,
        shapeRecognition: Boolean,
        toolState: ToolState,
        camera: Camera,
        document: SceneDocument,
        symmetry: SymmetryGuide,
    ): StylusEffect {
        if (gesture !is StylusGesture.FreehandDraw) return StylusEffect.NONE
        if (holdSnap.isSnapped) {
            val lastPt = samples.lastOrNull()
            return when (val act = holdSnap.onMove(sx, sy, shapeRecognition) { lastPt }) {
                is HoldSnapMoveAction.UpdateRubberbandLine -> {
                    val prev = liveSnapPreview as? LiveSnapPreview.Visible
                    if (prev != null) {
                        liveSnapPreview = prev.copy(samples = act.samples)
                        StylusEffect(interactiveRedraw = true)
                    } else {
                        StylusEffect.NONE
                    }
                }
                else -> StylusEffect.NONE
            }
        }
        var dmg: WorldBounds? = null
        for (pt in samples) {
            freehandTool.onMove(pt, toolState, camera, document)?.let {
                dmg = dmg?.union(it) ?: it
            }
        }
        val reschedule = holdSnap.onMove(sx, sy, shapeRecognition) { null } == HoldSnapMoveAction.RescheduleTimer
        return StylusEffect(
            interactiveRedraw = dmg != null,
            interactiveBounds = if (symmetry.active) null else dmg,
            scheduleHoldSnapTimer = reschedule,
        )
    }

    fun onMoveEraser(
        samples: List<InputPoint>,
        toolState: ToolState,
        camera: Camera,
        document: SceneDocument,
        symmetry: SymmetryGuide,
    ): StylusEffect {
        if (gesture !is StylusGesture.EraserSweep) return StylusEffect.NONE
        val prevCursor = eraserTool.activeCursorWorld
        var dmg: WorldBounds? = null
        for (pt in samples) {
            eraserTool.onMove(pt, toolState, camera, document, symmetry)?.let {
                dmg = dmg?.union(it) ?: it
            }
        }
        val curCursor = eraserTool.activeCursorWorld
        val cursorPad = 4.0 / camera.scale.coerceAtLeast(0.05)
        var cursorBounds: WorldBounds? = null
        if (prevCursor != null) {
            cursorBounds = cursorBoundsFor(prevCursor.first, prevCursor.second, prevCursor.third + cursorPad, symmetry)
        }
        if (curCursor != null) {
            val curBounds = cursorBoundsFor(curCursor.first, curCursor.second, curCursor.third + cursorPad, symmetry)
            cursorBounds = cursorBounds?.union(curBounds) ?: curBounds
        }
        val hitDmg = dmg
        // Only pass tight single-cursor bounds when symmetry is off; under 2/4-way symmetry,
        // unioning opposite quadrant cursors creates a giant bounding box that bloats sceneBitmap
        // clip damage (while the cursor ring itself is just an overlay, not committed scene damage).
        val dirty = when {
            hitDmg != null -> hitDmg
            !symmetry.active -> cursorBounds
            else -> null
        }
        return StylusEffect(
            interactiveRedraw = true,
            interactiveBounds = dirty,
        )
    }

    private fun cursorBoundsFor(wx: Double, wy: Double, r: Double, symmetry: SymmetryGuide): WorldBounds {
        if (!symmetry.active) return WorldBounds(wx - r, wy - r, wx + r, wy + r)
        var acc: WorldBounds? = null
        for ((mx, my) in symmetry.mirrorPoints(wx, wy)) {
            val b = WorldBounds(mx - r, my - r, mx + r, my + r)
            acc = acc?.union(b) ?: b
        }
        return acc ?: WorldBounds(wx - r, wy - r, wx + r, wy + r)
    }

    fun onUp(
        liftedPointerId: Int,
        shapeKind: ShapeKind,
        angleSnap: Boolean,
        shapeRecognition: Boolean,
        toolState: ToolState,
        camera: Camera,
        document: SceneDocument,
        symmetry: SymmetryGuide,
        lineStyle: LineStyle = LineStyle.SOLID,
        endSampleProvider: (StylusGesture.FreehandDraw?) -> InputPoint,
    ): StylusEffect {
        return when (val g = gesture) {
        StylusGesture.Idle -> StylusEffect.NONE
        is StylusGesture.SelectionDrag -> {
            if (liftedPointerId != g.pointerId) return StylusEffect.NONE
            gesture = StylusGesture.Idle
            val sb = selectionBounds(document)
            var mutated = false
            if (sb != null && (abs(g.dx) > 0.5 || abs(g.dy) > 0.5)) {
                val cx = (sb.left + sb.right) * 0.5; val cy = (sb.top + sb.bottom) * 0.5
                mutated = document.transformObjects(selectedIds.toSet(), g.dx, g.dy, cx, cy)
            }
            StylusEffect(
                wysiwygContactChanged = false,
                invalidateScene = mutated,
                documentMutated = mutated,
                antiGhostSettle = true,
                redrawNow = true,
                selectionChanged = true,
            )
        }
        is StylusGesture.ShapeDraw -> {
            if (liftedPointerId != g.pointerId) return StylusEffect.NONE
            gesture = StylusGesture.Idle
            val endPt = endSampleProvider(null)
            val worldScale = ProductBrush.worldScaleForZoom(toolState.widthScale, camera.scale)
            var mutated = false
            if (shapeKind == ShapeKind.ARROW && lineStyle != LineStyle.SOLID) {
                val (shaft, head) = ShapeGenerator.buildArrowParts(g.start, endPt, angleSnap)
                val items = ArrayList<Pair<PackedSamples, LineStyle>>(if (symmetry.active) 8 else 2)
                if (shaft.size >= 2) {
                    for (batch in symmetry.mirrorBatches(PackedSamples.from(shaft))) {
                        items.add(batch to lineStyle)
                    }
                }
                if (head.size >= 2) {
                    for (batch in symmetry.mirrorBatches(PackedSamples.from(head))) {
                        items.add(batch to LineStyle.SOLID)
                    }
                }
                if (items.isNotEmpty()) {
                    document.addStyledStrokeBatch(toolState.brush, toolState.color, worldScale, items)
                    mutated = true
                }
            } else {
                val pts = ShapeGenerator.build(shapeKind, g.start, endPt, angleSnap)
                if (pts.size >= 2) {
                    val samples = PackedSamples.from(pts)
                    if (symmetry.active) {
                        val batches = symmetry.mirrorBatches(samples)
                        if (batches.isNotEmpty()) {
                            document.addStrokeBatch(toolState.brush, toolState.color, worldScale, batches, lineStyle = lineStyle)
                            mutated = true
                        }
                    } else {
                        mutated = document.addStroke(toolState.brush, toolState.color, worldScale, samples, lineStyle = lineStyle) != null
                    }
                }
            }
            StylusEffect(
                wysiwygContactChanged = false,
                invalidateScene = mutated,
                clearNavBackdrop = mutated,
                documentMutated = mutated,
                antiGhostSettle = true,
                redrawNow = true,
            )
        }
        is StylusGesture.LassoDraw -> {
            if (liftedPointerId != g.pointerId) return StylusEffect.NONE
            gesture = StylusGesture.Idle
            g.poly.add(endSampleProvider(null))
            val picked = LassoSelector.select(document, g.poly, tapTolerance = 16.0 / camera.scale)
            selectedIds.clear()
            selectedIds.addAll(picked)
            StylusEffect(
                wysiwygContactChanged = false,
                syncFastInk = true,
                antiGhostSettle = true,
                redrawNow = true,
                selectionChanged = true,
            )
        }
        is StylusGesture.FreehandDraw -> {
            if (liftedPointerId != g.pointerId) return StylusEffect.NONE
            gesture = StylusGesture.Idle
            val pt = endSampleProvider(g)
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
                    ?: (if (toolState.smoothing > 0.01f && raw.size >= 4) raw.smoothed(toolState.smoothing) else raw)
                        .decimated(
                            posEpsWorld = 0.35 / camera.scale.coerceAtLeast(0.05),
                            checkPressure = b.pressureSensitive,
                            checkTilt = b == ProductBrush.PENCIL,
                        )
                if (symmetry.active) {
                    document.addStrokeBatch(b, col, sc, symmetry.mirrorBatches(finalSamples))
                    StylusEffect(
                        wysiwygContactChanged = false,
                        cancelHoldSnapTimer = true,
                        invalidateScene = true,
                        clearNavBackdrop = true,
                        documentMutated = true,
                        antiGhostSettle = snapped != null,
                        redrawNow = true,
                        redrawBounds = document.lastDamageBounds,
                    )
                } else {
                    val added = document.addStroke(b, col, sc, finalSamples)
                    val dmg = added?.bounds?.union(WorldBounds.ofPoints(raw, b.maxRadius(sc))) ?: added?.bounds
                    StylusEffect(
                        wysiwygContactChanged = false,
                        cancelHoldSnapTimer = true,
                        invalidateScene = added != null,
                        clearNavBackdrop = added != null,
                        documentMutated = added != null,
                        antiGhostSettle = snapped != null,
                        redrawNow = true,
                        redrawBounds = dmg,
                        syncFastInk = true,
                    )
                }
            } else {
                StylusEffect(
                    wysiwygContactChanged = false,
                    cancelHoldSnapTimer = true,
                    redrawNow = true,
                )
            }
        }
        is StylusGesture.EraserSweep -> {
            if (liftedPointerId != g.pointerId) return StylusEffect.NONE
            gesture = StylusGesture.Idle
            val pt = endSampleProvider(null)
            val before = document.revision
            val dmg = eraserTool.onUp(pt, toolState, camera, document, symmetry)
            val mutated = document.revision != before
            StylusEffect(
                wysiwygContactChanged = false,
                invalidateScene = mutated,
                clearNavBackdrop = mutated,
                documentMutated = mutated,
                redrawNow = true,
                redrawBounds = dmg,
                syncFastInk = true,
            )
        }
        }
    }
}
