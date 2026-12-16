package org.sketchfield.core.ink

import kotlin.math.abs
import kotlin.math.hypot
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument

enum class AnchorKind { CENTER, TOP, BOTTOM, LEFT, RIGHT }

/** A magnetic attachment point on a diagram shape or text box in world coordinates. */
data class AnchorPoint(
    val ownerId: Long,
    val x: Double,
    val y: Double,
    val kind: AnchorKind,
)

/** Describes a straight line or arrow stroke whose start and/or end is attached to a moving shape. */
data class AttachedConnector(
    val strokeId: Long,
    val isArrow: Boolean,
    val start: StrokeSample,
    val end: StrokeSample,
    val moveStart: Boolean,
    val moveEnd: Boolean,
)

/**
 * Pure-Kotlin magnetic connector snapping and sticky re-attachment for diagram lines & arrows.
 * Zero format changes: connectors remain ordinary editable Strokes.
 */
object SmartConnectors {

    /** Collect 5-point cardinal+center anchor magnets from closed shapes & text labels on the active layer. */
    fun anchorsFor(doc: StrokeDocument, excludeStrokeIds: Set<Long> = emptySet()): List<AnchorPoint> {
        val activeLayer = doc.activeLayerId
        val out = ArrayList<AnchorPoint>()
        for (i in 0 until doc.strokeCount) {
            val s = doc[i]
            if (s.layerId != activeLayer || s.id in excludeStrokeIds) continue
            if (!isDiagramShape(s)) continue
            addBoxAnchors(out, s.id, s.inkBounds)
        }
        for (t in doc.texts()) {
            if (t.layerId != activeLayer) continue
            addBoxAnchors(out, -t.id, t.inkBounds)
        }
        return out
    }

    /** Anchors strictly belonging to [strokeIds] on the active layer (for sticky connector detection). */
    fun anchorsOfStrokes(doc: StrokeDocument, strokeIds: Set<Long>): List<AnchorPoint> {
        val activeLayer = doc.activeLayerId
        val out = ArrayList<AnchorPoint>()
        for (i in 0 until doc.strokeCount) {
            val s = doc[i]
            if (s.layerId != activeLayer || s.id !in strokeIds) continue
            if (!isDiagramShape(s)) continue
            addBoxAnchors(out, s.id, s.inkBounds)
        }
        return out
    }

    private fun addBoxAnchors(out: MutableList<AnchorPoint>, ownerId: Long, b: InkBounds) {
        val cx = (b.left + b.right) * 0.5
        val cy = (b.top + b.bottom) * 0.5
        out.add(AnchorPoint(ownerId, cx, cy, AnchorKind.CENTER))
        out.add(AnchorPoint(ownerId, cx, b.top, AnchorKind.TOP))
        out.add(AnchorPoint(ownerId, cx, b.bottom, AnchorKind.BOTTOM))
        out.add(AnchorPoint(ownerId, b.left, cy, AnchorKind.LEFT))
        out.add(AnchorPoint(ownerId, b.right, cy, AnchorKind.RIGHT))
    }

    /** True if [stroke] is a closed diagram shape large enough to host connector anchors. */
    fun isDiagramShape(stroke: Stroke): Boolean {
        val n = stroke.sampleCount
        if (n < 5 || stroke.breaks.isNotEmpty() || stroke.style == InkStyle.HIGHLIGHTER) return false
        val b = stroke.inkBounds
        val w = b.right - b.left
        val h = b.bottom - b.top
        if (w < 16.0 || h < 16.0) return false
        val closeDist = hypot(stroke.x(0) - stroke.x(n - 1), stroke.y(0) - stroke.y(n - 1))
        return closeDist <= maxOf(14.0, minOf(w, h) * 0.15)
    }

    /**
     * Extract (isArrow, start, end) if [stroke] is a straight Line or DiagramShapes Arrow; null otherwise.
     */
    fun classifyConnector(stroke: Stroke): Triple<Boolean, StrokeSample, StrokeSample>? {
        val n = stroke.sampleCount
        if (n < 2 || stroke.breaks.isNotEmpty() || stroke.style == InkStyle.HIGHLIGHTER) return null
        // DiagramShapes.arrow produces 20 samples: 0..10 shaft, 10->13 left wing, 13->16 return to tip, 16->19 right wing.
        if (n == 20) {
            val tipX = stroke.x(10); val tipY = stroke.y(10)
            if (hypot(tipX - stroke.x(16), tipY - stroke.y(16)) < 1e-3 &&
                isCollinearRange(stroke, 0, 10, 1.5)) {
                return Triple(true, stroke.samples[0], stroke.samples[10])
            }
        }
        // Straight line (2+ collinear samples, not closed).
        val sx = stroke.x(0); val sy = stroke.y(0)
        val ex = stroke.x(n - 1); val ey = stroke.y(n - 1)
        if (hypot(ex - sx, ey - sy) < 6.0) return null
        if (isCollinearRange(stroke, 0, n - 1, 1.5)) {
            return Triple(false, stroke.samples.first(), stroke.samples.last())
        }
        return null
    }

