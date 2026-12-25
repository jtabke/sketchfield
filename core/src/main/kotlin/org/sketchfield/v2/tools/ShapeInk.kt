package org.sketchfield.v2.tools

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt


/** Lightweight 2D stroke sample in view pixels used by [ShapeInk]. */
data class StrokeSample(val x: Double, val y: Double, val timeMs: Long, val pressure: Float)

/** Recognition on view-pixel samples for lines, rectangles/squares (any tilt), triangles, and ellipses/circles. */
object ShapeInk {
    fun line(first: StrokeSample, last: StrokeSample): List<StrokeSample> =
        if (first.x == last.x && first.y == last.y) listOf(first)
        else listOf(first, last.copy(pressure = first.pressure))

    fun snapLine(a: StrokeSample, b: StrokeSample, thresholdDeg: Double = 5.0): List<StrokeSample> {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = hypot(dx, dy)
        if (!len.isFinite() || len <= 1e-6 || !thresholdDeg.isFinite() || thresholdDeg <= 0.0) {
            return if (a.x == b.x && a.y == b.y) listOf(a) else listOf(a, b)
        }
        val step = PI / 4.0
        val angle = atan2(dy, dx)
        val k = round(angle / step).toInt()
        val snapped = k * step
        if (abs(angle - snapped) <= Math.toRadians(thresholdDeg)) {
            val ux: Double
            val uy: Double
            when (k) {
                0 -> { ux = 1.0; uy = 0.0 }
                2 -> { ux = 0.0; uy = 1.0 }
                -2 -> { ux = 0.0; uy = -1.0 }
                4, -4 -> { ux = -1.0; uy = 0.0 }
                else -> { ux = cos(snapped); uy = sin(snapped) }
            }
            val snappedX = a.x + len * ux
            val snappedY = a.y + len * uy
            if (snappedX.isFinite() && snappedY.isFinite()) {
                return listOf(a, b.copy(x = snappedX, y = snappedY))
            }
        }
        return listOf(a, b)
    }

    fun recognize(samples: List<StrokeSample>, minSize: Double): List<StrokeSample>? {
        if (samples.size !in 5..4096) return null
        val first = samples.first()
        val last = samples.last()
        var l = first.x; var r = first.x; var t = first.y; var b = first.y
        var travel = 0.0
        for (i in 1 until samples.size) {
            val prev = samples[i - 1]
            val cur = samples[i]
            if (cur.x < l) l = cur.x
            if (cur.x > r) r = cur.x
            if (cur.y < t) t = cur.y
            if (cur.y > b) b = cur.y
            travel += hypot(cur.x - prev.x, cur.y - prev.y)
        }
        val w = r - l
        val h = b - t
        val dx = last.x - first.x
        val dy = last.y - first.y
        val chord = hypot(dx, dy)
        val minDim = minOf(w, h)
        val diag = hypot(w, h)
        // Small hand-drawn shapes (20..80 px) naturally carry proportionally larger pixel hand
        // tremor; apply a bounded small-shape boost while keeping large-shape gates strict.
        val smallLineBoost = ((80.0 - chord) / 60.0).coerceIn(0.0, 1.0)
        val smallShapeBoost = ((80.0 - minDim) / 60.0).coerceIn(0.0, 1.0)

        // 1. Straight line check (open stroke with small perpendicular deviation).
        if (chord >= minSize && travel <= chord * (1.15 + 0.10 * smallLineBoost) &&
            samples.all {
                abs((it.x - first.x) * dy - (it.y - first.y) * dx) <=
                    chord * maxOf(4.5, chord * (0.065 + 0.025 * smallLineBoost))
            }
        ) return line(first, last)

        // 2. Closed shape gate (handles slight under-closure or slight overshoot at the seam).
        if (minDim < minSize) return null
        if (travel !in (w + h) * 1.10..(w + h) * (3.0 + 0.6 * smallShapeBoost)) return null

        val trimmed = trimClosedOvershoot(samples, minDim, minSize, smallShapeBoost) ?: return null
        val resampled = resampleClosed(trimmed, 64) ?: return null
        fun point(x: Double, y: Double) = first.copy(x = x, y = y)

        // Compute resampled centroid for sector/angle checks.
        var cx = 0.0
        var cy = 0.0
        for (p in resampled) { cx += p.x; cy += p.y }
        cx /= resampled.size
        cy /= resampled.size

        // Require all 8 directional octants around centroid so open C-arcs never snap to closed shapes.
        var sectors = 0
        for (p in resampled) {
            val sector = ((atan2(p.y - cy, p.x - cx) + PI) * 8.0 / (2.0 * PI)).toInt().coerceIn(0, 7)
            sectors = sectors or (1 shl sector)
        }
        if (sectors != 255) return null

        // 3. Try polygon recognition (rectangle/square at any tilt, or triangle) and arbitrary-tilt ellipse.
        val polyFit = fitPolygon(resampled, cx, cy, w, h, diag, smallShapeBoost, ::point)
        val ellipseFit = fitEllipse(resampled, cx, cy, smallShapeBoost, ::point)

        return when {
            polyFit != null && ellipseFit != null ->
                if (polyFit.error <= ellipseFit.error) polyFit.points else ellipseFit.points
            polyFit != null -> polyFit.points
            ellipseFit != null -> ellipseFit.points
            else -> null
        }
    }

