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

/** Portable stroke line styles realized via native Stroke contour breaks (zero format change). */
enum class DashPattern(val wire: Int) {
    SOLID(0),
    DASHED(1),
    DOTTED(2);

    companion object {
        fun decode(wire: Int): DashPattern = entries.firstOrNull { it.wire == wire } ?: SOLID
    }
}

data class DashedPath(val samples: List<StrokeSample>, val breaks: Set<Int>)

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

    /**
     * Resample a polyline into crisp world-space dashes or evenly spaced dots separated by
     * native [org.sketchfield.core.document.Stroke.breaks] so dashed shapes & ruler lines
     * persist cleanly in frozen v1 storage and export natively to SVG/PNG/PDF.
     */
    fun applyDash(
        samples: List<StrokeSample>,
        pattern: DashPattern,
        dashLenWorld: Double = 14.0,
    ): DashedPath {
        if (pattern == DashPattern.SOLID || samples.size < 2 || !dashLenWorld.isFinite() || dashLenWorld <= 0.0) {
            return DashedPath(samples, emptySet())
        }
        val out = ArrayList<StrokeSample>(samples.size * 2)
        val breaks = LinkedHashSet<Int>()
        val onLen = if (pattern == DashPattern.DASHED) dashLenWorld else 0.0
        val offLen = if (pattern == DashPattern.DASHED) dashLenWorld * 0.65 else dashLenWorld * 0.72
        val period = (onLen + offLen).coerceAtLeast(1e-3)

        var dist = 0.0
        var lastDashId = -1L

        fun emitPoint(x: Double, y: Double, t: Long, p: Float, dashId: Long) {
            if (out.isNotEmpty() && dashId != lastDashId) {
                breaks.add(out.size)
            }
            out.add(StrokeSample(x, y, t, p))
            lastDashId = dashId
        }

        if (pattern == DashPattern.DOTTED) {
            emitPoint(samples[0].x, samples[0].y, samples[0].timeMs, samples[0].pressure, 0L)
            var nextDot = period
            for (i in 1 until samples.size) {
                val a = samples[i - 1]
                val b = samples[i]
                val segLen = hypot(b.x - a.x, b.y - a.y)
                if (segLen < 1e-6) continue
                val segEnd = dist + segLen
                while (nextDot <= segEnd && out.size < 2048) {
                    val f = ((nextDot - dist) / segLen).coerceIn(0.0, 1.0)
                    val x = a.x + (b.x - a.x) * f
                    val y = a.y + (b.y - a.y) * f
                    val time = a.timeMs + ((b.timeMs - a.timeMs) * f).toLong()
                    val pr = a.pressure + ((b.pressure - a.pressure) * f).toFloat()
                    emitPoint(x, y, time, pr, out.size.toLong())
                    nextDot += period
                }
                dist = segEnd
            }
            return if (out.isEmpty()) DashedPath(samples, emptySet()) else DashedPath(out, breaks)
        }

        // DASHED pattern: walk arc-length and emit start/end of every ON sub-interval.
        for (i in 1 until samples.size) {
            val a = samples[i - 1]
            val b = samples[i]
            val segLen = hypot(b.x - a.x, b.y - a.y)
            if (segLen < 1e-6) continue
            var localPos = 0.0
            while (localPos < segLen - 1e-6 && out.size < 2048) {
                val globalPos = dist + localPos
                val dashId = kotlin.math.floor(globalPos / period).toLong()
                val inPeriod = globalPos - dashId * period
                if (inPeriod < onLen) {
                    val remainOn = onLen - inPeriod
                    val step = min(remainOn, segLen - localPos)
                    val f0 = (localPos / segLen).coerceIn(0.0, 1.0)
                    val f1 = ((localPos + step) / segLen).coerceIn(0.0, 1.0)
                    val x0 = a.x + (b.x - a.x) * f0; val y0 = a.y + (b.y - a.y) * f0
                    val x1 = a.x + (b.x - a.x) * f1; val y1 = a.y + (b.y - a.y) * f1
                    val t0 = a.timeMs + ((b.timeMs - a.timeMs) * f0).toLong()
                    val t1 = a.timeMs + ((b.timeMs - a.timeMs) * f1).toLong()
                    val p0 = a.pressure + ((b.pressure - a.pressure) * f0).toFloat()
                    val p1 = a.pressure + ((b.pressure - a.pressure) * f1).toFloat()
                    if (out.isEmpty() || dashId != lastDashId || hypot(out.last().x - x0, out.last().y - y0) > 1e-4) {
                        emitPoint(x0, y0, t0, p0, dashId)
                    }
                    emitPoint(x1, y1, t1, p1, dashId)
                    localPos += step
                } else {
                    val remainOff = period - inPeriod
                    localPos += min(remainOff, segLen - localPos)
                }
            }
            dist += segLen
        }
        return if (out.isEmpty()) DashedPath(samples, emptySet()) else DashedPath(out, breaks)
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
