package org.sketchfield.v2.ink

import java.nio.ByteBuffer
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Product-sketching brush lineup designed from Day 1 around E Ink physics and Wacom EMR.
 *
 * - Opaque line brushes (PENCIL, FINELINER, CONTOUR, BRUSH) use BOOX zero-flash raw ink on
 *   white paper for ~15 ms latency with zero post-lift repaint flash.
 * - MARKER (Copic MULTIPLY wash) and WHITE highlight ink render directly over the O(1) tiled
 *   viewport cache with regional ANIMATION_QUALITY updates for 100% WYSIWYG color layering.
 */
enum class ProductBrush(
    val wire: Int,
    val shortLabel: String,
    val displayName: String,
    val roleLabel: String,
    val minWidth: Float,
    val maxWidth: Float,
    val defaultScale: Float,
    val pressureSensitive: Boolean,
    val translucent: Boolean,
    val tiltSensitive: Boolean,
) {
    PENCIL(
        wire = 0,
        shortLabel = "Pencil",
        displayName = "Pencil",
        roleLabel = "Sketch & tilt shade",
        minWidth = 1.4f,
        maxWidth = 7.2f,
        defaultScale = 1.0f,
        pressureSensitive = true,
        translucent = true,
        tiltSensitive = true,
    ),
    FINELINER(
        wire = 1,
        shortLabel = "Fine",
        displayName = "Fineliner",
        roleLabel = "Technical Micron",
        minWidth = 2.2f,
        maxWidth = 2.2f,
        defaultScale = 1.0f,
        pressureSensitive = false,
        translucent = false,
        tiltSensitive = false,
    ),
    CONTOUR(
        wire = 2,
        shortLabel = "Contour",
        displayName = "Contour pen",
        roleLabel = "Line weight",
        minWidth = 1.2f,
        maxWidth = 10.5f,
        defaultScale = 1.0f,
        pressureSensitive = true,
        translucent = false,
        tiltSensitive = false,
    ),
    MARKER(
        wire = 3,
        shortLabel = "Marker",
        displayName = "Marker",
        roleLabel = "Copic wash",
        minWidth = 18.0f,
        maxWidth = 18.0f,
        defaultScale = 1.0f,
        pressureSensitive = false,
        translucent = true,
        tiltSensitive = false,
    ),
    BRUSH(
        wire = 4,
        shortLabel = "Brush",
        displayName = "Brush",
        roleLabel = "Bold fill & highlights",
        minWidth = 1.4f,
        maxWidth = 22.0f,
        defaultScale = 1.0f,
        pressureSensitive = true,
        translucent = false,
        tiltSensitive = false,
    );

    /** World-space diameter for a calibrated [pressure] in [0..1] and [tiltRad] in [0..PI/2]. */
    fun widthAt(pressure: Float, scale: Float = 1f, tiltRad: Float = 0f): Float {
        val base = if (!pressureSensitive) {
            minWidth
        } else {
            val p = pressure.coerceIn(0f, 1f)
            minWidth + (maxWidth - minWidth) * p
        }
        val tiltMult = if (tiltSensitive) StylusCalibration.pencilTiltMultiplier(tiltRad) else 1f
        return base * scale.coerceIn(0.3f, 3.5f) * tiltMult
    }

    /** Worst-case radius for spatial culling and bounding boxes. */
    fun maxRadius(scale: Float = 1f): Double {
        val tiltMax = if (tiltSensitive) StylusCalibration.MAX_TILT_MULT else 1f
        return maxWidth * scale.coerceIn(0.3f, 3.5f) * tiltMax * 0.5
    }

    /**
     * True when this brush + color can run on BOOX ~15 ms hardware raw ink.
     * - Opaque dark/colored brushes (Pencil, Fineliner, Contour, Brush) stay zero-flash on lift.
     * - Marker runs at native ~15 ms hardware speed with Copic-matched tint, then performs one
     *   tight regional MULTIPLY settle over only the stroke bounds after lift so black linework
     *   stays razor crisp.
     * - White highlight ink uses the WYSIWYG overlay so highlights layer accurately over ink.
     */
    fun supportsHardwareRawInk(color: PaletteColor): Boolean =
        color != PaletteColor.WHITE

    companion object {
        fun decode(wire: Int): ProductBrush = entries.firstOrNull { it.wire == wire } ?: CONTOUR
    }
}

