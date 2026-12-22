package org.sketchfield.core.canvas

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Real-world architectural & drafting unit calibration relative to [PaperGrid.BASE_SPACING].
 * Used by the Line/Shape readout badge and Straightedge Ruler without altering stored world coordinates.
 */
enum class CanvasScale(
    val wire: Int,
    val unitsPerGrid: Double,
    val symbol: String,
    val label: String,
) {
    PIXELS(0, PaperGrid.BASE_SPACING, "px", "Pixels (px)"),
    MILLIMETERS(1, 10.0, "mm", "Millimeters (1 sq = 10 mm)"),
    CENTIMETERS(2, 1.0, "cm", "Centimeters (1 sq = 1 cm)"),
    INCHES(3, 0.5, "in", "Inches (1 sq = 0.5 in)"),
    FEET(4, 1.0, "ft", "Feet (1 sq = 1 ft)"),
    METERS(5, 0.5, "m", "Meters (1 sq = 0.5 m)");

    fun convert(worldLength: Double): Double {
        if (!worldLength.isFinite()) return 0.0
        return (worldLength / PaperGrid.BASE_SPACING) * unitsPerGrid
    }

    fun formatDistance(worldLength: Double): String {
        val v = convert(worldLength)
        return when (this) {
            PIXELS, MILLIMETERS -> "${v.roundToInt()} $symbol"
            CENTIMETERS, INCHES, FEET, METERS -> String.format(Locale.ROOT, "%.1f %s", v, symbol)
        }
    }

    companion object {
        fun decode(wire: Int): CanvasScale = entries.firstOrNull { it.wire == wire } ?: PIXELS
    }
}
