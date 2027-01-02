package org.sketchfield.v2.ink

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sqrt

/** Rendering blend pipeline shared across the brush engine. */
enum class BlendKind { OPAQUE, GRAPHITE_GRAIN, CHISEL_NIB, MULTIPLY_BUILDUP }

/** Stroke line pattern for straight lines, geometric shapes, and vector strokes. */
enum class LineStyle(val wire: Int, val label: String) {
    SOLID(0, "Solid"),
    DASHED(1, "Dashed"),
    DOTTED(2, "Dotted");

    companion object {
        fun decode(wire: Int): LineStyle = entries.firstOrNull { it.wire == wire } ?: SOLID
    }
}

/**
 * Unified data-driven physics profile for a brush: controls width dynamics, per-brush taper,
 * tilt shading, pigment blending, and calibrated BOOX hardware raw-ink parameters from one place.
 */
data class BrushProfile(
    val minWidth: Float,
    val maxWidth: Float,
    val pressureExp: Float = 1.0f,
    val tiltWidthMax: Float = 1.0f,
    val blendKind: BlendKind = BlendKind.OPAQUE,
    val baseAlpha: Int = 255,
    val booxLiveWidthMult: Float = 1.0f,
    val booxLiveTintWhite: Float = 0f,
    val booxLiveMinPx: Float = 1.2f,
    val minScale: Float = 0.45f,
    val maxScale: Float = 3.60f,
    val sizePresets: List<Float> = listOf(0.55f, 1.0f, 1.80f, 3.00f),
)

/**
 * Product-sketching brush lineup designed from Day 1 around E Ink physics and Wacom EMR.
 *
 * - Opaque line brushes (PENCIL, FINELINER, CONTOUR, CHISEL, BRUSH) use BOOX zero-flash raw ink
 *   on white paper for ~15 ms latency with zero post-lift repaint flash.
 * - MARKER (Copic multi-pass MULTIPLY wash) and WHITE highlight ink render on the hardware GPU
 *   backing layer with transient BSR ANIMATION_X for 100% WYSIWYG buildup with zero lift jump.
 */
