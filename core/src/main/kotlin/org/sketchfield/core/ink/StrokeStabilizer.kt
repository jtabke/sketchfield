package org.sketchfield.core.ink

import kotlin.math.pow

/**
 * Maps raw stylus pressure [0..1] to express light-touch (SOFT), balanced (LINEAR), or heavy-hand
 * (FIRM) feel. Calibrated for Wacom EMR / Android digitizers whose raw 0..4095 ADC reports linear
 * physical force (comfortable drawing sits around 0.15..0.45 and firm press around 0.65..0.75).
 */
enum class PressureCurve(val wire: Int) {
    SOFT(0),
    LINEAR(1),
    FIRM(2);

    fun shape(rawPressure: Float): Float {
        if (!rawPressure.isFinite()) return 0.5f
        val p = rawPressure.coerceIn(0f, 1f)
        return when (this) {
            SOFT -> ((p / 0.62f).coerceIn(0f, 1f)).toDouble().pow(0.55).toFloat()
            LINEAR -> ((p / 0.72f).coerceIn(0f, 1f)).toDouble().pow(0.65).toFloat()
            FIRM -> ((p / 0.88f).coerceIn(0f, 1f)).toDouble().pow(1.05).toFloat()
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
     * Modulate sample pressure by instantaneous travel direction relative to a 40° fountain-pen
     * chisel nib angle so downstrokes are bold and thin diagonal hairlines are crisp — stored
     * as standard pressure samples with zero format changes.
     */
    fun applyCalligraphyNib(samples: List<StrokeSample>, nibAngleDeg: Double = 40.0): List<StrokeSample> {
        if (samples.size < 2) return samples
        val nibRad = Math.toRadians(nibAngleDeg)
        return List(samples.size) { i ->
            val s = samples[i]
            val prev = samples[(i - 1).coerceAtLeast(0)]
            val next = samples[(i + 1).coerceAtMost(samples.lastIndex)]
            val dx = next.x - prev.x
            val dy = next.y - prev.y
            val len = kotlin.math.hypot(dx, dy)
            val chisel = if (len > 1e-4) {
                val strokeAngle = kotlin.math.atan2(dy, dx)
                (0.14 + 0.86 * kotlin.math.abs(kotlin.math.sin(strokeAngle - nibRad))).toFloat()
            } else 0.55f
            val blended = (chisel * (0.55f + 0.45f * s.pressure.coerceIn(0f, 1f))).coerceIn(0.08f, 1f)
            StrokeSample(s.x, s.y, s.timeMs, blended)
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
