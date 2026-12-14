package org.sketchfield.core.document

import org.sketchfield.core.geometry.eraserSweepHitsSegment
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.StrokeSample

/** Pending whole-stroke erase. The sheet can hide the hits; the document changes only at commit. */
class StrokeEraser(private val document: StrokeDocument, private val radius: Double) : EraseGesture {
    init { require(radius.isFinite() && radius >= 0.0) }

    // Allow a few ULPs of the combined reach: the exact test rounds local differences and
    // squared products; the broad phase pads two separate world-space intervals.
    private val boundsRadius = radius + 4 * Math.ulp(radius + BasicPen.maxRadius)
    private val hits = HashSet<Stroke>()
    private var hasPoint = false
    private var lastX = 0.0
    private var lastY = 0.0
    val hasHits get() = hits.isNotEmpty()
    override var previewBounds: InkBounds? = null
        private set
    private var damage: InkBounds? = null
    override fun takeDamage(): InkBounds? = damage.also { damage = null }
    fun hides(stroke: Stroke): Boolean = stroke in hits
    override fun preview(stroke: Stroke): Stroke? = stroke.takeUnless(::hides)

    /** Append a world position. The first is a tap; later positions sweep from the previous one. */
    override fun moveTo(x: Double, y: Double): Boolean = moveTo(x, y) { _, _ -> }

    // The JVM audit observes actual exact tests. The empty observer in normal input compiles away.
    internal inline fun moveTo(x: Double, y: Double, beforeExactTest: (StrokeSample, StrokeSample) -> Unit): Boolean {
        require(x.isFinite() && y.isFinite())
        if (hasPoint && x == lastX && y == lastY) return false
        val fromX = if (hasPoint) lastX else x
        val fromY = if (hasPoint) lastY else y
        lastX = x
        lastY = y
        hasPoint = true

        // Stroke bounds already include the ink radius. Expand the whole sweep, not just its endpoint.
        val left = minOf(fromX, x) - boundsRadius
        val top = minOf(fromY, y) - boundsRadius
        val right = maxOf(fromX, x) + boundsRadius
        val bottom = maxOf(fromY, y) + boundsRadius
        val before = hits.size
        for (stroke in document.strokesIn(left, top, right, bottom)) {
            if (stroke in hits || !document.canEditActive || stroke.layerId != document.activeLayerId) continue
            val hit = touches(stroke) { a, b, width ->
                val r = width * 0.5
                if (maxOf(a.x, b.x) + r < left || minOf(a.x, b.x) - r > right ||
                    maxOf(a.y, b.y) + r < top || minOf(a.y, b.y) - r > bottom) {
                    false
                } else {
                    beforeExactTest(a, b)
                    eraserSweepHitsSegment(fromX, fromY, x, y, radius, a.x, a.y, b.x, b.y, r)
                }
            }
            if (hit) {
                hits.add(stroke)
                val b = stroke.inkBounds
                damage = damage?.union(b) ?: b
                previewBounds = previewBounds?.union(b) ?: b
            }
        }
        return hits.size != before // Only new hits change the preview.
    }

    private inline fun touches(stroke: Stroke, overlaps: (StrokeSample, StrokeSample, Float) -> Boolean): Boolean {
        BasicPen.replay(stroke.samples, stroke.size, stroke.breaks, stroke.style, widthScale = stroke.widthScale, dot = { p, width ->
            if (overlaps(p, p, width)) return true
        }, segment = { a, b, width ->
            if (overlaps(a, b, width)) return true
        })
        return false
    }

    override fun commit(): Boolean = try {
        document.erase(hits)
    } finally {
        cancel() // A refused edit also drops the pending preview.
    }

    /** Forget the path as well as its preview. A new contact must never sweep from the old one. */
    fun cancel() {
        hits.clear()
        damage = null
        previewBounds = null
        hasPoint = false
    }
}
