package org.sketchfield.core.document

/** Pure-Kotlin spatial layout for multi-page imports (e.g. PDF spreads) onto the infinite canvas. */
object PageLayout {
    const val DEFAULT_GAP_FRACTION = 0.08

    /**
     * Arrange [pageSizes] (pixel width to pixel height) starting from [firstBounds] for page 0.
     * Each subsequent page preserves its aspect ratio relative to the first page's world scale
     * and leaves a clean annotation gutter of [gapFraction] times the first page's primary extent.
     */
    fun arrange(
        firstBounds: ImageBounds,
        pageSizes: List<Pair<Int, Int>>,
        horizontal: Boolean,
        gapFraction: Double = DEFAULT_GAP_FRACTION,
    ): List<ImageBounds> {
        if (pageSizes.isEmpty()) return emptyList()
        require(gapFraction.isFinite() && gapFraction >= 0.0) { "Gap fraction must be non-negative" }
        val firstW = firstBounds.right - firstBounds.left
        val firstH = firstBounds.bottom - firstBounds.top
        val (p0w, p0h) = pageSizes[0]
        require(p0w > 0 && p0h > 0) { "Page dimensions must be positive" }
        val worldPerPx = firstW / p0w.toDouble()
        val gap = (if (horizontal) firstW else firstH) * gapFraction

        val out = ArrayList<ImageBounds>(pageSizes.size)
        out.add(firstBounds)
        var cursorX = firstBounds.right + gap
        var cursorY = firstBounds.bottom + gap
        for (i in 1 until pageSizes.size) {
            val (pw, ph) = pageSizes[i]
            require(pw > 0 && ph > 0) { "Page dimensions must be positive" }
            val w = pw * worldPerPx
            val h = ph * worldPerPx
            val bounds = if (horizontal) {
                val top = firstBounds.top + (firstH - h) * 0.5
                val next = ImageBounds.orNull(cursorX, top, cursorX + w, top + h) ?: break
                cursorX = next.right + gap
                next
            } else {
                val left = firstBounds.left + (firstW - w) * 0.5
                val next = ImageBounds.orNull(left, cursorY, left + w, cursorY + h) ?: break
                cursorY = next.bottom + gap
                next
            }
            out.add(bounds)
        }
        return out
    }
}