    private data class Fit(val points: List<StrokeSample>, val error: Double)

    /** Verify loop closure and trim a short closing overshoot past the start point. */
    private fun trimClosedOvershoot(
        samples: List<StrokeSample>,
        minDim: Double,
        minSize: Double,
        smallBoost: Double,
    ): List<StrokeSample>? {
        val n = samples.size
        val first = samples.first()
        val last = samples.last()
        val closeLimit = maxOf(minDim * (0.42 + 0.14 * smallBoost), minSize * 0.95, 14.0 * smallBoost)
        val endDist = hypot(last.x - first.x, last.y - first.y)
        // Check if the final 25% of samples passes closer to start (closing overshoot).
        val tailStart = maxOf(3, (n * 3) / 4)
        var bestIdx = n - 1
        var bestDist = endDist
        for (i in tailStart until n) {
            val d = hypot(samples[i].x - first.x, samples[i].y - first.y)
            if (d < bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        if (bestDist > closeLimit) return null
        return if (bestIdx < n - 1 && bestDist < endDist * 0.7) samples.subList(0, bestIdx + 1) else samples
    }

    private fun resampleClosed(samples: List<StrokeSample>, count: Int): List<Pt>? {
        val pts = ArrayList<Pt>(samples.size + 1)
        for (s in samples) pts.add(Pt(s.x, s.y))
        if (hypot(pts.last().x - pts.first().x, pts.last().y - pts.first().y) > 1e-6) {
            pts.add(pts.first())
        }
        val cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) {
            cum[i] = cum[i - 1] + hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
        }
        val total = cum.last()
        if (!total.isFinite() || total <= 1e-6) return null
        val out = ArrayList<Pt>(count)
        var seg = 0
        for (k in 0 until count) {
            val target = total * k / count
            while (seg < pts.size - 2 && cum[seg + 1] < target) seg++
            val segLen = cum[seg + 1] - cum[seg]
            val f = if (segLen > 1e-9) ((target - cum[seg]) / segLen).coerceIn(0.0, 1.0) else 0.0
            out.add(Pt(
                pts[seg].x + (pts[seg + 1].x - pts[seg].x) * f,
                pts[seg].y + (pts[seg + 1].y - pts[seg].y) * f,
            ))
        }
        return out
    }

    private data class Pt(val x: Double, val y: Double)

    private fun fitPolygon(
        loop: List<Pt>, cx: Double, cy: Double, w: Double, h: Double, diag: Double, smallBoost: Double,
        point: (Double, Double) -> StrokeSample,
    ): Fit? {
        // Start RDP from the point farthest from the centroid (most likely a true corner).
        var startIdx = 0
        var maxDist = -1.0
        for (i in loop.indices) {
            val d = hypot(loop[i].x - cx, loop[i].y - cy)
            if (d > maxDist) { maxDist = d; startIdx = i }
        }
        val rotated = ArrayList<Pt>(loop.size + 1)
        for (i in loop.indices) rotated.add(loop[(startIdx + i) % loop.size])
        rotated.add(rotated.first())

        val eps = maxOf(diag * (0.065 + 0.025 * smallBoost), 3.0 * smallBoost)
        val simplified = rdp(rotated, eps).dropLast(1).toMutableList()
        // Merge near-duplicate or nearly-collinear vertices on the closed polygon.
        val minEdge = diag * 0.13
        var changed = true
        while (changed && simplified.size > 3) {
            changed = false
            for (i in simplified.indices) {
                val n = simplified.size
                val prev = simplified[(i - 1 + n) % n]
                val cur = simplified[i]
                val next = simplified[(i + 1) % n]
                if (hypot(cur.x - prev.x, cur.y - prev.y) < minEdge) {
                    simplified.removeAt(i); changed = true; break
                }
                val ax = prev.x - cur.x; val ay = prev.y - cur.y
                val bx = next.x - cur.x; val by = next.y - cur.y
                val la = hypot(ax, ay); val lb = hypot(bx, by)
                if (la > 1e-6 && lb > 1e-6) {
                    val cosAng = ((ax * bx + ay * by) / (la * lb)).coerceIn(-1.0, 1.0)
                    // Angle > 152 degrees -> essentially straight edge, drop intermediate vertex.
                    if (cosAng < -0.88) {
                        simplified.removeAt(i); changed = true; break
                    }
                }
            }
        }

        // Triangle: 3 distinct corners with good area and low edge error.
        if (simplified.size == 3) {
            val (a, b, c) = simplified
            val area = abs((b.x - a.x) * (c.y - a.y) - (c.x - a.x) * (b.y - a.y)) * 0.5
            if (area >= 0.16 * w * h) {
                val tri = listOf(a, b, c)
                val (meanErr, maxErr) = polygonError(loop, tri)
                val norm = minOf(w, h)
                if (meanErr <= norm * (0.11 + 0.05 * smallBoost) && maxErr <= norm * (0.26 + 0.09 * smallBoost)) {
                    return Fit(listOf(point(a.x, a.y), point(b.x, b.y), point(c.x, c.y), point(a.x, a.y)), meanErr / norm)
                }
            }
        }

        // Rectangle / Square: from 4 simplified corners (any tilt angle!) or fallback 0° box.
        var bestRect: Fit? = null
        val candidateAngles = ArrayList<Double>(4)
        candidateAngles.add(0.0)
        if (simplified.size == 4) {
            // Check that interior angles are roughly rectangular (60°..120°).
            var anglesOk = true
            var longestLen = -1.0
            var longestAngle = 0.0
            for (i in 0 until 4) {
                val prev = simplified[(i + 3) % 4]
                val cur = simplified[i]
                val next = simplified[(i + 1) % 4]
                val ax = prev.x - cur.x; val ay = prev.y - cur.y
                val bx = next.x - cur.x; val by = next.y - cur.y
                val la = hypot(ax, ay); val lb = hypot(bx, by)
                if (la < 1e-6 || lb < 1e-6) { anglesOk = false; break }
                val cosAng = abs((ax * bx + ay * by) / (la * lb))
                if (cosAng > 0.52) { anglesOk = false; break } // Must be within ~30° of 90°.
                if (lb > longestLen) {
                    longestLen = lb
                    longestAngle = atan2(by, bx)
                }
            }
            if (anglesOk) {
                // Snap nearly axis-aligned rectangles (within 10°) to crisp 0°.
                val snapStep = PI / 2.0
                val snapped = round(longestAngle / snapStep) * snapStep
                val theta = if (abs(longestAngle - snapped) <= Math.toRadians(10.0)) 0.0 else longestAngle
                if (theta != 0.0) candidateAngles.add(theta)
            }
        }

        for (theta in candidateAngles) {
            val cosT = cos(theta); val sinT = sin(theta)
            var uMin = Double.POSITIVE_INFINITY; var uMax = Double.NEGATIVE_INFINITY
            var vMin = Double.POSITIVE_INFINITY; var vMax = Double.NEGATIVE_INFINITY
            for (p in loop) {
                val u = p.x * cosT + p.y * sinT
                val v = -p.x * sinT + p.y * cosT
                if (u < uMin) uMin = u; if (u > uMax) uMax = u
                if (v < vMin) vMin = v; if (v > vMax) vMax = v
            }
            var rw = uMax - uMin
            var rh = vMax - vMin
            if (minOf(rw, rh) < 1e-3) continue
            // Snap near-squares to an exact square centered on the same midpoint.
            val uMid = (uMin + uMax) * 0.5
            val vMid = (vMin + vMax) * 0.5
            if (minOf(rw, rh) / maxOf(rw, rh) >= 0.86) {
                val side = (rw + rh) * 0.5
                rw = side; rh = side
                uMin = uMid - side * 0.5; uMax = uMid + side * 0.5
                vMin = vMid - side * 0.5; vMax = vMid + side * 0.5
            }
            fun toWorld(u: Double, v: Double) = Pt(u * cosT - v * sinT, u * sinT + v * cosT)
            val corners = listOf(toWorld(uMin, vMin), toWorld(uMax, vMin), toWorld(uMax, vMax), toWorld(uMin, vMax))
            val cornersVisited = corners.all { c ->
                loop.any { hypot(it.x - c.x, it.y - c.y) <= hypot(rw, rh) * (0.22 + 0.06 * smallBoost) }
            }
            if (!cornersVisited) continue
            val (meanErr, maxErr) = polygonError(loop, corners)
            val norm = minOf(rw, rh)
            val meanLimit = (if (simplified.size == 4) 0.125 else 0.10) + 0.055 * smallBoost
            if (meanErr <= norm * meanLimit && maxErr <= norm * (0.26 + 0.10 * smallBoost)) {
                val fit = Fit(corners.map { point(it.x, it.y) } + point(corners[0].x, corners[0].y), meanErr / norm)
                if (bestRect == null || fit.error < bestRect.error) bestRect = fit
            }
        }
        return bestRect
    }

    private fun fitEllipse(
        loop: List<Pt>, cx: Double, cy: Double, smallBoost: Double,
        point: (Double, Double) -> StrokeSample,
    ): Fit? {
        // Compute 2x2 covariance principal axis so both axis-aligned AND tilted ellipses (e.g.
        // isometric wheels/cylinders in product sketches) snap accurately at any size!
        var cxx = 0.0; var cyy = 0.0; var cxy = 0.0
        for (p in loop) {
            val dx = p.x - cx; val dy = p.y - cy
            cxx += dx * dx; cyy += dy * dy; cxy += dx * dy
        }
        val pcaTheta = 0.5 * atan2(2.0 * cxy, cxx - cyy)
        val snapStep = PI * 0.5
        val nearestCard = round(pcaTheta / snapStep) * snapStep
        val candidateAngles = if (abs(pcaTheta - nearestCard) > Math.toRadians(8.0)) {
            doubleArrayOf(0.0, pcaTheta)
        } else {
            doubleArrayOf(0.0)
        }

        val meanLimit = 0.13 + 0.065 * smallBoost
        val maxLimit = 0.34 + 0.12 * smallBoost
        val bandHalf = 0.28 + 0.10 * smallBoost
        val minBandCount = (loop.size * (90 - (6 * smallBoost).toInt())) / 100

        var best: Fit? = null
        for (theta in candidateAngles) {
            val cosT = cos(theta); val sinT = sin(theta)
            var uMin = Double.POSITIVE_INFINITY; var uMax = Double.NEGATIVE_INFINITY
            var vMin = Double.POSITIVE_INFINITY; var vMax = Double.NEGATIVE_INFINITY
            for (p in loop) {
                val dx = p.x - cx; val dy = p.y - cy
                val u = dx * cosT + dy * sinT
                val v = -dx * sinT + dy * cosT
                if (u < uMin) uMin = u; if (u > uMax) uMax = u
                if (v < vMin) vMin = v; if (v > vMax) vMax = v
            }
            val uMid = (uMin + uMax) * 0.5
            val vMid = (vMin + vMax) * 0.5
            var rx = (uMax - uMin) * 0.5
            var ry = (vMax - vMin) * 0.5
            if (rx < 1e-3 || ry < 1e-3) continue
            // Snap near-circles to an exact circle.
            if (minOf(rx, ry) / maxOf(rx, ry) >= 0.86) {
                val rad = (rx + ry) * 0.5
                rx = rad; ry = rad
            }
            var sumErr = 0.0
            var insideBand = 0
            var maxErr = 0.0
            for (p in loop) {
                val dx = p.x - cx; val dy = p.y - cy
                val u = dx * cosT + dy * sinT - uMid
                val v = -dx * sinT + dy * cosT - vMid
                val d = hypot(u / rx, v / ry)
                val err = abs(d - 1.0)
                sumErr += err
                if (err > maxErr) maxErr = err
                if (d in (1.0 - bandHalf)..(1.0 + bandHalf)) insideBand++
            }
            val meanErr = sumErr / loop.size
            if (meanErr > meanLimit || maxErr > maxLimit || insideBand < minBandCount) continue
            val ecx = cx + uMid * cosT - vMid * sinT
            val ecy = cy + uMid * sinT + vMid * cosT
            val ring = List(48) { step ->
                val angle = 2.0 * PI * step / 48.0
                val lu = rx * cos(angle)
                val lv = ry * sin(angle)
                point(ecx + lu * cosT - lv * sinT, ecy + lu * sinT + lv * cosT)
            }
            val fit = Fit(ring + ring.first(), meanErr * 0.55)
            if (best == null || fit.error < best.error) best = fit
        }
        return best
    }

    private fun polygonError(loop: List<Pt>, verts: List<Pt>): Pair<Double, Double> {
        var sum = 0.0
        var max = 0.0
        val m = verts.size
        for (p in loop) {
            var best = Double.POSITIVE_INFINITY
            for (i in 0 until m) {
                val a = verts[i]
                val b = verts[(i + 1) % m]
                val d = pointToSegmentDist(p.x, p.y, a.x, a.y, b.x, b.y)
                if (d < best) best = d
            }
            sum += best
            if (best > max) max = best
        }
        return (sum / loop.size) to max
    }

    private fun pointToSegmentDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax; val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 1e-12) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0.0, 1.0)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    private fun rdp(pts: List<Pt>, eps: Double): List<Pt> {
        if (pts.size <= 2) return pts
        val a = pts.first()
        val b = pts.last()
        var bestIdx = 0
        var bestDist = -1.0
        for (i in 1 until pts.lastIndex) {
            val d = pointToSegmentDist(pts[i].x, pts[i].y, a.x, a.y, b.x, b.y)
            if (d > bestDist) { bestDist = d; bestIdx = i }
        }
        return if (bestDist > eps) {
            val left = rdp(pts.subList(0, bestIdx + 1), eps)
            val right = rdp(pts.subList(bestIdx, pts.size), eps)
            left.dropLast(1) + right
        } else listOf(a, b)
    }
}
