package org.sketchfield.core.geometry

import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.StrokeSample

/** Pure world-space lasso enclosure and stroke geometry transforms. */
object LassoSelection {
    /** Ray-casting even-odd rule in local differences so ±10^9 world origins stay accurate. */
    fun pointInPolygon(px: Double, py: Double, polygon: List<StrokeSample>): Boolean {
        val n = polygon.size
        if (n < 3) return false
        var inside = false
        var j = n - 1
        for (i in 0 until n) {
            val xi = polygon[i].x - px
            val yi = polygon[i].y - py
            val xj = polygon[j].x - px
            val yj = polygon[j].y - py
            val straddles = (yi > 0.0) != (yj > 0.0)
            if (straddles) {
                val crossX = xi + (0.0 - yi) * (xj - xi) / (yj - yi)
                if (crossX > 0.0) inside = !inside
            }
            j = i
        }
        return inside
    }

    /**
     * Select editable active-layer strokes enclosed by [lasso] (any sample inside the closed
     * polygon). For a tiny tap (<3 points or tiny extent), select the topmost stroke within
     * [tapRadius] world units.
     */
    fun select(document: StrokeDocument, lasso: List<StrokeSample>, tapRadius: Double): Set<Long> {
        if (!document.canEditActive || lasso.isEmpty()) return emptySet()
        val first = lasso.first()
        var minX = first.x; var maxX = first.x; var minY = first.y; var maxY = first.y
        for (i in 1 until lasso.size) {
            val p = lasso[i]
            if (p.x < minX) minX = p.x
            if (p.x > maxX) maxX = p.x
            if (p.y < minY) minY = p.y
            if (p.y > maxY) maxY = p.y
        }
        val activeLayer = document.activeLayerId
        if (lasso.size < 3 || (maxX - minX < tapRadius && maxY - minY < tapRadius)) {
            val cx = (minX + maxX) * 0.5
            val cy = (minY + maxY) * 0.5
            val margin = tapRadius + BasicPen.maxRadius
            val candidates = document.strokesIn(cx - margin, cy - margin, cx + margin, cy + margin)
            for (i in candidates.lastIndex downTo 0) {
                val stroke = candidates[i]
                if (stroke.layerId != activeLayer) continue
                if (strokeHitsPoint(stroke, cx, cy, tapRadius)) return setOf(stroke.id)
            }
            return emptySet()
        }
        val candidates = document.strokesIn(minX, minY, maxX, maxY)
        val selected = LinkedHashSet<Long>()
        for (stroke in candidates) {
            if (stroke.layerId != activeLayer) continue
            for (sample in stroke.samples) {
                if (sample.x in minX..maxX && sample.y in minY..maxY &&
                    pointInPolygon(sample.x, sample.y, lasso)) {
                    selected.add(stroke.id)
                    break
                }
            }
        }
        return selected
    }

    private fun strokeHitsPoint(stroke: Stroke, px: Double, py: Double, radius: Double): Boolean {
        BasicPen.replay(stroke.samples, stroke.size, stroke.breaks, stroke.style,
            dot = { p, w ->
                if (eraserSweepHitsSegment(px, py, px, py, radius, p.x, p.y, p.x, p.y, w * 0.5)) return true
            },
            segment = { a, b, w ->
                if (eraserSweepHitsSegment(px, py, px, py, radius, a.x, a.y, b.x, b.y, w * 0.5)) return true
            })
        return false
    }

    fun boundsOf(strokes: Collection<Stroke>): InkBounds? {
        var acc: InkBounds? = null
        for (stroke in strokes) {
            acc = acc?.union(stroke.inkBounds) ?: stroke.inkBounds
        }
        return acc
    }

    /** Translate and/or uniformly scale a stroke about (pivotX, pivotY). Returns null if non-finite. */
    fun transform(
        stroke: Stroke,
        dx: Double,
        dy: Double,
        pivotX: Double = 0.0,
        pivotY: Double = 0.0,
        scale: Double = 1.0,
    ): Stroke? {
        if (!dx.isFinite() || !dy.isFinite() || !pivotX.isFinite() || !pivotY.isFinite() ||
            !scale.isFinite() || scale <= 0.0) return null
        val samples = ArrayList<StrokeSample>(stroke.samples.size)
        for (p in stroke.samples) {
            val nx = pivotX + (p.x - pivotX) * scale + dx
            val ny = pivotY + (p.y - pivotY) * scale + dy
            if (!nx.isFinite() || !ny.isFinite()) return null
            samples.add(StrokeSample(nx, ny, p.timeMs, p.pressure))
        }
        return Stroke(stroke.id, samples, stroke.size, stroke.breaks, stroke.style, stroke.color, stroke.layerId)
    }
}
