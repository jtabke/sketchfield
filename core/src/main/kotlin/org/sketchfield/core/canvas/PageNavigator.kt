package org.sketchfield.core.canvas

import org.sketchfield.core.document.StrokeDocument
import kotlin.math.abs

/**
 * Pure-Kotlin helper that identifies ordered page jump targets for the floating Page Jump Bar.
 * Prefers explicit [PageFrame]s when >= 2 exist, and falls back to multi-page PDF layers
 * (>= 2 images on visible layers named "PDF...").
 */
object PageNavigator {
    data class Target(
        val label: String,
        val left: Double,
        val top: Double,
        val right: Double,
        val bottom: Double,
    ) {
        val centerX: Double get() = (left + right) * 0.5
        val centerY: Double get() = (top + bottom) * 0.5
        fun contains(x: Double, y: Double): Boolean = x in left..right && y in top..bottom
    }

    fun targets(pageFrames: List<PageFrame>, doc: StrokeDocument?): List<Target> {
        if (pageFrames.size >= 2) {
            return pageFrames.map { f ->
                Target(f.title, f.left, f.top, f.right, f.bottom)
            }
        }
        if (doc == null || !doc.hasImages) return emptyList()
        val pdfLayerIds = doc.layers
            .filter { it.visible && it.name.trim().startsWith("PDF", ignoreCase = true) }
            .mapTo(HashSet()) { it.id }
        if (pdfLayerIds.isEmpty()) return emptyList()
        val pdfImages = doc.images.filter { it.layerId in pdfLayerIds }
        if (pdfImages.size < 2) return emptyList()

        val minCx = pdfImages.minOf { (it.bounds.left + it.bounds.right) * 0.5 }
        val maxCx = pdfImages.maxOf { (it.bounds.left + it.bounds.right) * 0.5 }
        val minCy = pdfImages.minOf { (it.bounds.top + it.bounds.bottom) * 0.5 }
        val maxCy = pdfImages.maxOf { (it.bounds.top + it.bounds.bottom) * 0.5 }
        val horizontalLayout = (maxCx - minCx) > (maxCy - minCy) * 1.1

        val ordered = if (horizontalLayout) {
            pdfImages.sortedWith(compareBy<org.sketchfield.core.document.DocumentImage> { it.bounds.left }.thenBy { it.bounds.top })
        } else {
            pdfImages.sortedWith(compareBy<org.sketchfield.core.document.DocumentImage> { it.bounds.top }.thenBy { it.bounds.left })
        }
        return ordered.mapIndexed { idx, img ->
            val b = img.bounds
            Target("Page ${idx + 1}", b.left, b.top, b.right, b.bottom)
        }
    }

    /** Return 0-based index of the active target for a viewport center, or 0 if empty. */
    fun currentIndex(targets: List<Target>, centerX: Double, centerY: Double): Int {
        if (targets.isEmpty()) return 0
        val inside = targets.indexOfFirst { it.contains(centerX, centerY) }
        if (inside >= 0) return inside
        var bestIdx = 0
        var bestDist = Double.POSITIVE_INFINITY
        for (i in targets.indices) {
            val t = targets[i]
            val dx = centerX - t.centerX
            val dy = centerY - t.centerY
            val dist = dx * dx + dy * dy
            if (dist < bestDist) {
                bestDist = dist
                bestIdx = i
            }
        }
        return bestIdx
    }

    /** Compute next/prev wrapped or clamped index (clamped at ends for predictable paging). */
    fun stepIndex(current: Int, delta: Int, count: Int): Int {
        if (count <= 0) return 0
        return (current + delta).coerceIn(0, count - 1)
    }
}
