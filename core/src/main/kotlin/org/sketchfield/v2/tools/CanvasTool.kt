package org.sketchfield.v2.tools

import kotlin.math.hypot
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.PaperTone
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

/** Composable input filter (e.g., ruler, symmetry, grid snap) applied before any tool sees points. */
fun interface InputFilter {
    fun filter(point: InputPoint, isFirst: Boolean, isLast: Boolean): InputPoint
}

/**
 * Clean pluggable tool contract eliminating mega-if/else touch trees.
 * Every tool owns its transient live state and commits atomic edits into [SceneDocument].
 */
interface CanvasTool {
    val active: Boolean
    fun wantsHardwareRawInk(state: ToolState, document: SceneDocument): Boolean
    fun onDown(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds?
    fun onMove(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds?
    fun onUp(point: InputPoint?, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds?
    fun onCancel(): WorldBounds?
}

/** Freehand drawing tool for all 5 Product Sketching brushes (Pencil, Fineliner, Contour, Marker, Brush). */
class FreehandTool : CanvasTool {
    private val points = ArrayList<InputPoint>(256)
    private var latchedBrush = ProductBrush.PENCIL
    private var latchedColor = PaletteColor.BLACK
    private var latchedScale = 1f
    private var latchedSmoothing = 0f

    override val active: Boolean get() = points.isNotEmpty()
    val draftBrush: ProductBrush get() = latchedBrush
    val draftColor: PaletteColor get() = latchedColor
    val draftWidthScale: Float get() = latchedScale
    val draftPoints: List<InputPoint> get() = points

    override fun wantsHardwareRawInk(state: ToolState, document: SceneDocument): Boolean =
        !state.eraserMode &&
            state.paperTone == PaperTone.WHITE &&
            state.brush.supportsHardwareRawInk(state.color) &&
            document.topLayerIsActiveOpaque

    override fun onDown(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? {
        if (!document.canEditActive) return null
        points.clear()
        latchedBrush = state.brush
        latchedColor = state.color
        latchedScale = ProductBrush.worldScaleForZoom(state.widthScale, camera.scale)
        latchedSmoothing = state.smoothing
        points.add(point)
        val r = latchedBrush.maxRadius(latchedScale)
        return WorldBounds(point.x - r, point.y - r, point.x + r, point.y + r)
    }

    override fun onMove(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? {
        val prev = points.lastOrNull() ?: return null
        val minStep = 0.6 / camera.scale.coerceAtLeast(0.1)
        if (hypot(point.x - prev.x, point.y - prev.y) < minStep &&
            kotlin.math.abs(point.pressure - prev.pressure) < 0.015f) {
            return null
        }
        points.add(point)
        val r = latchedBrush.maxRadius(latchedScale)
        return WorldBounds(
            minOf(prev.x, point.x) - r,
            minOf(prev.y, point.y) - r,
            maxOf(prev.x, point.x) + r,
            maxOf(prev.y, point.y) + r,
        )
    }

    override fun onUp(point: InputPoint?, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? {
        if (points.isEmpty()) return null
        if (point != null && point != points.last()) points.add(point)
        val raw = PackedSamples.from(points)
        val finalSamples = if (latchedSmoothing > 0.01f && raw.size >= 4) raw.smoothed(latchedSmoothing) else raw
        val added = document.addStroke(latchedBrush, latchedColor, latchedScale, finalSamples)
        points.clear()
        return added?.bounds
    }

    override fun onCancel(): WorldBounds? {
        if (points.isEmpty()) return null
        val b = WorldBounds.ofPoints(PackedSamples.from(points), latchedBrush.maxRadius(latchedScale))
        points.clear()
        return b
    }
}

/** Whole-stroke sweep eraser operating on the unified SceneDocument. */
class EraserTool : CanvasTool {
    private val markedIds = LinkedHashSet<Long>()
    private var worldRadius = 14.0
    private var lastX = Double.NaN
    private var lastY = Double.NaN

    override val active: Boolean get() = lastX.isFinite()
    val pendingRemovedIds: Set<Long> get() = markedIds

    override fun wantsHardwareRawInk(state: ToolState, document: SceneDocument): Boolean = false

    override fun onDown(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? {
        if (!document.canEditActive) return null
        markedIds.clear()
        worldRadius = state.eraserRadiusPx / camera.scale.coerceAtLeast(0.1)
        lastX = point.x; lastY = point.y
        return sweep(point.x, point.y, document)
    }

    override fun onMove(point: InputPoint, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? {
        if (!active) return null
        val prevX = lastX; val prevY = lastY
        lastX = point.x; lastY = point.y
        val dist = hypot(point.x - prevX, point.y - prevY)
        val step = (worldRadius * 0.6).coerceAtLeast(1.0)
        val steps = (dist / step).toInt().coerceIn(1, 32)
        var damage: WorldBounds? = null
        for (i in 1..steps) {
            val t = i.toDouble() / steps
            val d = sweep(prevX + (point.x - prevX) * t, prevY + (point.y - prevY) * t, document)
            if (d != null) damage = damage?.union(d) ?: d
        }
        return damage
    }

    override fun onUp(point: InputPoint?, state: ToolState, camera: Camera, document: SceneDocument): WorldBounds? {
        if (!active) return null
        if (point != null) onMove(point, state, camera, document)
        val toDelete = markedIds.toSet()
        markedIds.clear()
        lastX = Double.NaN; lastY = Double.NaN
        return if (document.removeObjects(toDelete)) document.lastDamageBounds else null
    }

    override fun onCancel(): WorldBounds? {
        markedIds.clear()
        lastX = Double.NaN; lastY = Double.NaN
        return null
    }

    private fun sweep(wx: Double, wy: Double, document: SceneDocument): WorldBounds? {
        val activeLayerId = document.activeLayerId
        var damage: WorldBounds? = null
        for (obj in document.objects) {
            if (obj.layerId != activeLayerId || obj.id in markedIds) continue
            val hit = when (obj) {
                is StrokeObject -> obj.hitTest(wx, wy, worldRadius)
                else -> obj.bounds.intersects(wx - worldRadius, wy - worldRadius, wx + worldRadius, wy + worldRadius)
            }
            if (hit) {
                markedIds.add(obj.id)
                damage = damage?.union(obj.bounds) ?: obj.bounds
            }
        }
        return damage
    }
}