enum class ProductBrush(
    val wire: Int,
    val shortLabel: String,
    val displayName: String,
    val roleLabel: String,
    val profile: BrushProfile,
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
        profile = BrushProfile(
            minWidth = 1.6f,
            maxWidth = 7.2f,
            pressureExp = 1.20f,
            tiltWidthMax = 2.4f,
            blendKind = BlendKind.GRAPHITE_GRAIN,
            baseAlpha = 220,
            booxLiveWidthMult = 0.95f,
            booxLiveTintWhite = 0f,
            booxLiveMinPx = 1.4f,
            minScale = 0.40f,
            maxScale = 3.20f,
            sizePresets = listOf(0.45f, 1.00f, 1.75f, 2.75f),
        ),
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
        profile = BrushProfile(
            minWidth = 2.2f,
            maxWidth = 2.2f,
            blendKind = BlendKind.OPAQUE,
            booxLiveWidthMult = 1.00f,
            booxLiveMinPx = 1.2f,
            minScale = 0.55f,
            maxScale = 3.60f,
            sizePresets = listOf(0.55f, 1.00f, 1.80f, 3.00f),
        ),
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
        profile = BrushProfile(
            minWidth = 1.0f,
            maxWidth = 8.5f,
            pressureExp = 1.45f,
            blendKind = BlendKind.OPAQUE,
            booxLiveWidthMult = 1.15f,
            booxLiveMinPx = 5.8f,
            minScale = 0.45f,
            maxScale = 3.80f,
            sizePresets = listOf(0.55f, 1.00f, 1.85f, 3.10f),
        ),
        defaultScale = 1.0f,
        pressureSensitive = true,
        translucent = false,
        tiltSensitive = false,
    ),
    CHISEL(
        wire = 5,
        shortLabel = "Chisel",
        displayName = "Chisel",
        roleLabel = "Calligraphy nib",
        profile = BrushProfile(
            minWidth = 2.0f,
            maxWidth = 10.5f,
            pressureExp = 1.35f,
            blendKind = BlendKind.CHISEL_NIB,
            booxLiveWidthMult = 1.00f,
            booxLiveTintWhite = 0f,
            booxLiveMinPx = 3.2f,
            minScale = 0.55f,
            maxScale = 3.60f,
            sizePresets = listOf(0.60f, 1.00f, 1.80f, 3.00f),
        ),
        defaultScale = 1.0f,
        pressureSensitive = true,
        translucent = false,
        tiltSensitive = false,
    ),
    BRUSH(
        wire = 4,
        shortLabel = "Brush",
        displayName = "Brush",
        roleLabel = "Bold fill & highlights",
        profile = BrushProfile(
            minWidth = 0.8f,
            maxWidth = 24.0f,
            pressureExp = 1.85f,
            blendKind = BlendKind.OPAQUE,
            booxLiveWidthMult = 1.18f,
            booxLiveMinPx = 5.2f,
            minScale = 0.45f,
            maxScale = 3.50f,
            sizePresets = listOf(0.55f, 1.00f, 1.80f, 2.90f),
        ),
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
        profile = BrushProfile(
            minWidth = 18.0f,
            maxWidth = 18.0f,
            blendKind = BlendKind.MULTIPLY_BUILDUP,
            baseAlpha = 84,
            booxLiveWidthMult = 1.00f,
            booxLiveTintWhite = 0.62f,
            minScale = 0.50f,
            maxScale = 3.20f,
            sizePresets = listOf(0.55f, 1.00f, 1.80f, 2.80f),
        ),
        defaultScale = 1.0f,
        pressureSensitive = false,
        translucent = true,
        tiltSensitive = false,
    );

    val minWidth: Float get() = profile.minWidth
    val maxWidth: Float get() = profile.maxWidth

    /** Clamp a UI brush scale to this brush's honest physical hardware/render range. */
    fun clampScale(scale: Float): Float = scale.coerceIn(profile.minScale, profile.maxScale)

    /** Quantized 0..3 size bucket for compact rail visual indicators. */
    fun sizeBucket(scale: Float): Int {
        val clamped = clampScale(scale).toDouble()
        val lo = profile.minScale.toDouble()
        val hi = profile.maxScale.toDouble()
        val frac = (kotlin.math.ln(clamped / lo) / kotlin.math.ln(hi / lo)).coerceIn(0.0, 1.0)
        return (frac * 3.0 + 0.5).toInt().coerceIn(0, 3)
    }

    /** Precomputed 257-entry LUT for `p.pow(profile.pressureExp)` to avoid per-sample `Double.pow()`. */
    private val pressureLut: FloatArray = FloatArray(257) { i ->
        (i / 256.0).pow(profile.pressureExp.toDouble()).toFloat()
    }

    /** Calibrated width passed to BOOX hardware CHARCOAL / NeoCharcoalPen for 1:1 live-to-rerender parity. */
    fun nativeCharcoalWidth(scale: Float): Float =
        (profile.maxWidth * profile.booxLiveWidthMult * scale).coerceAtLeast(0.5f)

    /** Honest physical screen-pixel width readout shown in brush/shape popovers. */
    fun displayWidthPx(scale: Float): Float =
        if (this == PENCIL) {
            // Matches BOOX native NeoCharcoalPen rendered width at natural ~35° writing tilt.
            4.5f + 1.45f * nativeCharcoalWidth(scale)
        } else {
            widthAt(0.55f, scale)
        }

    /** World-space diameter for a calibrated [pressure] in [0..1] and [tiltRad] in [0..PI/2]. */
    fun widthAt(pressure: Float, scale: Float = 1f, tiltRad: Float = 0f): Float {
        val base = if (!pressureSensitive) {
            profile.minWidth
        } else {
            val clamped = pressure.coerceIn(0f, 1f)
            val scaled = clamped * 256f
            val idx = scaled.toInt()
            val p = if (idx >= 256) {
                pressureLut[256]
            } else {
                val lo = pressureLut[idx]
                lo + (pressureLut[idx + 1] - lo) * (scaled - idx)
            }
            profile.minWidth + (profile.maxWidth - profile.minWidth) * p
        }
        val tiltMult = if (tiltSensitive) StylusCalibration.pencilTiltMultiplier(tiltRad, profile.tiltWidthMax) else 1f
        return base * scale.coerceIn(MIN_WORLD_SCALE, MAX_WORLD_SCALE) * tiltMult
    }

    /** Worst-case radius for spatial culling and bounding boxes. */
    fun maxRadius(scale: Float = 1f): Double {
        val tiltMax = if (tiltSensitive) profile.tiltWidthMax else 1f
        return profile.maxWidth * scale.coerceIn(MIN_WORLD_SCALE, MAX_WORLD_SCALE) * tiltMax * 0.5
    }

    /**
     * True when this brush + color runs on BOOX zero-flash hardware raw ink.
     * - Opaque line brushes (PENCIL, FINELINER, CONTOUR, CHISEL, BRUSH) run on BOOX TouchHelper
     *   for ~15 ms latency and zero post-lift flash.
     * - MARKER (multi-pass BlendMode.MULTIPLY Copic wash) and WHITE ink render on the GPU backing
     *   layer with transient BSR ANIMATION_X so buildup and white highlights are 100% WYSIWYG.
     */
    fun supportsHardwareRawInk(color: PaletteColor): Boolean =
        this != MARKER && color != PaletteColor.WHITE

    companion object {
        const val MIN_WORLD_SCALE = 0.01f
        const val MAX_WORLD_SCALE = 200.0f

        /** Convert screen-constant UI brush scale into world-space stroke scale at [cameraScale]. */
        fun worldScaleForZoom(screenWidthScale: Float, cameraScale: Double): Float =
            (screenWidthScale / cameraScale.coerceAtLeast(0.05)).toFloat().coerceIn(MIN_WORLD_SCALE, MAX_WORLD_SCALE)

        fun decode(wire: Int): ProductBrush = entries.firstOrNull { it.wire == wire } ?: CONTOUR
    }
}

