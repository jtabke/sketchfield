package org.sketchfield.core.ink

/** A measured point in world units. Pressure and time are from the input, not the brush. */
data class StrokeSample(val x: Double, val y: Double, val timeMs: Long, val pressure: Float) {
    init {
        require(x.isFinite() && y.isFinite() && pressure.isFinite())
    }
}

/** One round dot, then round-ended segments. Width in world units follows the arriving sample. */
object BasicPen {
    fun width(pressure: Float): Float = 2f + 4f * pressure.coerceIn(0f, 1f)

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
