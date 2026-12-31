package org.sketchfield.v2.tools

import kotlin.math.hypot
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.CanvasObject
import org.sketchfield.v2.document.FillObject
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.PressureFeel
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusProfile

/** Eraser behavior: whole-stroke deletion or analytical partial-line splitting. */
enum class EraserStyle(val wire: Int, val label: String) {
    STROKE(0, "Stroke"),
    PARTIAL(1, "Partial"),
    ;

    companion object {
        fun decode(wire: Int): EraserStyle = entries.firstOrNull { it.wire == wire } ?: PARTIAL
    }
}

/** Active tool configuration shared by UI, CanvasTool implementations, and BOOX raw ink adapter. */
data class ToolState(
    val brush: ProductBrush = ProductBrush.PENCIL,
    val color: PaletteColor = PaletteColor.GRAY_DARK,
    val widthScale: Float = 1.0f,
    val smoothing: Float = 0.15f,
    val flow: Float = 1.0f,
    val pressureFeel: PressureFeel = PressureFeel.BALANCED,
    val stylusProfile: StylusProfile = StylusProfile.DEFAULT,
    val eraserMode: Boolean = false,
    val eraserStyle: EraserStyle = EraserStyle.STROKE,
    val eraserRadiusPx: Float = 16f,
    val paperTone: PaperTone = PaperTone.WHITE,
)

/**
 * Clean pluggable tool contract eliminating mega-if/else touch trees.
 * Every tool owns its transient live state and commits atomic edits into [SceneDocument].
 */
