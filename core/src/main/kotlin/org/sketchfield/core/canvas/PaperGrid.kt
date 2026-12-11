package org.sketchfield.core.canvas

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/** World-space background guide. Display-only preference; never alters committed ink or Undo. */
enum class PaperGrid(val wire: Int) {
    NONE(0),
    DOTS(1),
    SQUARE(2),
    LINED(3),
    ISOMETRIC(4);

    companion object {
        const val BASE_SPACING = 36.0
        const val MIN_STEP_PX = 18.0
        val SQRT3 = sqrt(3.0)

        fun decode(wire: Int): PaperGrid = entries.firstOrNull { it.wire == wire } ?: NONE

        /**
         * Power-of-two world spacing so screen lines/dots stay legible at any zoom (0.125x..16x)
         * without collapsing into solid gray on E Ink.
         */
        fun effectiveSpacing(scale: Double, base: Double = BASE_SPACING): Double {
            if (!scale.isFinite() || scale <= 0.0) return base
            var spacing = base
            while (spacing * scale < MIN_STEP_PX) spacing *= 2.0
            while (spacing * scale > MIN_STEP_PX * 8.0 && spacing > base * 0.25) spacing *= 0.5
            return spacing
        }

        /** Inclusive integer index range [first, last] for multiples of [step] covering [min, max]. */
        fun indexRange(min: Double, max: Double, step: Double, maxCount: Int = 512): LongRange? {
            if (!min.isFinite() || !max.isFinite() || !step.isFinite() || step <= 0.0 || max < min) return null
            val first = floor(min / step)
            val last = ceil(max / step)
            if (!first.isFinite() || !last.isFinite() || last - first + 1.0 > maxCount) return null
            return first.toLong()..last.toLong()
        }
    }
}
