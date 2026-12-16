package org.sketchfield.core.ink

import kotlin.math.pow

/** Maps raw stylus pressure [0..1] to express light-touch (SOFT), neutral (LINEAR), or heavy-hand (FIRM) feel. */
enum class PressureCurve(val wire: Int) {
    SOFT(0),
    LINEAR(1),
    FIRM(2);

    fun shape(rawPressure: Float): Float {
        if (!rawPressure.isFinite()) return 0.5f
        val p = rawPressure.coerceIn(0f, 1f)
        return when (this) {
            SOFT -> p.toDouble().pow(0.65).toFloat()
            LINEAR -> p
            FIRM -> p.toDouble().pow(1.5).toFloat()
        }
    }

    companion object {
        fun decode(wire: Int): PressureCurve = entries.firstOrNull { it.wire == wire } ?: LINEAR
    }
}

/**
 * Pure-Kotlin zero-phase stroke stabilizer and Wacom EMR pencil-tilt shading curve.
 * Bidirectional smoothing eliminates endpoint drift while removing hand/digitizer tremor.
 */
object StrokeStabilizer {

    /**
     * Smooth spatial (x, y) coordinates while preserving exact first/last endpoints, timestamps, and pressures.
     * [amount] is in [0f, 1f]: 0 returns the input unchanged; 1 applies maximum silky stabilization.
     */
    fun smooth(samples: List<StrokeSample>, amount: Float): List<StrokeSample> {
        val strength = amount.coerceIn(0f, 1f)
        if (strength <= 0.01f || samples.size < 3) return samples
        val n = samples.size
        var xs = DoubleArray(n) { samples[it].x }
        var ys = DoubleArray(n) { samples[it].y }
        var nextX = DoubleArray(n)
        var nextY = DoubleArray(n)
        val passes = when {
            strength < 0.34f -> 1
            strength < 0.67f -> 2
            else -> 4
        }
        val weight = (0.25 + 0.50 * strength).coerceIn(0.0, 0.75)
        val keep = 1.0 - weight
        val halfW = weight * 0.5
        repeat(passes) {
            nextX[0] = xs[0]; nextY[0] = ys[0]
            nextX[n - 1] = xs[n - 1]; nextY[n - 1] = ys[n - 1]
            for (i in 1 until n - 1) {
                nextX[i] = xs[i] * keep + (xs[i - 1] + xs[i + 1]) * halfW
                nextY[i] = ys[i] * keep + (ys[i - 1] + ys[i + 1]) * halfW
            }
            val tmpX = xs; xs = nextX; nextX = tmpX
            val tmpY = ys; ys = nextY; nextY = tmpY
        }
        return List(n) { i ->
            val s = samples[i]
            StrokeSample(xs[i], ys[i], s.timeMs, s.pressure)
        }
    }

    /**
     * Compute a smooth width multiplier (1.0×..2.2×) for Graphite Pencil side-shading from stylus tilt
     * in radians (0 = vertical nib, ~1.0+ rad = angled shading hold).
     */
    fun pencilTiltMultiplier(tiltRad: Float): Float {
        if (!tiltRad.isFinite() || tiltRad <= TILT_START_RAD) return 1f
        val t = ((tiltRad - TILT_START_RAD) / (TILT_FULL_RAD - TILT_START_RAD)).coerceIn(0f, 1f)
        return 1f + t * t * 1.2f
    }

    private const val TILT_START_RAD = 0.40f // ~23° from vertical
    private const val TILT_FULL_RAD = 1.10f  // ~63° shading hold
}
