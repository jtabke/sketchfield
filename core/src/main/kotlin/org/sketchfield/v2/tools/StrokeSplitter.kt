package org.sketchfield.v2.tools

import kotlin.math.sqrt
import org.sketchfield.v2.ink.InputPoint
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

        if (n == 1) {
            val dx = samples.x(0) - cx
            val dy = samples.y(0) - cy
            return if (dx * dx + dy * dy <= r2) emptyList() else null
        }

        // Fast AABB-free pass: check if any segment actually intersects the circle before allocating.
        var anyHit = false
        for (i in 0 until n - 1) {
            if (segmentHitsCircle(samples.x(i), samples.y(i), samples.x(i + 1), samples.y(i + 1), cx, cy, r2)) {
                anyHit = true
                break
            }
        }
        if (!anyHit) return null

        val result = ArrayList<PackedSamples>(2)
        var current = ArrayList<InputPoint>(n)

        fun flushCurrent() {
            if (current.size >= 2) {
                var len = 0.0
                for (k in 0 until current.size - 1) {
                    val sdx = current[k + 1].x - current[k].x
                    val sdy = current[k + 1].y - current[k].y
                    len += sqrt(sdx * sdx + sdy * sdy)
                    if (len >= MIN_SURVIVOR_LEN) break
                }
                if (len >= MIN_SURVIVOR_LEN) {
                    result.add(PackedSamples.from(current))
                }
            }
            current = ArrayList()
        }

        fun pointAt(i: Int): InputPoint = InputPoint(
            x = samples.x(i),
            y = samples.y(i),
            timeMs = samples.timeMs(i),
            pressure = samples.pressure(i),
            tiltRad = samples.tiltRad(i),
        )

        fun lerpPoint(i: Int, t: Double): InputPoint {
            val x0 = samples.x(i); val y0 = samples.y(i)
            val x1 = samples.x(i + 1); val y1 = samples.y(i + 1)
            val t0 = samples.timeMs(i); val t1 = samples.timeMs(i + 1)
            val p0 = samples.pressure(i); val p1 = samples.pressure(i + 1)
            val tl0 = samples.tiltRad(i); val tl1 = samples.tiltRad(i + 1)
            val tf = t.toFloat()
            return InputPoint(
                x = x0 + (x1 - x0) * t,
                y = y0 + (y1 - y0) * t,
                timeMs = t0 + ((t1 - t0) * t).toLong(),
                pressure = p0 + (p1 - p0) * tf,
                tiltRad = tl0 + (tl1 - tl0) * tf,
            )
        }

        fun appendPoint(pt: InputPoint) {
            val last = current.lastOrNull()
            if (last != null) {
                val pdx = pt.x - last.x
                val pdy = pt.y - last.y
                if (pdx * pdx + pdy * pdy < 1e-8) return
            }
            current.add(pt)
        }

        for (i in 0 until n - 1) {
            val x0 = samples.x(i); val y0 = samples.y(i)
            val x1 = samples.x(i + 1); val y1 = samples.y(i + 1)
            val dx = x1 - x0; val dy = y1 - y0
            val fx = x0 - cx; val fy = y0 - cy
            val a = dx * dx + dy * dy

            if (a < 1e-12) {
                if (fx * fx + fy * fy <= r2) {
                    flushCurrent()
                } else {
                    appendPoint(pointAt(i))
                }
                continue
            }

            val b = 2.0 * (fx * dx + fy * dy)
            val c = fx * fx + fy * fy - r2
            val disc = b * b - 4.0 * a * c
            if (disc <= 0.0) {
                // Segment lies strictly outside circle.
                appendPoint(pointAt(i))
                appendPoint(pointAt(i + 1))
                continue
            }

            val sqrtDisc = sqrt(disc)
            val inv2a = 0.5 / a
            val tEnter = (-b - sqrtDisc) * inv2a
            val tExit = (-b + sqrtDisc) * inv2a

            when {
                tExit <= 0.0 || tEnter >= 1.0 -> {
                    // Intersection is outside [0, 1]; entire segment survives.
                    appendPoint(pointAt(i))
                    appendPoint(pointAt(i + 1))
                }
                tEnter <= 0.0 && tExit >= 1.0 -> {
                    // Entire segment is inside the eraser circle.
                    flushCurrent()
                }
                tEnter > 0.0 && tExit >= 1.0 -> {
                    // Enters circle at tEnter and ends inside.
                    appendPoint(pointAt(i))
                    appendPoint(lerpPoint(i, tEnter))
                    flushCurrent()
                }
                tEnter <= 0.0 && tExit < 1.0 -> {
                    // Starts inside circle and exits at tExit.
                    flushCurrent()
                    appendPoint(lerpPoint(i, tExit))
                    appendPoint(pointAt(i + 1))
                }
                else -> {
                    // Passes completely through circle (0 < tEnter < tExit < 1): split into two pieces.
                    appendPoint(pointAt(i))
                    appendPoint(lerpPoint(i, tEnter))
                    flushCurrent()
                    appendPoint(lerpPoint(i, tExit))
                    appendPoint(pointAt(i + 1))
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
