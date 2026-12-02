package org.sketchfield.core.canvas

/** The view's top left in world units and its scale in view pixels per world unit. Not document state. */
class Viewport(left: Double = 0.0, top: Double = 0.0) {
    init { require(left.isFinite() && top.isFinite()) }
    private var left = left
    private var top = top
    var scale = 1.0
        private set

    fun worldLength(pixels: Double) = pixels / scale
    fun worldX(px: Double) = left + worldLength(px)
    fun worldY(py: Double) = top + worldLength(py)

    fun viewLength(units: Double) = (units * scale).toFloat()
    fun viewX(x: Double) = viewLength(x - left)
    fun viewY(y: Double) = viewLength(y - top)

    internal fun navigate(oldX: Double, oldY: Double, newX: Double, newY: Double, ratio: Double): Boolean {
        val nextScale = (scale * ratio).coerceIn(0.125, 16.0)
        if (nextScale == scale && oldX == newX && oldY == newY) return false
        // Read the anchor with the old transform. Place it using the scale we can actually display.
        val nextLeft = worldX(oldX) - newX / nextScale
        val nextTop = worldY(oldY) - newY / nextScale
        if (!nextLeft.isFinite() || !nextTop.isFinite() || !nextScale.isFinite()) return false
        left = nextLeft
        top = nextTop
        scale = nextScale
        return true
    }
}
