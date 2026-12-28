package org.sketchfield.v2.tools

import kotlin.math.hypot
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.PaperTone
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
    val eraserRadiusPx: Float = 14f,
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
        val finalSamples = if (finished.smoothing > 0.01f && raw.size >= 4) raw.smoothed(finished.smoothing) else raw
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
            val worldRadius: Double,
            var lastX: Double,
            var lastY: Double,
            val markedIds: LinkedHashSet<Long> = LinkedHashSet(),
        ) : State
    }

    var state: State = State.Idle
        private set

    override val active: Boolean get() = state is State.Sweeping
    val pendingRemovedIds: Set<Long> get() = (state as? State.Sweeping)?.markedIds ?: emptySet()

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
            worldRadius = state.eraserRadiusPx / camera.scale.coerceAtLeast(0.1),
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
        sweeping.lastX = point.x; sweeping.lastY = point.y
        val dist = hypot(point.x - prevX, point.y - prevY)
        val step = (sweeping.worldRadius * 0.6).coerceAtLeast(1.0)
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
        this.state = State.Idle
        return if (document.removeObjects(toDelete)) document.lastDamageBounds else null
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
        for (obj in document.queryBounds(probe)) {
            if (obj.layerId != activeLayerId || obj.id in sweeping.markedIds) continue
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
        return damage
    }
}
