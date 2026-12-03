package org.sketchfield.core.ink

/** A measured point in world units. Pressure and time are from the input, not the brush. */
data class StrokeSample(val x: Double, val y: Double, val timeMs: Long, val pressure: Float) {
    init {
        require(x.isFinite() && y.isFinite() && pressure.isFinite())
    }
}

/** World-space ink extent, including round caps. A tangency is not grounds for rejection. */
class InkBounds internal constructor(
    val left: Double, val top: Double, val right: Double, val bottom: Double,
) {
    fun intersects(left: Double, top: Double, right: Double, bottom: Double): Boolean =
        this.left <= right && this.right >= left && this.top <= bottom && this.bottom >= top

    fun union(other: InkBounds): InkBounds = InkBounds(minOf(left, other.left), minOf(top, other.top),
        maxOf(right, other.right), maxOf(bottom, other.bottom))
}

/** One round dot, then round-ended segments. Width in world units follows the arriving sample. */
object BasicPen {
    fun width(pressure: Float): Float = 2f + 4f * pressure.coerceIn(0f, 1f)

    internal fun bounds(samples: List<StrokeSample>): InkBounds {
        val first = samples.first()
        var left = first.x
        var right = first.x
        var top = first.y
        var bottom = first.y
        for (i in 1 until samples.size) {
            val p = samples[i]
            left = minOf(left, p.x)
            right = maxOf(right, p.x)
            top = minOf(top, p.y)
            bottom = maxOf(bottom, p.y)
        }
        // The maximum clamped width covers the dot and *both* caps of any arriving segment.
        val radius = width(1f) * 0.5
        return InkBounds(left - radius, top - radius, right + radius, bottom + radius)
    }

    inline fun replay(
        samples: List<StrokeSample>,
        dot: (StrokeSample, Float) -> Unit,
        segment: (StrokeSample, StrokeSample, Float) -> Unit,
    ) {
        if (samples.isEmpty()) return
        var from = samples[0]
        dot(from, width(from.pressure))
        for (i in 1 until samples.size) {
            val to = samples[i]
            segment(from, to, width(to.pressure))
            from = to
        }
    }
}
