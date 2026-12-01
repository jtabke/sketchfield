package org.sketchfield.probe

/** World position of the top left of the View, and View pixels per world unit. */
internal class Camera(var left: Double = 0.0, var top: Double = 0.0) {
    var scale = 1.0
        private set

    fun worldX(px: Double) = left + px / scale
    fun worldY(py: Double) = top + py / scale
    fun viewX(x: Double) = ((x - left) * scale).toFloat()
    fun viewY(y: Double) = ((y - top) * scale).toFloat()

    // The world point at the old centroid must land under the new centroid,
    // including when the zoom limit is reached.
    fun navigate(oldX: Double, oldY: Double, newX: Double, newY: Double, ratio: Double) {
        val anchorX = worldX(oldX)
        val anchorY = worldY(oldY)
        scale = (scale * ratio).coerceIn(0.125, 16.0)
        left = anchorX - newX / scale
        top = anchorY - newY / scale
    }
}
