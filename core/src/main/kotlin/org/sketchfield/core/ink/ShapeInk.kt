package org.sketchfield.core.ink

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Conservative recognition on view-pixel samples. No fitting runs on ordinary MOVE or UP. */
object ShapeInk {
    fun line(first: StrokeSample, last: StrokeSample): List<StrokeSample> =
        if (first.x == last.x && first.y == last.y) listOf(first)
        else listOf(first, last.copy(pressure = first.pressure))

    fun recognize(samples: List<StrokeSample>, minSize: Double): List<StrokeSample>? {
        if (samples.size !in 5..4096) return null
        val first = samples.first()
        val last = samples.last()
        val l = samples.minOf { it.x }
        val r = samples.maxOf { it.x }
        val t = samples.minOf { it.y }
        val b = samples.maxOf { it.y }
        val w = r - l
        val h = b - t
        val travel = samples.zipWithNext().sumOf { (a, z) -> hypot(z.x - a.x, z.y - a.y) }
        val dx = last.x - first.x
        val dy = last.y - first.y
        val chord = hypot(dx, dy)
        if (chord >= minSize && travel <= chord * 1.12 &&
            samples.all { abs((it.x - first.x) * dy - (it.y - first.y) * dx) <= chord * maxOf(2.0, chord * .045) }
        ) return line(first, last)
        if (minOf(w, h) < minSize || chord > minOf(w, h) * .22 ||
            travel !in (w + h) * 1.35..(w + h) * 2.35) return null

        val cx = (l + r) / 2
        val cy = (t + b) / 2
        fun point(x: Double, y: Double) = first.copy(x = x, y = y)
        val corners = listOf(point(l, t), point(r, t), point(r, b), point(l, b))
        if (corners.all { c -> samples.any { hypot((it.x - c.x) / w, (it.y - c.y) / h) <= .15 } } &&
            samples.all { minOf((it.x - l) / w, (r - it.x) / w, (it.y - t) / h, (b - it.y) / h) <= .12 }
        ) return corners + corners.first()
        var sectors = 0
        for (p in samples) {
            val x = (p.x - cx) / (w / 2)
            val y = (p.y - cy) / (h / 2)
            if (hypot(x, y) !in .77..1.23) return null
            val sector = ((kotlin.math.atan2(y, x) + PI) * 8 / (2 * PI)).toInt().coerceIn(0, 7)
            sectors = sectors or (1 shl sector)
        }
        if (sectors != 255) return null
        val ring = List(48) { step ->
            val angle = 2 * PI * step / 48
            point(cx + w / 2 * cos(angle), cy + h / 2 * sin(angle))
        }
        return ring + ring.first()
    }
}
