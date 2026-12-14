package org.sketchfield.core.document

import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.InkColor

/**
 * Typed world-space text label attached to a document layer.
 * Anchor [(x, y)] is the top-left corner of the text block in world coordinates.
 */
data class DocumentText(
    val id: Long,
    val layerId: Long,
    val x: Double,
    val y: Double,
    val text: String,
    val fontSize: Float = 20f,
    val color: InkColor = InkColor.BLACK,
) {
    init {
        require(id > 0L) { "Text ID must be positive" }
        require(layerId > 0L) { "Text layer ID must be positive" }
        require(x.isFinite() && y.isFinite()) { "Text coordinates must be finite" }
        require(fontSize.isFinite() && fontSize in MIN_FONT_SIZE..MAX_FONT_SIZE) {
            "Font size must be finite and in $MIN_FONT_SIZE..$MAX_FONT_SIZE"
        }
        require(text.isNotBlank() && text.length <= MAX_LENGTH) {
            "Text must be non-blank and at most $MAX_LENGTH characters"
        }
    }

    /** Conservative world-space bounds for spatial culling, scene extent, and hit testing. */
    val inkBounds: InkBounds = computeBounds(x, y, text, fontSize)

    companion object {
        const val MIN_FONT_SIZE = 8f
        const val MAX_FONT_SIZE = 120f
        const val MAX_LENGTH = 2000
        const val MAX_TEXTS = 500
        const val LINE_HEIGHT_FACTOR = 1.3
        const val CHAR_WIDTH_FACTOR = 0.62
        private const val PADDING_FACTOR = 0.25

        private fun computeBounds(x: Double, y: Double, text: String, fontSize: Float): InkBounds {
            val lines = text.lines()
            var maxChars = 1
            for (line in lines) {
                if (line.length > maxChars) maxChars = line.length
            }
            val size = fontSize.toDouble()
            val lineHeight = size * LINE_HEIGHT_FACTOR
            val width = maxChars * size * CHAR_WIDTH_FACTOR
            val height = lines.size * lineHeight
            val pad = size * PADDING_FACTOR
            return InkBounds(x - pad, y - pad, x + width + pad, y + height + pad)
        }
    }
}
