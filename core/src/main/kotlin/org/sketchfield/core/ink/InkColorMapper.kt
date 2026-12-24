package org.sketchfield.core.ink

/**
 * Perceptual color mapping from arbitrary sampled RGB pixels (canvas strokes, imported images,
 * or PDFs) onto Sketchfield's portable Kaleido 3 E Ink palette.
 */
object InkColorMapper {

    /** Return the closest [InkColor] to [rgb] (0xRRGGBB or 0xAARRGGBB) using redmean-weighted distance. */
    fun nearest(rgb: Int): InkColor {
        val r = (rgb ushr 16) and 0xFF
        val g = (rgb ushr 8) and 0xFF
        val b = rgb and 0xFF
        var best = InkColor.BLACK
        var bestDist = Long.MAX_VALUE
        for (color in InkColor.entries) {
            val cr = (color.rgb ushr 16) and 0xFF
            val cg = (color.rgb ushr 8) and 0xFF
            val cb = color.rgb and 0xFF
            val rMean = (r + cr) ushr 1
            val dr = (r - cr).toLong()
            val dg = (g - cg).toLong()
            val db = (b - cb).toLong()
            val dist = (((512 + rMean) * dr * dr) ushr 8) + 4L * dg * dg + (((767 - rMean) * db * db) ushr 8)
            if (dist < bestDist) {
                bestDist = dist
                best = color
            }
        }
        return best
    }

    /** Palette grouped cleanly by Neutrals (with White highlights), Cool, and Warm tones. */
    val neutrals: List<InkColor> = listOf(InkColor.BLACK, InkColor.GRAY, InkColor.LIGHT_GRAY, InkColor.WHITE, InkColor.BROWN)
    val cool: List<InkColor> = listOf(InkColor.BLUE, InkColor.TEAL, InkColor.GREEN, InkColor.PURPLE)
    val warm: List<InkColor> = listOf(InkColor.RED, InkColor.ORANGE, InkColor.YELLOW, InkColor.PINK)
}
