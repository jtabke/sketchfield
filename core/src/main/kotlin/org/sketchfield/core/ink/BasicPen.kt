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

enum class PenSize(val wire: Int, val scale: Float) {
    MEDIUM(0, 1f), THIN(1, .65f), THICK(2, 1.65f);

    companion object {
        fun decode(wire: Int) = entries.firstOrNull { it.wire == wire }
            ?: throw IllegalArgumentException("Unknown pen size")
    }
}

/** One round dot per contour, then round-ended segments. Width follows the arriving sample. */
object BasicPen {
    fun width(pressure: Float, size: PenSize = PenSize.MEDIUM): Float =
        (2f + 4f * pressure.coerceIn(0f, 1f)) * size.scale
    val maxRadius: Double get() = width(1f, PenSize.THICK) * .5

    internal fun bounds(samples: List<StrokeSample>, size: PenSize = PenSize.MEDIUM): InkBounds {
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
        val radius = width(1f, size) * 0.5
        return InkBounds(left - radius, top - radius, right + radius, bottom + radius)
    }

    inline fun replay(
        samples: List<StrokeSample>,
        size: PenSize = PenSize.MEDIUM,
        breaks: Set<Int> = emptySet(),
        dot: (StrokeSample, Float) -> Unit,
        segment: (StrokeSample, StrokeSample, Float) -> Unit,
    ) {
        if (samples.isEmpty()) return
        var from = samples[0]
        dot(from, width(from.pressure, size))
        for (i in 1 until samples.size) {
            val to = samples[i]
            if (i in breaks) dot(to, width(to.pressure, size))
            else segment(from, to, width(to.pressure, size))
            from = to
        }
    }
}