    private fun isCollinearRange(stroke: Stroke, startIdx: Int, endIdx: Int, maxDeviation: Double): Boolean {
        val x0 = stroke.x(startIdx); val y0 = stroke.y(startIdx)
        val x1 = stroke.x(endIdx); val y1 = stroke.y(endIdx)
        val len = hypot(x1 - x0, y1 - y0)
        if (len < 1e-4) return false
        for (i in (startIdx + 1) until endIdx) {
            val px = stroke.x(i); val py = stroke.y(i)
            val cross = abs((x1 - x0) * (py - y0) - (y1 - y0) * (px - x0)) / len
            if (cross > maxDeviation) return false
        }
        return true
    }

    fun snapEndpoint(wx: Double, wy: Double, anchors: List<AnchorPoint>, radius: Double): AnchorPoint? {
        var best: AnchorPoint? = null
        var bestDist = radius
        for (a in anchors) {
            val d = hypot(a.x - wx, a.y - wy)
            if (d <= bestDist) {
                bestDist = d
                best = a
            }
        }
        return best
    }

    /** Find all unselected active-layer connectors anchored to any shape in [movedIds]. */
    fun findAttached(doc: StrokeDocument, movedIds: Set<Long>, tolerance: Double = 18.0): List<AttachedConnector> {
        val anchors = anchorsOfStrokes(doc, movedIds)
        if (anchors.isEmpty()) return emptyList()
        val activeLayer = doc.activeLayerId
        val attached = ArrayList<AttachedConnector>()
        for (i in 0 until doc.strokeCount) {
            val s = doc[i]
            if (s.layerId != activeLayer || s.id in movedIds) continue
            val info = classifyConnector(s) ?: continue
            val (isArrow, start, end) = info
            val moveStart = anchors.any { hypot(it.x - start.x, it.y - start.y) <= tolerance }
            val moveEnd = anchors.any { hypot(it.x - end.x, it.y - end.y) <= tolerance }
            if (moveStart || moveEnd) {
                attached.add(AttachedConnector(s.id, isArrow, start, end, moveStart, moveEnd))
            }
        }
        return attached
    }

    /** Compute updated connector sample lists after moving anchored shapes by (dx, dy). */
    fun computeUpdatedSamples(
        attached: List<AttachedConnector>,
        dx: Double,
        dy: Double,
    ): Map<Long, List<StrokeSample>> {
        if (attached.isEmpty() || (dx == 0.0 && dy == 0.0)) return emptyMap()
        val updates = LinkedHashMap<Long, List<StrokeSample>>(attached.size)
        for (c in attached) {
            val newStart = if (c.moveStart) c.start.copy(x = c.start.x + dx, y = c.start.y + dy) else c.start
            val newEnd = if (c.moveEnd) c.end.copy(x = c.end.x + dx, y = c.end.y + dy) else c.end
            val kind = if (c.isArrow) ShapeKind.ARROW else ShapeKind.LINE
            updates[c.strokeId] = DiagramShapes.generate(kind, newStart, newEnd)
        }
        return updates
    }

    /**
     * Generate a portable translucent highlighter scanline fill contour inside a closed diagram shape.
     * Returns empty list for directional shapes (Line/Arrow) or tiny boxes.
     */
    fun generateShapeFill(kind: ShapeKind, start: StrokeSample, end: StrokeSample, bandSpacing: Double = 10.0): List<StrokeSample> {
        if (kind.isDirectional) return emptyList()
        val l = minOf(start.x, end.x); val r = maxOf(start.x, end.x)
        val t = minOf(start.y, end.y); val b = maxOf(start.y, end.y)
        val w = r - l; val h = b - t
        if (w < 14.0 || h < 14.0) return emptyList()
        val inset = minOf(7.0, minOf(w, h) * 0.12)
        val cx = (l + r) * 0.5; val cy = (t + b) * 0.5
        val rx = (w * 0.5 - inset).coerceAtLeast(1.0)
        val ry = (h * 0.5 - inset).coerceAtLeast(1.0)
        val pts = ArrayList<StrokeSample>()
        var y = t + inset
        var leftToRight = true
        var time = start.timeMs
        while (y <= b - inset + 0.5) {
            val clampedY = y.coerceAtMost(b - inset)
            val normY = ((clampedY - cy) / ry).coerceIn(-1.0, 1.0)
            val halfSpan = when (kind) {
                ShapeKind.ELLIPSE -> rx * kotlin.math.sqrt((1.0 - normY * normY).coerceAtLeast(0.0))
                ShapeKind.DIAMOND -> rx * (1.0 - abs(normY)).coerceAtLeast(0.0)
                else -> rx
            }
            if (halfSpan >= 2.0) {
                val xA = if (leftToRight) cx - halfSpan else cx + halfSpan
                val xB = if (leftToRight) cx + halfSpan else cx - halfSpan
                pts.add(StrokeSample(xA, clampedY, time++, 0.5f))
                pts.add(StrokeSample(xB, clampedY, time++, 0.5f))
                leftToRight = !leftToRight
            }
            y += bandSpacing
        }
        return pts
    }
}