/**
 * Product-sketching palette tuned for Kaleido 3 E Ink & Copic workflows.
 * Top row: Black, Cool Gray 7 (C7), Cool Gray 2 (C2), White (Gelly Roll highlights).
 * Chromatic values are calibrated so every RGB channel stays safely on one side of Kaleido 3's
 * ~128 hardware fast-draw CFA threshold (both opaque and Pencil-tinted), preventing live-to-rerender
 * hue flips (e.g. Orange -> Yellow/Red or Purple -> Pink/Blue).
 */
enum class PaletteColor(val wire: Int, val rgb: Int, val label: String) {
    BLACK(0, 0x000000, "Black"),
    GRAY_DARK(1, 0x585858, "Cool Gray 7"),
    GRAY_LIGHT(2, 0xA6A6A6, "Cool Gray 2"),
    WHITE(3, 0xFFFFFF, "White"),
    BLUE(4, 0x1646C8, "Cobalt Blue"),
    TEAL(5, 0x0A9BA6, "Teal"),
    GREEN(6, 0x1E9B4B, "Forest Green"),
    PURPLE(7, 0xA028D8, "Violet"),
    RED(8, 0xC81826, "Signal Red"),
    ORANGE(9, 0xF58400, "Design Orange"),
    YELLOW(10, 0xE8B800, "Ochre Yellow"),
    PINK(11, 0xD82894, "Magenta"),
    BROWN(12, 0x8E5228, "Warm Umber");

    val argb: Int get() = (0xFF shl 24) or rgb

