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

    companion object {
        fun of(left: Double, top: Double, right: Double, bottom: Double): InkBounds {
            require(left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite())
            return InkBounds(minOf(left, right), minOf(top, bottom), maxOf(left, right), maxOf(top, bottom))
        }
    }
}

enum class PenSize(val wire: Int, val scale: Float) {
    MEDIUM(0, 1f), THIN(1, .65f), THICK(2, 1.65f);

    companion object {
        fun decode(wire: Int) = entries.firstOrNull { it.wire == wire }
            ?: throw IllegalArgumentException("Unknown pen size")
    }
}

enum class InkStyle(val wire: Int) {
    PEN(0), FINELINER(1), HIGHLIGHTER(2), PENCIL(3), BRUSH(4);

    val isTranslucent get() = this == HIGHLIGHTER || this == PENCIL

    companion object {
        fun decode(wire: Int) = entries.firstOrNull { it.wire == wire }
            ?: throw IllegalArgumentException("Unknown stroke style")
    }
}

/** Opaque base colors tuned for clear separation on Kaleido 3 E Ink and LCD. */
enum class InkColor(val wire: Int, val rgb: Int) {
    BLACK(0, 0x000000), GRAY(1, 0x606060), BLUE(2, 0x1757AF), RED(3, 0xBE2431),
    GREEN(4, 0x20794D), YELLOW(5, 0xE4AE00),
    ORANGE(6, 0xD96514), PURPLE(7, 0x6E38A8), TEAL(8, 0x0E7C86),
    PINK(9, 0xC73B78), BROWN(10, 0x7A4B2A), LIGHT_GRAY(11, 0xA8A8A8),
    WHITE(12, 0xFFFFFF);

    companion object {
        fun decode(wire: Int) = entries.firstOrNull { it.wire == wire }
            ?: throw IllegalArgumentException("Unknown ink color")
    }
}

/** One round dot per contour, then round-ended segments. Width follows the arriving sample. */
object BasicPen {
    fun width(
        pressure: Float,
        size: PenSize = PenSize.MEDIUM,
        style: InkStyle = InkStyle.PEN,
        widthScale: Float = 1f,
    ): Float =
        when (style) {
            InkStyle.PEN -> 2f + 4f * pressure.coerceIn(0f, 1f)
            InkStyle.FINELINER -> 2.6f
            InkStyle.HIGHLIGHTER -> 14f
            InkStyle.PENCIL -> 2.0f + 2.4f * pressure.coerceIn(0f, 1f)
            InkStyle.BRUSH -> 1.8f + 11.2f * pressure.coerceIn(0f, 1f)
        } * size.scale * widthScale
    val maxRadius: Double get() = width(1f, PenSize.THICK, InkStyle.HIGHLIGHTER) * .5

    fun bounds(
        samples: List<StrokeSample>,
        size: PenSize = PenSize.MEDIUM,
        style: InkStyle = InkStyle.PEN,
        widthScale: Float = 1f,
    ): InkBounds {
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
        val radius = width(1f, size, style, widthScale) * 0.5
        return InkBounds(left - radius, top - radius, right + radius, bottom + radius)
    }

    fun bounds(
        xs: DoubleArray,
        ys: DoubleArray,
        size: PenSize = PenSize.MEDIUM,
        style: InkStyle = InkStyle.PEN,
        widthScale: Float = 1f,
    ): InkBounds {
        var left = xs[0]; var right = xs[0]
        var top = ys[0]; var bottom = ys[0]
        for (i in 1 until xs.size) {
            val x = xs[i]; val y = ys[i]
            if (x < left) left = x
            if (x > right) right = x
            if (y < top) top = y
            if (y > bottom) bottom = y
        }
        val radius = width(1f, size, style, widthScale) * 0.5
        return InkBounds(left - radius, top - radius, right + radius, bottom + radius)
    }

    inline fun replay(
        samples: List<StrokeSample>,
        size: PenSize = PenSize.MEDIUM,
        breaks: Set<Int> = emptySet(),
        style: InkStyle = InkStyle.PEN,
        start: Int = 0,
        widthScale: Float = 1f,
        dot: (StrokeSample, Float) -> Unit,
        segment: (StrokeSample, StrokeSample, Float) -> Unit,
    ) {
        if (start >= samples.size) return
        var from = samples[maxOf(0, start - 1)]
        if (start == 0) dot(from, width(from.pressure, size, style, widthScale))
        for (i in maxOf(1, start) until samples.size) {
            val to = samples[i]
            val width = width(to.pressure, size, style, widthScale)
            if (i in breaks) dot(to, width)
            else segment(from, to, width)
            from = to
        }
    }
}
