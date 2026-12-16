package org.sketchfield.core.ink

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Precision diagram & wireframe primitives dragged directly on the infinite canvas. */
enum class ShapeKind(val wire: Int) {
    LINE(0),
    ARROW(1),
    RECTANGLE(2),
    ROUNDED_RECT(3),
    ELLIPSE(4),
    DIAMOND(5);

    val isDirectional get() = this == LINE || this == ARROW

    companion object {
        fun decode(wire: Int): ShapeKind = entries.firstOrNull { it.wire == wire } ?: LINE
    }
}

/** Pure-Kotlin vector contour generator for diagram primitives (editable as standard Strokes). */
object DiagramShapes {

    fun generate(kind: ShapeKind, start: StrokeSample, end: StrokeSample): List<StrokeSample> {
        val p = ((start.pressure + end.pressure) * 0.5f).coerceIn(0.25f, 1f)
        val t0 = start.timeMs
        val t1 = max(t0, end.timeMs)
        return when (kind) {
            ShapeKind.LINE -> ShapeInk.line(start, end)
            ShapeKind.ARROW -> arrow(start, end, p, t0, t1)
            ShapeKind.RECTANGLE -> rectangle(start, end, p, t0, t1)
            ShapeKind.ROUNDED_RECT -> roundedRect(start, end, p, t0, t1)
            ShapeKind.ELLIPSE -> ellipse(start, end, p, t0, t1)
            ShapeKind.DIAMOND -> diamond(start, end, p, t0, t1)
        }
    }

    private fun arrow(a: StrokeSample, b: StrokeSample, p: Float, t0: Long, t1: Long): List<StrokeSample> {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = hypot(dx, dy)
        if (len < 1e-4) return listOf(a, b)
        val headLen = min(len * 0.30, max(18.0, len * 0.14))
        val angle = atan2(dy, dx)
        val spread = Math.toRadians(28.0)
        val lx = b.x - cos(angle - spread) * headLen
        val ly = b.y - sin(angle - spread) * headLen
        val rx = b.x - cos(angle + spread) * headLen
        val ry = b.y - sin(angle + spread) * headLen
        // Trace shaft a -> b -> leftWing -> b -> rightWing as one crisp continuous polyline.
        val pts = ArrayList<Pair<Double, Double>>(20)
        addSubdivided(pts, a.x, a.y, b.x, b.y, 10)
        addSubdivided(pts, b.x, b.y, lx, ly, 3)
        addSubdivided(pts, lx, ly, b.x, b.y, 3)
        addSubdivided(pts, b.x, b.y, rx, ry, 3)
        return toSamples(pts, p, t0, t1)
    }

    private fun rectangle(a: StrokeSample, b: StrokeSample, p: Float, t0: Long, t1: Long): List<StrokeSample> {
        val l = min(a.x, b.x); val r = max(a.x, b.x)
        val t = min(a.y, b.y); val bt = max(a.y, b.y)
        val pts = ArrayList<Pair<Double, Double>>(36)
        addSubdivided(pts, l, t, r, t, 8)
        addSubdivided(pts, r, t, r, bt, 8)
        addSubdivided(pts, r, bt, l, bt, 8)
        addSubdivided(pts, l, bt, l, t, 8)
        return toSamples(pts, p, t0, t1)
    }

    private fun roundedRect(a: StrokeSample, b: StrokeSample, p: Float, t0: Long, t1: Long): List<StrokeSample> {
        val l = min(a.x, b.x); val r = max(a.x, b.x)
        val t = min(a.y, b.y); val bt = max(a.y, b.y)
        val w = r - l; val h = bt - t
        val radius = min(min(w, h) * 0.22, max(w, h) * 0.14)
        if (radius < 1.0) return rectangle(a, b, p, t0, t1)
        val pts = ArrayList<Pair<Double, Double>>(64)
        fun addArc(cx: Double, cy: Double, startDeg: Double, endDeg: Double) {
            val steps = 6
            for (i in 0..steps) {
                val rad = Math.toRadians(startDeg + (endDeg - startDeg) * i / steps)
                val x = cx + cos(rad) * radius
                val y = cy + sin(rad) * radius
                if (pts.isEmpty() || pts.last().first != x || pts.last().second != y) pts.add(x to y)
            }
        }
        addArc(r - radius, t + radius, -90.0, 0.0)
        addSubdivided(pts, r, t + radius, r, bt - radius, 6)
        addArc(r - radius, bt - radius, 0.0, 90.0)
        addSubdivided(pts, r - radius, bt, l + radius, bt, 6)
        addArc(l + radius, bt - radius, 90.0, 180.0)
        addSubdivided(pts, l, bt - radius, l, t + radius, 6)
        addArc(l + radius, t + radius, 180.0, 270.0)
        addSubdivided(pts, l + radius, t, r - radius, t, 6)
        return toSamples(pts, p, t0, t1)
    }

    private fun ellipse(a: StrokeSample, b: StrokeSample, p: Float, t0: Long, t1: Long): List<StrokeSample> {
        val cx = (a.x + b.x) * 0.5
        val cy = (a.y + b.y) * 0.5
        val rx = kotlin.math.abs(b.x - a.x) * 0.5
        val ry = kotlin.math.abs(b.y - a.y) * 0.5
        val steps = 48
        val pts = ArrayList<Pair<Double, Double>>(steps + 1)
        for (i in 0..steps) {
            val ang = (2.0 * PI * i) / steps
            pts.add((cx + cos(ang) * rx) to (cy + sin(ang) * ry))
        }
        return toSamples(pts, p, t0, t1)
    }

    private fun diamond(a: StrokeSample, b: StrokeSample, p: Float, t0: Long, t1: Long): List<StrokeSample> {
        val l = min(a.x, b.x); val r = max(a.x, b.x)
        val t = min(a.y, b.y); val bt = max(a.y, b.y)
        val cx = (l + r) * 0.5; val cy = (t + bt) * 0.5
        val pts = ArrayList<Pair<Double, Double>>(36)
        addSubdivided(pts, cx, t, r, cy, 8)
        addSubdivided(pts, r, cy, cx, bt, 8)
        addSubdivided(pts, cx, bt, l, cy, 8)
        addSubdivided(pts, l, cy, cx, t, 8)
        return toSamples(pts, p, t0, t1)
    }

    private fun addSubdivided(
        out: MutableList<Pair<Double, Double>>,
        x0: Double, y0: Double, x1: Double, y1: Double,
        steps: Int,
    ) {
        val startIdx = if (out.isEmpty()) 0 else 1
        for (i in startIdx..steps) {
            val t = i.toDouble() / steps
            out.add((x0 + (x1 - x0) * t) to (y0 + (y1 - y0) * t))
        }
    }

    private fun toSamples(pts: List<Pair<Double, Double>>, p: Float, t0: Long, t1: Long): List<StrokeSample> {
        val last = (pts.size - 1).coerceAtLeast(1)
        return pts.mapIndexed { i, (x, y) ->
            val time = t0 + ((t1 - t0) * i) / last
            StrokeSample(x, y, time, p)
        }
    }
}