    companion object {
        val grayscaleRow: List<PaletteColor> = listOf(BLACK, GRAY_DARK, GRAY_LIGHT, WHITE)
        val coolRow: List<PaletteColor> = listOf(BLUE, TEAL, GREEN, PURPLE)
        val warmRow: List<PaletteColor> = listOf(RED, ORANGE, YELLOW, PINK)
        val earthRow: List<PaletteColor> = listOf(BROWN)
        /**
         * Left-rail quick palette: 4 sketching neutrals + Kaleido 3's 6 distinct native
         * RGB/CMY hardware primaries/secondaries (zero hue flip between raw ink & re-render).
         */
        val quickDefaults: List<PaletteColor> = listOf(
            BLACK, GRAY_DARK, GRAY_LIGHT, WHITE,
            RED, YELLOW, GREEN, TEAL, BLUE, PURPLE,
        )

        fun decode(wire: Int): PaletteColor = entries.firstOrNull { it.wire == wire } ?: BLACK
    }
}

/**
 * User-calibrated physical stylus force profile (fitted from a single light-to-heavy sweep).
 * Adapts Sketchfield cleanly to any Wacom EMR nib stiffness (BOOX, Lamy, Staedtler, Wacom One)
 * and personal hand pressure.
 */
data class StylusProfile(
    val minForce: Float = DEFAULT_MIN_FORCE,
    val midForce: Float = DEFAULT_MID_FORCE,
    val maxForce: Float = DEFAULT_MAX_FORCE,
) {
    /** Map raw linear EMR force [0..1] into ergonomic normalized [0..1] matching this user's nib. */
    fun normalize(rawForce: Float): Float {
        if (!rawForce.isFinite()) return 0.5f
        val r = rawForce.coerceIn(0f, 1f)
        if (r <= 0f) return 0f
        if (r >= 1f) return 1f
        val lo = minForce.coerceIn(0.001f, 0.10f)
        val hi = maxForce.coerceIn(lo + 0.25f, 1.0f)
        // Soft knee above maxForce so heavy deliberate presses keep growing smoothly up to 1.0.
        val scaled = if (r <= hi) {
            ((r - lo * 0.5f) / (hi - lo * 0.5f)).coerceIn(0.01f, 0.94f)
        } else {
            0.94f + 0.06f * ((r - hi) / (1f - hi).coerceAtLeast(0.05f)).coerceIn(0f, 1f)
        }
        // Shift midpoint smoothly so the user's comfortable midForce lands near ~0.35 before feel curve.
        val midFrac = ((midForce - lo * 0.5f) / (hi - lo * 0.5f)).coerceIn(0.12f, 0.65f)
        val exp = (kotlin.math.ln(0.35) / kotlin.math.ln(midFrac.toDouble())).coerceIn(0.55, 1.80)
        return scaled.toDouble().pow(exp).toFloat().coerceIn(0f, 1f)
    }

    /** Hardware live-width compensation multiplier for BOOX TouchHelper based on user hand lightness. */
    fun booxHandCompensation(): Float =
        (DEFAULT_MID_FORCE / midForce.coerceIn(0.08f, 0.45f)).toDouble().pow(0.28).toFloat().coerceIn(0.85f, 1.22f)

    val isDefault: Boolean
        get() = kotlin.math.abs(minForce - DEFAULT_MIN_FORCE) < 0.002f &&
            kotlin.math.abs(midForce - DEFAULT_MID_FORCE) < 0.005f &&
            kotlin.math.abs(maxForce - DEFAULT_MAX_FORCE) < 0.01f

    companion object {
        const val DEFAULT_MIN_FORCE = 0.006f
        const val DEFAULT_MID_FORCE = 0.20f
        const val DEFAULT_MAX_FORCE = 0.80f

        val DEFAULT = StylusProfile()

        /** Fit an ergonomic profile from a single light-to-heavy calibration stroke's raw samples. */
        fun fitFromSamples(rawSamples: FloatArray): StylusProfile? {
            val valid = rawSamples.filter { it.isFinite() && it > 0.0005f }.sorted()
            if (valid.size < 12) return null
            val p05 = valid[(valid.size * 0.05).toInt().coerceIn(0, valid.lastIndex)]
            val p50 = valid[(valid.size * 0.50).toInt().coerceIn(0, valid.lastIndex)]
            val p95 = valid[(valid.size * 0.95).toInt().coerceIn(0, valid.lastIndex)]
            if (p95 - p05 < 0.08f) return null
            val minF = p05.coerceIn(0.002f, 0.08f)
            val maxF = p95.coerceIn(minF + 0.25f, 0.98f)
            val midF = p50.coerceIn(minF + 0.05f, maxF - 0.10f)
            return StylusProfile(minForce = minF, midForce = midF, maxForce = maxF)
        }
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

    fun calibrate(rawNormalized: Float, stylus: StylusProfile = StylusProfile.DEFAULT): Float {
        if (!rawNormalized.isFinite()) return 0.5f
        val base = if (stylus.isDefault) rawNormalized.coerceIn(0f, 1f) else stylus.normalize(rawNormalized)
        val p = base.toDouble()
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

    fun pencilTiltMultiplier(tiltRad: Float, maxMult: Float = MAX_TILT_MULT): Float {
        if (!tiltRad.isFinite() || tiltRad <= TILT_START_RAD) return 1f
        val t = ((tiltRad - TILT_START_RAD) / (TILT_FULL_RAD - TILT_START_RAD)).coerceIn(0f, 1f)
        // Linear-biased tilt response matches BOOX STROKE_STYLE_CHARCOAL's natural 30-55° widening.
        return 1f + (0.65f * t + 0.35f * t * t) * (maxMult - 1f)
    }

    fun pencilAlpha(pressure: Float, tiltRad: Float = 0f, densityScale: Float = 1f): Int {
        val p = pressure.coerceIn(0f, 1f).toDouble()
        // Calibrated for charcoal/graphite layering with BlendMode.MULTIPLY: crisp paper-tooth
        // specks on pass 1 (~175..220) that fill in pores and deepen richly across 2-3 passes.
        val base = (175.0 + 45.0 * p.pow(0.50)) * densityScale.coerceIn(0.5f, 1.25f)
        val tiltSoften = if (tiltRad > TILT_START_RAD) {
            val t = ((tiltRad - TILT_START_RAD) / (TILT_FULL_RAD - TILT_START_RAD)).coerceIn(0f, 1f)
            1.0 - 0.20 * t
        } else 1.0
        return (base * tiltSoften).toInt().coerceIn(135, 228)
    }

    const val MARKER_ALPHA = 84
    const val WHITE_MARKER_ALPHA = 150

    /** Shared fine charcoal/graphite tooth floors (bands 0..3): visible paper pores while keeping thin lines continuous. */
    val PENCIL_GRAIN_FLOORS = intArrayOf(36, 44, 54, 68)

    /** Fine paper-tooth stipple mean alphas (bands 0..3): crisp charcoal tooth on pass 1, builds up on overlap. */
    private val PENCIL_GRAIN_MEANS = floatArrayOf(0.46f, 0.56f, 0.67f, 0.77f)

    /** Mean effective shader alpha in [0..1] for a given pressure band (0..3). */
    fun expectedPencilGrainMean(band: Int): Float =
        PENCIL_GRAIN_MEANS[band.coerceIn(0, PENCIL_GRAIN_MEANS.lastIndex)]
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

    /**
     * Iterative stack-based Douglas-Peucker decimation preserving sharp corners,
     * pressure dynamics, tilt dynamics, exact endpoints, and exact timestamps.
     * Returns `this` without allocating when `size <= 2`, `posEpsWorld <= 0.0`,
     * or every sample is kept.
     */
    fun decimated(
        posEpsWorld: Double,
        pressureEps: Float = 0.025f,
        tiltEpsRad: Float = 0.06f,
        checkPressure: Boolean = true,
        checkTilt: Boolean = false,
    ): PackedSamples {
        val n = size
        if (n <= 2 || posEpsWorld <= 0.0) return this

        val posEpsSq = posEpsWorld * posEpsWorld
        val invPosEps = 1.0 / posEpsWorld
        val invPressureEps = if (pressureEps > 0f) 1.0 / pressureEps.toDouble() else 1e9
        val invTiltEps = if (tiltEpsRad > 0f) 1.0 / tiltEpsRad.toDouble() else 1e9

        val keep = BooleanArray(n)
        keep[0] = true
        keep[n - 1] = true
        var keptCount = 2

        var stack = IntArray(64)
        var sp = 0
        stack[sp++] = 0
        stack[sp++] = n - 1

        while (sp > 0) {
            val b = stack[--sp]
            val a = stack[--sp]
            if (b - a <= 1) continue

            val ax = xs[a]; val ay = ys[a]
            val bx = xs[b]; val by = ys[b]
            val vx = bx - ax; val vy = by - ay
            val lenSq = vx * vx + vy * vy
            val pa = pressures[a]; val pb = pressures[b]
            val ta = tilts[a]; val tb = tilts[b]
            val invSpan = 1.0 / (b - a).toDouble()

            var splitIdx = -1
            var maxScore = 0.0

            for (i in a + 1 until b) {
                val dx: Double
                val dy: Double
                val t: Double
                if (lenSq <= 1e-12) {
                    dx = xs[i] - ax
                    dy = ys[i] - ay
                    t = (i - a) * invSpan
                } else {
                    t = (((xs[i] - ax) * vx + (ys[i] - ay) * vy) / lenSq).coerceIn(0.0, 1.0)
                    dx = xs[i] - (ax + t * vx)
                    dy = ys[i] - (ay + t * vy)
                }

                val distSq = dx * dx + dy * dy
                val posOver = distSq > posEpsSq
                val tf = t.toFloat()
                val pErr = if (checkPressure) abs(pressures[i] - (pa + (pb - pa) * tf)) else 0f
                val tErr = if (checkTilt) abs(tilts[i] - (ta + (tb - ta) * tf)) else 0f
                val pOver = checkPressure && pErr > pressureEps
                val tOver = checkTilt && tErr > tiltEpsRad

                if (posOver || pOver || tOver) {
                    var score = if (posOver) sqrt(distSq) * invPosEps else 0.0
                    if (pOver) {
                        val ps = pErr * invPressureEps
                        if (ps > score) score = ps
                    }
                    if (tOver) {
                        val ts = tErr * invTiltEps
                        if (ts > score) score = ts
                    }
                    if (score > maxScore) {
                        maxScore = score
                        splitIdx = i
                    }
                }
            }

            if (splitIdx != -1) {
                keep[splitIdx] = true
                keptCount++
                if (sp + 4 > stack.size) {
                    stack = stack.copyOf(stack.size * 2)
                }
                if (splitIdx - a > 1) {
                    stack[sp++] = a
                    stack[sp++] = splitIdx
                }
                if (b - splitIdx > 1) {
                    stack[sp++] = splitIdx
                    stack[sp++] = b
                }
            }
        }

        if (keptCount == n) return this

        val nxs = DoubleArray(keptCount)
        val nys = DoubleArray(keptCount)
        val nts = LongArray(keptCount)
        val nps = FloatArray(keptCount)
        val ntilts = FloatArray(keptCount)
        var dst = 0
        for (i in 0 until n) {
            if (keep[i]) {
                nxs[dst] = xs[i]
                nys[dst] = ys[i]
                nts[dst] = times[i]
                nps[dst] = pressures[i]
                ntilts[dst] = tilts[i]
                dst++
            }
        }
        return PackedSamples(nxs, nys, nts, nps, ntilts)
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