/**
 * Product-sketching palette tuned for Kaleido 3 E Ink & Copic workflows.
 * Top row: Black, Cool Gray 7 (C7), Cool Gray 2 (C2), White (Gelly Roll highlights).
 */
enum class PaletteColor(val wire: Int, val rgb: Int, val label: String) {
    BLACK(0, 0x000000, "Black"),
    GRAY_DARK(1, 0x585858, "Cool Gray 7"),
    GRAY_LIGHT(2, 0xA6A6A6, "Cool Gray 2"),
    WHITE(3, 0xFFFFFF, "White"),
    BLUE(4, 0x1757AF, "Cobalt Blue"),
    TEAL(5, 0x0E7C86, "Teal"),
    GREEN(6, 0x20794D, "Forest"),
    PURPLE(7, 0x6E38A8, "Violet"),
    RED(8, 0xBE2431, "Signal Red"),
    ORANGE(9, 0xD96514, "Design Orange"),
    YELLOW(10, 0xE4AE00, "Ochre Yellow"),
    PINK(11, 0xC73B78, "Magenta"),
    BROWN(12, 0x7A4B2A, "Warm Umber");

    val argb: Int get() = (0xFF shl 24) or rgb

    companion object {
        val grayscaleRow: List<PaletteColor> = listOf(BLACK, GRAY_DARK, GRAY_LIGHT, WHITE)
        val coolRow: List<PaletteColor> = listOf(BLUE, TEAL, GREEN, PURPLE)
        val warmRow: List<PaletteColor> = listOf(RED, ORANGE, YELLOW, PINK)
        val earthRow: List<PaletteColor> = listOf(BROWN)
        val quickDefaults: List<PaletteColor> = listOf(BLACK, GRAY_DARK, GRAY_LIGHT, WHITE)

        fun decode(wire: Int): PaletteColor = entries.firstOrNull { it.wire == wire } ?: BLACK
    }
}

/**
 * Wacom EMR ergonomic pressure calibration and tilt math.
 * Real 12-bit Wacom EMR digitizers report linear physical force over 0..4095 where feather touch
 * sits at 0.01..0.05, comfortable sketching at 0.08..0.30, and firm accents at 0.45..0.85+.
 *
 * Uses a smooth rational-power curve `f(p) = (p^g * (1 + k)) / (p^g + k)` so:
 * - Light touches map smoothly above zero with zero low-end deadzone cutout.
 * - Normal sketching occupies the rich center of the dynamic range.
 * - Heavy pressure continues to grow smoothly all the way to 1.0 without hard flat-clipping.
 */
enum class PressureFeel(val wire: Int, val label: String) {
    SOFT(0, "Soft"),
    BALANCED(1, "Balanced"),
    FIRM(2, "Firm");

    fun calibrate(rawNormalized: Float): Float {
        if (!rawNormalized.isFinite()) return 0.5f
        val p = rawNormalized.coerceIn(0f, 1f).toDouble()
        if (p <= 0.0) return 0f
        if (p >= 1.0) return 1f
        val (gamma, k) = when (this) {
            SOFT -> 0.68 to 0.38
            BALANCED -> 0.78 to 0.55
            FIRM -> 0.95 to 1.15
        }
        val pg = p.pow(gamma)
        return ((pg * (1.0 + k)) / (pg + k)).toFloat().coerceIn(0f, 1f)
    }

    companion object {
        fun decode(wire: Int): PressureFeel = entries.firstOrNull { it.wire == wire } ?: BALANCED
    }
}

object StylusCalibration {
    const val TILT_START_RAD = 0.38f // ~22 deg from vertical
    const val TILT_FULL_RAD = 1.12f  // ~64 deg shading hold
    const val MAX_TILT_MULT = 2.4f

