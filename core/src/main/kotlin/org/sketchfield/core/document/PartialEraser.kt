package org.sketchfield.core.document

import org.sketchfield.core.geometry.eraserSweepHitsSegment
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.StrokeSample
import kotlin.math.hypot

interface EraseGesture {
    val previewBounds: InkBounds?
    fun takeDamage(): InkBounds?
    fun moveTo(x: Double, y: Double): Boolean
    fun preview(stroke: Stroke): Stroke?
    fun commit(): Boolean
}

/** Cuts round ink into disconnected contours; the original row remains untouched until lift. */
class PartialEraser(private val document: StrokeDocument, private val radius: Double) : EraseGesture {
    init { require(radius.isFinite() && radius >= 0) }
    private val replacements = HashMap<Stroke, Stroke?>()
    override var previewBounds: InkBounds? = null
        private set
    private var damage: InkBounds? = null
    private var started = false
    private var lastX = 0.0
    private var lastY = 0.0

    override fun takeDamage(): InkBounds? = damage.also { damage = null }

    override fun preview(stroke: Stroke): Stroke? =
        if (replacements.containsKey(stroke)) replacements[stroke] else stroke

    override fun moveTo(x: Double, y: Double): Boolean {
        require(x.isFinite() && y.isFinite())
        if (started && x == lastX && y == lastY) return false
        val ax = if (started) lastX else x
        val ay = if (started) lastY else y
        started = true
        lastX = x
        lastY = y
        val margin = radius + 4 * Math.ulp(radius + BasicPen.maxRadius)
        var changed = false
        for (original in document.strokesIn(minOf(ax, x) - margin, minOf(ay, y) - margin,
            maxOf(ax, x) + margin, maxOf(ay, y) + margin)) {
            if (!document.canEditActive || original.layerId != document.activeLayerId) continue
            val before = preview(original) ?: continue
            val after = clip(before, ax, ay, x, y)
            if (after !== before) {
                replacements[original] = after
                val bounds = original.inkBounds
                damage = damage?.union(bounds) ?: bounds
                previewBounds = previewBounds?.union(bounds) ?: bounds
                changed = true
            }
        }
        return changed
    }

    override fun commit(): Boolean = try { document.clip(replacements) } finally { replacements.clear() }

    private fun clip(stroke: Stroke, ax: Double, ay: Double, bx: Double, by: Double): Stroke? {
        val sweepLeft = minOf(ax, bx) - radius
        val sweepTop = minOf(ay, by) - radius
        val sweepRight = maxOf(ax, bx) + radius
        val sweepBottom = maxOf(ay, by) + radius
        fun hit(a: StrokeSample, b: StrokeSample, width: Float): Boolean {
            val r = width * .5
            return minOf(a.x, b.x) - r <= sweepRight && maxOf(a.x, b.x) + r >= sweepLeft &&
                minOf(a.y, b.y) - r <= sweepBottom && maxOf(a.y, b.y) + r >= sweepTop &&
                eraserSweepHitsSegment(ax, ay, bx, by, radius, a.x, a.y, b.x, b.y, r)
        }
        var intersects = false
        BasicPen.replay(stroke.samples, stroke.size, stroke.breaks, stroke.style,
            dot = { p, w -> intersects = intersects || hit(p, p, w) },
            segment = { a, b, w -> intersects = intersects || hit(a, b, w) })
        if (!intersects) return stroke
        val out = ArrayList<StrokeSample>(stroke.samples.size)
        val breaks = HashSet<Int>()
        var attached = false
        var changed = false

        fun start(p: StrokeSample) {
            if (out.isNotEmpty()) breaks.add(out.size)
            out.add(p)
            attached = true
        }

        for ((i, b) in stroke.samples.withIndex()) {
            val width = BasicPen.width(b.pressure, stroke.size, stroke.style)
            if (i == 0 || i in stroke.breaks) {
                attached = false
                if (hit(b, b, width)) changed = true else start(b)
                continue
            }
            val a = stroke.samples[i - 1]
            val interval = if (hit(a, b, width)) clippedInterval(a, b, ax, ay, bx, by,
                radius + width * .5) else null
            if (interval == null) {
                if (!attached) start(a.copy(pressure = b.pressure))
                out.add(b)
            } else {
                changed = true
                val (lo, hi) = interval
                if (lo > 0.0) {
                    if (!attached) start(a.copy(pressure = b.pressure))
                    out.add(at(a, b, lo))
                }
                attached = false
                if (hi < 1.0) {
                    start(at(a, b, hi))
                    out.add(b)
                }
            }
        }
        if (!changed) return stroke
        return if (out.isEmpty()) null else Stroke(stroke.id, out, stroke.size, breaks, stroke.style, stroke.color, stroke.layerId)
    }

    private fun at(a: StrokeSample, b: StrokeSample, t: Double) =
        b.copy(x = a.x * (1 - t) + b.x * t, y = a.y * (1 - t) + b.y * t)

    /** Distance along a line to the swept segment is convex. Find its minimum, then both exit edges. */
    private fun clippedInterval(a: StrokeSample, b: StrokeSample, ax: Double, ay: Double, bx: Double,
        by: Double, reach: Double): Pair<Double, Double>? {
        val ex = bx - ax
        val ey = by - ay
        val length = hypot(ex, ey)
        if (!length.isFinite()) return null
        val dx = if (length == 0.0) 0.0 else ex / length
        val dy = if (length == 0.0) 0.0 else ey / length
        fun distance(t: Double): Double {
            val x = (a.x - ax) * (1 - t) + (b.x - ax) * t
            val y = (a.y - ay) * (1 - t) + (b.y - ay) * t
            val projection = (x * dx + y * dy).coerceIn(0.0, length)
            return hypot(x - projection * dx, y - projection * dy)
        }
        val first = distance(0.0)
        val last = distance(1.0)
        if (first <= reach && last <= reach) return 0.0 to 1.0
        var left = 0.0
        var right = 1.0
        repeat(48) {
            val m = left + (right - left) / 3
            val n = right - (right - left) / 3
            if (distance(m) < distance(n)) right = n else left = m
        }
        val middle = when {
            first <= reach -> 0.0
            last <= reach -> 1.0
            else -> (left + right) * .5
        }
        if (!(distance(middle) <= reach)) return null
        fun edge(end: Double): Double {
            if (distance(end) <= reach) return end
            var outside = end
            var inside = middle
            repeat(40) {
                val p = (outside + inside) * .5
                if (distance(p) <= reach) inside = p else outside = p
            }
            return outside
        }
        return edge(0.0) to edge(1.0)
    }
}
