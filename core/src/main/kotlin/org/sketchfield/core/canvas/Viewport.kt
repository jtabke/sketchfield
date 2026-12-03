package org.sketchfield.core.canvas

import org.sketchfield.core.ink.InkBounds

/** The view's top left in world units and its scale in view pixels per world unit. Not document state. */
class Viewport(left: Double = 0.0, top: Double = 0.0, initialScale: Double = 1.0) {
    init { require(left.isFinite() && top.isFinite() && initialScale in MIN_SCALE..MAX_SCALE) }
    private var left = left
    private var top = top
    var scale = initialScale
        private set

    fun worldLength(pixels: Double) = pixels / scale
    fun worldX(px: Double) = left + worldLength(px)
    fun worldY(py: Double) = top + worldLength(py)

    fun viewLength(units: Double) = (units * scale).toFloat()
    fun viewX(x: Double) = viewLength(x - left)
    fun viewY(y: Double) = viewLength(y - top)

    /**
     * Center painted bounds in the writable view-local pixel rectangle. Leave 5% of its shorter
     * side clear on every side when scale permits. At minimum zoom the outer marks may not fit.
     * Returns whether the camera moved, not a claim that every mark fits.
     */
    fun fitInk(bounds: InkBounds?, x0: Int, y0: Int, x1: Int, y1: Int): Boolean {
        if (bounds == null || x1 <= x0 || y1 <= y0) return false
        val width = x1.toDouble() - x0
        val height = y1.toDouble() - y0
        val margin = minOf(width, height) * 0.05
        // Positive space / a zero extent is +infinity: a point centers at maximum zoom.
        val nextScale = minOf((width - 2 * margin) / (bounds.right - bounds.left),
            (height - 2 * margin) / (bounds.bottom - bounds.top)).coerceIn(MIN_SCALE, MAX_SCALE)
        // Halve before adding: even a union spanning both signs of Double.MAX_VALUE has a center.
        val cx = bounds.left * 0.5 + bounds.right * 0.5
        val cy = bounds.top * 0.5 + bounds.bottom * 0.5
        return place(cx - (x0 + width * 0.5) / nextScale, cy - (y0 + height * 0.5) / nextScale, nextScale)
    }

    internal fun navigate(oldX: Double, oldY: Double, newX: Double, newY: Double, ratio: Double): Boolean {
        val nextScale = (scale * ratio).coerceIn(MIN_SCALE, MAX_SCALE)
        if (nextScale == scale && oldX == newX && oldY == newY) return false
        // Read the anchor with the old transform. Place it using the scale we can actually display.
        return place(worldX(oldX) - newX / nextScale, worldY(oldY) - newY / nextScale, nextScale)
    }

    private fun place(nextLeft: Double, nextTop: Double, nextScale: Double): Boolean {
        if (left == nextLeft && top == nextTop && scale == nextScale) return false
        if (!nextLeft.isFinite() || !nextTop.isFinite() || !nextScale.isFinite()) return false
        left = nextLeft
        top = nextTop
        scale = nextScale
        return true
    }

    private companion object {
        const val MIN_SCALE = 0.125
        const val MAX_SCALE = 16.0
    }
}