    fun pencilTiltMultiplier(tiltRad: Float): Float {
        if (!tiltRad.isFinite() || tiltRad <= TILT_START_RAD) return 1f
        val t = ((tiltRad - TILT_START_RAD) / (TILT_FULL_RAD - TILT_START_RAD)).coerceIn(0f, 1f)
        return 1f + t * t * (MAX_TILT_MULT - 1f)
    }

    fun pencilAlpha(pressure: Float, tiltRad: Float = 0f): Int {
        val p = pressure.coerceIn(0f, 1f).toDouble()
        val base = 96.0 + 159.0 * p.pow(0.60)
        // Side-shading lowers density slightly so wide graphite strokes layer softly like a real 2B pencil.
        val tiltSoften = if (tiltRad > TILT_START_RAD) {
            val t = ((tiltRad - TILT_START_RAD) / (TILT_FULL_RAD - TILT_START_RAD)).coerceIn(0f, 1f)
            1.0 - 0.25 * t
        } else 1.0
        return (base * tiltSoften).toInt().coerceIn(72, 255)
    }

    const val MARKER_ALPHA = 98
    const val WHITE_MARKER_ALPHA = 150
}

/** Single stylus measurement in double world coordinates with calibrated pressure and Wacom tilt. */
data class InputPoint(
    val x: Double,
    val y: Double,
    val timeMs: Long,
    val pressure: Float,
    val tiltRad: Float = 0f,
) {
    init {
        require(x.isFinite() && y.isFinite() && pressure.isFinite() && tiltRad.isFinite())
    }
}

/**
 * Zero-boxing packed primitive storage for a stroke's samples, including per-sample tilt.
 * Binary format (v2): magic 0x53463253 ("SF2S"), count (int), then per sample:
 * x (double 8), y (double 8), timeMs (long 8), pressureU16 (2), tiltU16 (2) = 28 bytes/sample.
 */
