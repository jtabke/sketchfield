package org.sketchfield.core.canvas

/**
 * Per-sketch paper surface tone (stored as a 1-byte optional local sidecar).
 * Dark Slate automatically renders pure black ink as crisp light chalk on screen.
 */
enum class PaperTone(
    val wire: Int,
    val backgroundArgb: Int,
    val gridLineArgb: Int,
    val gridDotArgb: Int,
    val invertBlackInk: Boolean,
) {
    WHITE(0, 0xFFFFFFFF.toInt(), 0xFFB8B8B8.toInt(), 0xFF8C8C8C.toInt(), false),
    WARM_CREAM(1, 0xFFF8F3E6.toInt(), 0xFFC7BEA7.toInt(), 0xFF9A907A.toInt(), false),
    COOL_GRAY(2, 0xFFEEF1F4.toInt(), 0xFFB3BCC4.toInt(), 0xFF848F99.toInt(), false),
    DARK_SLATE(3, 0xFF181A1B.toInt(), 0xFF3A3E42.toInt(), 0xFF5A6066.toInt(), true);

    companion object {
        fun decode(wire: Int): PaperTone = entries.firstOrNull { it.wire == wire } ?: WHITE
    }
}
