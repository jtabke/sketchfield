package org.sketchfield.core.document

import org.sketchfield.core.geometry.eraserSweepHitsSegment
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.StrokeSample
import kotlin.math.hypot
import kotlin.math.sqrt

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
        if (!intersectsAny(stroke, ::hit)) return stroke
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
            val width = BasicPen.width(b.pressure, stroke.size, stroke.style, stroke.widthScale)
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
        return if (out.isEmpty()) null else Stroke(stroke.id, out, stroke.size, breaks, stroke.style, stroke.color, stroke.layerId, stroke.widthScale, stroke.groupId)
    }

    private fun at(a: StrokeSample, b: StrokeSample, t: Double) =
        b.copy(x = a.x * (1 - t) + b.x * t, y = a.y * (1 - t) + b.y * t)

    private inline fun intersectsAny(stroke: Stroke, hit: (StrokeSample, StrokeSample, Float) -> Boolean): Boolean {
        BasicPen.replay(stroke.samples, stroke.size, stroke.breaks, stroke.style, widthScale = stroke.widthScale,
            dot = { p, w -> if (hit(p, p, w)) return true },
            segment = { a, b, w -> if (hit(a, b, w)) return true })
        return false
    }

    /** Exact closed-form intersection of segment [a..b] with the convex capsule of radius [reach] around [ax,ay]..[bx,by]. */
    internal fun clippedInterval(a: StrokeSample, b: StrokeSample, ax: Double, ay: Double, bx: Double,
        by: Double, reach: Double): Pair<Double, Double>? {
        val ex = bx - ax
        val ey = by - ay
        val length = hypot(ex, ey)
        if (!length.isFinite()) return null
        val vx = b.x - a.x
        val vy = b.y - a.y
        val vv = vx * vx + vy * vy
        val reachSq = reach * reach
        var bestLo = 2.0
        var bestHi = -1.0

        fun include(lo: Double, hi: Double) {
            val cLo = maxOf(0.0, lo)
            val cHi = minOf(1.0, hi)
            if (cLo <= cHi) {
                if (cLo < bestLo) bestLo = cLo
                if (cHi > bestHi) bestHi = cHi
            }
        }

        fun includeDisk(cx: Double, cy: Double) {
            if (vv == 0.0) {
                if (hypot(cx, cy) <= reach) include(0.0, 1.0)
                return
            }
            val bHalf = cx * vx + cy * vy
            val c = cx * cx + cy * cy - reachSq
            val disc = bHalf * bHalf - vv * c
            if (disc >= 0.0) {
                val root = sqrt(disc)
                include((-bHalf - root) / vv, (-bHalf + root) / vv)
            } else {
                // Guard 1-ULP tangency where disc rounds slightly below zero.
                val tMin = (-bHalf / vv).coerceIn(0.0, 1.0)
                if (hypot(cx + tMin * vx, cy + tMin * vy) <= reach) include(tMin, tMin)
            }
        }

        includeDisk(a.x - ax, a.y - ay)
        if (length > 0.0) {
            includeDisk(a.x - bx, a.y - by)
            val dx = ex / length
            val dy = ey / length
            val ox = a.x - ax
            val oy = a.y - ay
            var lo = 0.0
            var hi = 1.0
            fun clipLinear(c0: Double, cv: Double, low: Double, high: Double): Boolean {
                if (cv == 0.0) return c0 >= low && c0 <= high
                val t0 = (low - c0) / cv
                val t1 = (high - c0) / cv
                if (cv > 0.0) {
                    if (t0 > lo) lo = t0
                    if (t1 < hi) hi = t1
                } else {
                    if (t1 > lo) lo = t1
                    if (t0 < hi) hi = t0
                }
                return lo <= hi
            }
            val s0 = ox * dx + oy * dy
            val sv = vx * dx + vy * dy
            val d0 = ox * dy - oy * dx
            val dv = vx * dy - vy * dx
            if (clipLinear(s0, sv, 0.0, length) && clipLinear(d0, dv, -reach, reach)) {
                include(lo, hi)
            }
        }
        return if (bestLo <= bestHi) bestLo to bestHi else null
    }
}