class PackedSamples(
    val xs: DoubleArray,
    val ys: DoubleArray,
    val times: LongArray,
    val pressures: FloatArray,
    val tilts: FloatArray,
) {
    val size: Int get() = xs.size

    init {
        require(xs.isNotEmpty())
        require(ys.size == xs.size && times.size == xs.size && pressures.size == xs.size && tilts.size == xs.size)
    }

    fun x(i: Int): Double = xs[i]
    fun y(i: Int): Double = ys[i]
    fun timeMs(i: Int): Long = times[i]
    fun pressure(i: Int): Float = pressures[i]
    fun tiltRad(i: Int): Float = tilts[i]

    fun point(i: Int): InputPoint = InputPoint(xs[i], ys[i], times[i], pressures[i], tilts[i])

    fun translated(dx: Double, dy: Double): PackedSamples = PackedSamples(
        xs = DoubleArray(size) { xs[it] + dx },
        ys = DoubleArray(size) { ys[it] + dy },
        times = times.copyOf(),
        pressures = pressures.copyOf(),
        tilts = tilts.copyOf(),
    )

    fun transformed(dx: Double, dy: Double, pivotX: Double, pivotY: Double, scale: Double, angleRad: Double): PackedSamples {
        val c = kotlin.math.cos(angleRad)
        val s = kotlin.math.sin(angleRad)
        val nxs = DoubleArray(size)
        val nys = DoubleArray(size)
        for (i in 0 until size) {
            val rx = (xs[i] - pivotX) * scale
            val ry = (ys[i] - pivotY) * scale
            nxs[i] = pivotX + rx * c - ry * s + dx
            nys[i] = pivotY + rx * s + ry * c + dy
        }
        return PackedSamples(nxs, nys, times.copyOf(), pressures.copyOf(), tilts.copyOf())
    }

    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(8 + size * 28)
        buf.putInt(MAGIC)
        buf.putInt(size)
        for (i in 0 until size) {
            buf.putDouble(xs[i])
            buf.putDouble(ys[i])
            buf.putLong(times[i])
            val pU16 = (pressures[i].coerceIn(0f, 1f) * 65535f).toInt().coerceIn(0, 65535)
            val tU16 = ((tilts[i].coerceIn(0f, MAX_TILT_ENCODE) / MAX_TILT_ENCODE) * 65535f).toInt().coerceIn(0, 65535)
            buf.putShort(pU16.toShort())
            buf.putShort(tU16.toShort())
        }
        return buf.array()
    }

    /** Zero-phase bidirectional spatial smoothing keeping endpoints, pressure, and tilt exact. */
    fun smoothed(amount: Float): PackedSamples {
        val s = amount.coerceIn(0f, 1f)
        if (s <= 0.01f || size < 3) return this
        var cx = xs.copyOf()
        var cy = ys.copyOf()
        var nx = DoubleArray(size)
        var ny = DoubleArray(size)
        val passes = when {
            s < 0.34f -> 1
            s < 0.67f -> 2
            else -> 4
        }
        val weight = (0.25 + 0.50 * s).coerceIn(0.0, 0.75)
        val keep = 1.0 - weight
        val half = weight * 0.5
        repeat(passes) {
            nx[0] = cx[0]; ny[0] = cy[0]
            nx[size - 1] = cx[size - 1]; ny[size - 1] = cy[size - 1]
            for (i in 1 until size - 1) {
                nx[i] = cx[i] * keep + (cx[i - 1] + cx[i + 1]) * half
                ny[i] = cy[i] * keep + (cy[i - 1] + cy[i + 1]) * half
            }
            val tx = cx; cx = nx; nx = tx
            val ty = cy; cy = ny; ny = ty
        }
        return PackedSamples(cx, cy, times.copyOf(), pressures.copyOf(), tilts.copyOf())
    }

    /** Distance from world point (px, py) to nearest polyline segment. */
    fun distanceTo(px: Double, py: Double): Double {
        if (size == 1) return hypot(px - xs[0], py - ys[0])
        var best = Double.POSITIVE_INFINITY
        for (i in 1 until size) {
            val ax = xs[i - 1]; val ay = ys[i - 1]
            val bx = xs[i]; val by = ys[i]
            val vx = bx - ax; val vy = by - ay
            val lenSq = vx * vx + vy * vy
            val d = if (lenSq <= 1e-12) {
                hypot(px - ax, py - ay)
            } else {
                val t = (((px - ax) * vx + (py - ay) * vy) / lenSq).coerceIn(0.0, 1.0)
                hypot(px - (ax + t * vx), py - (ay + t * vy))
            }
            if (d < best) best = d
        }
        return best
    }

    companion object {
        private const val MAGIC = 0x53463253 // "SF2S"
        private const val MAX_TILT_ENCODE = 1.5707964f // PI / 2

        fun from(points: List<InputPoint>): PackedSamples {
            val n = points.size
            val xs = DoubleArray(n)
            val ys = DoubleArray(n)
            val ts = LongArray(n)
            val ps = FloatArray(n)
            val tilts = FloatArray(n)
            for (i in 0 until n) {
                val p = points[i]
                xs[i] = p.x; ys[i] = p.y; ts[i] = p.timeMs; ps[i] = p.pressure; tilts[i] = p.tiltRad
            }
            return PackedSamples(xs, ys, ts, ps, tilts)
        }

        fun decode(bytes: ByteArray): PackedSamples {
            require(bytes.size >= 8) { "Truncated v2 sample blob" }
            val buf = ByteBuffer.wrap(bytes)
            val magic = buf.int
            require(magic == MAGIC) { "Invalid v2 sample magic" }
            val n = buf.int
            require(n > 0 && bytes.size == 8 + n * 28) { "Malformed v2 sample count: $n" }
            val xs = DoubleArray(n)
            val ys = DoubleArray(n)
            val ts = LongArray(n)
            val ps = FloatArray(n)
            val tilts = FloatArray(n)
            for (i in 0 until n) {
                xs[i] = buf.double
                ys[i] = buf.double
                ts[i] = buf.long
                ps[i] = (buf.short.toInt() and 0xFFFF) / 65535f
                tilts[i] = ((buf.short.toInt() and 0xFFFF) / 65535f) * MAX_TILT_ENCODE
            }
            return PackedSamples(xs, ys, ts, ps, tilts)
        }
    }
}
