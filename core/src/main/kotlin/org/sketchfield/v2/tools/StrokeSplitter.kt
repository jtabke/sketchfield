package org.sketchfield.v2.tools

import kotlin.math.sqrt
import org.sketchfield.v2.ink.PackedSamples

/**
 * Pure-Kotlin analytical vector stroke splitter for partial line erasing.
 * Intersects each polyline segment of a [PackedSamples] stroke against a world-space eraser
 * circle `(cx, cy, radius)` and splits the stroke into surviving sub-strokes with linearly
 * interpolated cut endpoints (preserving timestamps, pressure, and tilt).
 */
object StrokeSplitter {
    /**
     * Split [samples] against the circle centered at ([cx], [cy]) with radius [radius].
     *
     * @return `null` if the circle does not touch the stroke at all (fast no-op),
     *         `emptyList()` if the entire stroke is erased, or
     *         1..K surviving [PackedSamples] sub-strokes.
     */
    fun eraseCircle(
        samples: PackedSamples,
        cx: Double,
        cy: Double,
        radius: Double,
    ): List<PackedSamples>? {
        val n = samples.size
        if (n == 0 || radius <= 0.0) return null
        val r2 = radius * radius

        val sxs = samples.xs
        val sys = samples.ys
        val sts = samples.times
        val sps = samples.pressures
        val stilts = samples.tilts

        if (n == 1) {
            val dx = sxs[0] - cx
            val dy = sys[0] - cy
            return if (dx * dx + dy * dy <= r2) emptyList() else null
        }

        // Fast AABB-free pass: check if any segment actually intersects the circle before allocating.
        var anyHit = false
        for (i in 0 until n - 1) {
            if (segmentHitsCircle(sxs[i], sys[i], sxs[i + 1], sys[i + 1], cx, cy, r2)) {
                anyHit = true
                break
            }
        }
        if (!anyHit) return null

        val result = ArrayList<PackedSamples>(2)
        var cap = n + 4
        var bxs = DoubleArray(cap)
        var bys = DoubleArray(cap)
        var bts = LongArray(cap)
        var bps = FloatArray(cap)
        var btilts = FloatArray(cap)
        var count = 0

        fun flushCurrent() {
            if (count >= 2) {
                var len = 0.0
                for (k in 0 until count - 1) {
                    val sdx = bxs[k + 1] - bxs[k]
                    val sdy = bys[k + 1] - bys[k]
                    len += sqrt(sdx * sdx + sdy * sdy)
                    if (len >= MIN_SURVIVOR_LEN) break
                }
                if (len >= MIN_SURVIVOR_LEN) {
                    result.add(
                        PackedSamples(
                            xs = bxs.copyOf(count),
                            ys = bys.copyOf(count),
                            times = bts.copyOf(count),
                            pressures = bps.copyOf(count),
                            tilts = btilts.copyOf(count),
                        ),
                    )
                }
            }
            count = 0
        }

        fun appendRaw(x: Double, y: Double, timeMs: Long, pressure: Float, tiltRad: Float) {
            if (count > 0) {
                val pdx = x - bxs[count - 1]
                val pdy = y - bys[count - 1]
                if (pdx * pdx + pdy * pdy < 1e-8) return
            }
            if (count == cap) {
                cap *= 2
                bxs = bxs.copyOf(cap)
                bys = bys.copyOf(cap)
                bts = bts.copyOf(cap)
                bps = bps.copyOf(cap)
                btilts = btilts.copyOf(cap)
            }
            bxs[count] = x
            bys[count] = y
            bts[count] = timeMs
            bps[count] = pressure
            btilts[count] = tiltRad
            count++
        }

        fun appendSample(i: Int) {
            appendRaw(sxs[i], sys[i], sts[i], sps[i], stilts[i])
        }

        fun appendLerp(i: Int, t: Double) {
            val x0 = sxs[i]; val y0 = sys[i]
            val x1 = sxs[i + 1]; val y1 = sys[i + 1]
            val t0 = sts[i]; val t1 = sts[i + 1]
            val p0 = sps[i]; val p1 = sps[i + 1]
            val tl0 = stilts[i]; val tl1 = stilts[i + 1]
            val tf = t.toFloat()
            appendRaw(
                x = x0 + (x1 - x0) * t,
                y = y0 + (y1 - y0) * t,
                timeMs = t0 + ((t1 - t0) * t).toLong(),
                pressure = p0 + (p1 - p0) * tf,
                tiltRad = tl0 + (tl1 - tl0) * tf,
            )
        }

        for (i in 0 until n - 1) {
            val x0 = sxs[i]; val y0 = sys[i]
            val x1 = sxs[i + 1]; val y1 = sys[i + 1]
            val dx = x1 - x0; val dy = y1 - y0
            val fx = x0 - cx; val fy = y0 - cy
            val a = dx * dx + dy * dy

            if (a < 1e-12) {
                if (fx * fx + fy * fy <= r2) {
                    flushCurrent()
                } else {
                    appendSample(i)
                }
                continue
            }

            val b = 2.0 * (fx * dx + fy * dy)
            val c = fx * fx + fy * fy - r2
            val disc = b * b - 4.0 * a * c
            if (disc <= 0.0) {
                // Segment lies strictly outside circle.
                appendSample(i)
                appendSample(i + 1)
                continue
            }

            val sqrtDisc = sqrt(disc)
            val inv2a = 0.5 / a
            val tEnter = (-b - sqrtDisc) * inv2a
            val tExit = (-b + sqrtDisc) * inv2a

            when {
                tExit <= 0.0 || tEnter >= 1.0 -> {
                    // Intersection is outside [0, 1]; entire segment survives.
                    appendSample(i)
                    appendSample(i + 1)
                }
                tEnter <= 0.0 && tExit >= 1.0 -> {
                    // Entire segment is inside the eraser circle.
                    flushCurrent()
                }
                tEnter > 0.0 && tExit >= 1.0 -> {
                    // Enters circle at tEnter and ends inside.
                    appendSample(i)
                    appendLerp(i, tEnter)
                    flushCurrent()
                }
                tEnter <= 0.0 && tExit < 1.0 -> {
                    // Starts inside circle and exits at tExit.
                    flushCurrent()
                    appendLerp(i, tExit)
                    appendSample(i + 1)
                }
                else -> {
                    // Passes completely through circle (0 < tEnter < tExit < 1): split into two pieces.
                    appendSample(i)
                    appendLerp(i, tEnter)
                    flushCurrent()
                    appendLerp(i, tExit)
                    appendSample(i + 1)
                }
            }
        }
        flushCurrent()
        return result
    }

    private fun segmentHitsCircle(
        x0: Double,
        y0: Double,
        x1: Double,
        y1: Double,
        cx: Double,
        cy: Double,
        r2: Double,
    ): Boolean {
        val dx = x1 - x0; val dy = y1 - y0
        val len2 = dx * dx + dy * dy
        val t = if (len2 < 1e-12) 0.0 else (((cx - x0) * dx + (cy - y0) * dy) / len2).coerceIn(0.0, 1.0)
        val px = x0 + dx * t - cx
        val py = y0 + dy * t - cy
        return px * px + py * py <= r2
    }

    private const val MIN_SURVIVOR_LEN = 0.75
}