interface CanvasTool {
    val active: Boolean
    fun onDown(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds?
    fun onMove(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds?
    fun onUp(point: InputPoint?, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds?
    fun onCancel(): WorldBounds?
}

/** Freehand drawing tool for all 5 Product Sketching brushes (Pencil, Fineliner, Contour, Marker, Brush). */
class FreehandTool : CanvasTool {
    data class FinishedDraft(
        val brush: ProductBrush,
        val color: PaletteColor,
        val widthScale: Float,
        val smoothing: Float,
        val points: List<InputPoint>,
    )

    sealed interface State {
        data object Idle : State
        class Drawing(
            val brush: ProductBrush,
            val color: PaletteColor,
            val widthScale: Float,
            val smoothing: Float,
            val points: ArrayList<InputPoint>,
        ) : State
    }

    var state: State = State.Idle
        private set

    override val active: Boolean get() = state is State.Drawing
    val draftBrush: ProductBrush get() = (state as? State.Drawing)?.brush ?: ProductBrush.PENCIL
    val draftColor: PaletteColor get() = (state as? State.Drawing)?.color ?: PaletteColor.BLACK
    val draftWidthScale: Float get() = (state as? State.Drawing)?.widthScale ?: 1f
    val draftPoints: List<InputPoint> get() = (state as? State.Drawing)?.points ?: emptyList()

    override fun onDown(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? {
        if (!document.canEditActive) return null
        val scale = ProductBrush.worldScaleForZoom(state.widthScale, camera.scale)
        val pts = ArrayList<InputPoint>(256).apply { add(point) }
        this.state = State.Drawing(
            brush = state.brush,
            color = state.color,
            widthScale = scale,
            smoothing = state.smoothing,
            points = pts,
        )
        val r = state.brush.maxRadius(scale)
        return WorldBounds(point.x - r, point.y - r, point.x + r, point.y + r)
    }

    override fun onMove(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? {
        val drawing = this.state as? State.Drawing ?: return null
        val prev = drawing.points.lastOrNull() ?: return null
        val minStep = 0.6 / camera.scale.coerceAtLeast(0.1)
        if (hypot(point.x - prev.x, point.y - prev.y) < minStep &&
            kotlin.math.abs(point.pressure - prev.pressure) < 0.015f) {
            return null
        }
        drawing.points.add(point)
        val r = drawing.brush.maxRadius(drawing.widthScale)
        return WorldBounds(
            minOf(prev.x, point.x) - r,
            minOf(prev.y, point.y) - r,
            maxOf(prev.x, point.x) + r,
            maxOf(prev.y, point.y) + r,
        )
    }

    /** Transition from Drawing -> Idle and return the completed draft for custom commit pipelines. */
    fun finishDraft(point: InputPoint?): FinishedDraft? {
        val drawing = this.state as? State.Drawing ?: return null
        this.state = State.Idle
        if (point != null && (drawing.points.isEmpty() || point != drawing.points.last())) {
            drawing.points.add(point)
        }
        return FinishedDraft(
            brush = drawing.brush,
            color = drawing.color,
            widthScale = drawing.widthScale,
            smoothing = drawing.smoothing,
            points = drawing.points,
        )
    }

    override fun onUp(point: InputPoint?, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? {
        val finished = finishDraft(point) ?: return null
        if (finished.points.isEmpty()) return null
        val raw = PackedSamples.from(finished.points)
        val smoothed = if (finished.smoothing > 0.01f && raw.size >= 4) raw.smoothed(finished.smoothing) else raw
        val finalSamples = smoothed.decimated(
            posEpsWorld = 0.35 / camera.scale.coerceAtLeast(0.05),
            checkPressure = finished.brush.pressureSensitive,
            checkTilt = finished.brush == ProductBrush.PENCIL,
        )
        val added = document.addStroke(finished.brush, finished.color, finished.widthScale, finalSamples)
        return added?.bounds
    }

    override fun onCancel(): WorldBounds? {
        val drawing = this.state as? State.Drawing ?: return null
        this.state = State.Idle
        if (drawing.points.isEmpty()) return null
        return WorldBounds.ofPoints(PackedSamples.from(drawing.points), drawing.brush.maxRadius(drawing.widthScale))
    }
}

/** Whole-stroke sweep eraser operating on the unified SceneDocument. */
class EraserTool : CanvasTool {
    sealed interface State {
        data object Idle : State
        class Sweeping(
            val style: EraserStyle,
            val worldRadius: Double,
            var prevX: Double,
            var prevY: Double,
            var lastX: Double,
            var lastY: Double,
            val markedIds: LinkedHashSet<Long> = LinkedHashSet(),
            val partialSurvivors: LinkedHashMap<Long, List<StrokeObject>> = LinkedHashMap(),
        ) : State
    }

    var state: State = State.Idle
        private set

    override val active: Boolean get() = state is State.Sweeping
    val pendingRemovedIds: Set<Long> get() = (state as? State.Sweeping)?.markedIds ?: emptySet()

    /** Surviving split sub-strokes to render live over hidden original strokes during a partial sweep. */
    val partialPreviewStrokes: List<StrokeObject>
        get() {
            val sweeping = state as? State.Sweeping ?: return emptyList()
            if (sweeping.partialSurvivors.isEmpty()) return emptyList()
            val out = ArrayList<StrokeObject>()
            for (list in sweeping.partialSurvivors.values) out.addAll(list)
            return out
        }

    /** Previous world-space eraser cursor `(wx, wy, worldRadius)` while sweeping, or `null` when idle. */
    val prevCursorWorld: Triple<Double, Double, Double>?
        get() {
            val s = state as? State.Sweeping ?: return null
            return Triple(s.prevX, s.prevY, s.worldRadius)
        }

    /** Current world-space eraser cursor `(wx, wy, worldRadius)` while sweeping, or `null` when idle. */
    val activeCursorWorld: Triple<Double, Double, Double>?
        get() {
            val s = state as? State.Sweeping ?: return null
            return Triple(s.lastX, s.lastY, s.worldRadius)
        }

    override fun onDown(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? =
        onDown(point, state, camera, document, symmetry = null)

    fun onDown(
        point: InputPoint,
        state: ToolState,
        camera: Camera,
        document: SceneDocument,
        symmetry: SymmetryGuide?,
    ): WorldBounds? {
        if (!document.canEditActive) return null
        val sweeping = State.Sweeping(
            style = state.eraserStyle,
            worldRadius = (state.eraserRadiusPx / camera.scale.coerceAtLeast(0.05)).coerceAtLeast(2.0),
            prevX = point.x,
            prevY = point.y,
            lastX = point.x,
            lastY = point.y,
        )
        this.state = sweeping
        return sweepMirrored(sweeping, point.x, point.y, document, symmetry)
    }

    override fun onMove(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? =
        onMove(point, state, camera, document, symmetry = null)

    fun onMove(
        point: InputPoint,
        state: ToolState,
        camera: Camera,
        document: SceneDocument,
        symmetry: SymmetryGuide?,
    ): WorldBounds? {
        val sweeping = this.state as? State.Sweeping ?: return null
        val prevX = sweeping.lastX; val prevY = sweeping.lastY
        sweeping.prevX = prevX; sweeping.prevY = prevY
        sweeping.lastX = point.x; sweeping.lastY = point.y
        val dist = hypot(point.x - prevX, point.y - prevY)
        val step = (sweeping.worldRadius * 0.5).coerceAtLeast(1.0)
        val steps = (dist / step).toInt().coerceIn(1, 32)
        var damage: WorldBounds? = null
        for (i in 1..steps) {
            val t = i.toDouble() / steps
            val d = sweepMirrored(sweeping, prevX + (point.x - prevX) * t, prevY + (point.y - prevY) * t, document, symmetry)
            if (d != null) damage = damage?.union(d) ?: d
        }
        return damage
    }

    override fun onUp(point: InputPoint?, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? =
        onUp(point, state, camera, document, symmetry = null)

    fun onUp(
        point: InputPoint?,
        state: ToolState,
        camera: Camera,
        document: SceneDocument,
        symmetry: SymmetryGuide?,
    ): WorldBounds? {
        val sweeping = this.state as? State.Sweeping ?: return null
        if (point != null) onMove(point, state, camera, document, symmetry)
        val toDelete = sweeping.markedIds.toSet()
        val survivors = HashMap(sweeping.partialSurvivors)
        this.state = State.Idle
        if (toDelete.isEmpty()) return null
        if (sweeping.style == EraserStyle.STROKE || survivors.isEmpty()) {
            return if (document.removeObjects(toDelete)) document.lastDamageBounds else null
        }
        val replacements = LinkedHashMap<Long, List<CanvasObject>>(toDelete.size)
        for (id in toDelete) {
            replacements[id] = survivors[id] ?: emptyList()
        }
        return if (document.replaceObjects(replacements)) document.lastDamageBounds else null
    }

    override fun onCancel(): WorldBounds? {
        state = State.Idle
        return null
    }

    private fun sweepMirrored(
        sweeping: State.Sweeping,
        wx: Double,
        wy: Double,
        document: SceneDocument,
        symmetry: SymmetryGuide?,
    ): WorldBounds? {
        if (symmetry == null || !symmetry.active) return sweep(sweeping, wx, wy, document)
        var damage: WorldBounds? = null
        for ((mx, my) in symmetry.mirrorPoints(wx, wy)) {
            val d = sweep(sweeping, mx, my, document)
            if (d != null) damage = damage?.union(d) ?: d
        }
        return damage
    }

    private fun sweep(sweeping: State.Sweeping, wx: Double, wy: Double, document: SceneDocument): WorldBounds? {
        val activeLayerId = document.activeLayerId
        val r = sweeping.worldRadius
        val probe = WorldBounds(wx - r, wy - r, wx + r, wy + r)
        var damage: WorldBounds? = null

        // In Partial mode, also re-split any already-partially-erased strokes if swept again.
        if (sweeping.style == EraserStyle.PARTIAL && sweeping.partialSurvivors.isNotEmpty()) {
            for (entry in sweeping.partialSurvivors.entries) {
                val curPieces = entry.value
                if (curPieces.isEmpty()) continue
                var piecesChanged = false
                val nextPieces = ArrayList<StrokeObject>(curPieces.size + 1)
                for (piece in curPieces) {
                    if (!piece.bounds.intersects(probe)) {
                        nextPieces.add(piece)
                        continue
                    }
                    val split = StrokeSplitter.eraseCircle(piece.samples, wx, wy, r)
                    if (split == null) {
                        nextPieces.add(piece)
                    } else {
                        piecesChanged = true
                        damage = damage?.union(piece.bounds) ?: piece.bounds
                        for (sub in split) {
                            nextPieces.add(StrokeObject(piece.id, piece.layerId, piece.brush, piece.color, piece.widthScale, sub, piece.lineStyle))
                        }
                    }
                }
                if (piecesChanged) {
                    entry.setValue(nextPieces)
                }
            }
        }

        for (obj in document.queryBounds(probe)) {
            if (obj.layerId != activeLayerId || obj.id in sweeping.markedIds) continue
            when {
                sweeping.style == EraserStyle.PARTIAL && obj is StrokeObject -> {
                    val split = StrokeSplitter.eraseCircle(obj.samples, wx, wy, r) ?: continue
                    sweeping.markedIds.add(obj.id)
                    sweeping.partialSurvivors[obj.id] = split.map { sub ->
                        StrokeObject(obj.id, obj.layerId, obj.brush, obj.color, obj.widthScale, sub, obj.lineStyle)
                    }
                    damage = damage?.union(obj.bounds) ?: obj.bounds
                }
                sweeping.style == EraserStyle.PARTIAL && obj is FillObject -> {
                    // Partial line eraser trims vector strokes without blowing away color fills underneath.
                    continue
                }
                else -> {
                    val hit = when (obj) {
                        is StrokeObject -> obj.hitTest(wx, wy, r)
                        is FillObject -> obj.hitTest(wx, wy)
                        else -> obj.bounds.intersects(wx - r, wy - r, wx + r, wy + r)
                    }
                    if (hit) {
                        sweeping.markedIds.add(obj.id)
                        damage = damage?.union(obj.bounds) ?: obj.bounds
                    }
                }
            }
        }
        return damage
    }
}
