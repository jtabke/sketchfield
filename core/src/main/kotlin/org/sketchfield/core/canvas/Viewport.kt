package org.sketchfield.core.canvas

import org.sketchfield.core.ink.InkBounds
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** The view's top left in world units and its scale in view pixels per world unit. Not document state. */
class Viewport(left: Double = 0.0, top: Double = 0.0, initialScale: Double = 1.0, initialAngle: Double = 0.0) {
    init { require(valid(left, top, initialScale) && initialAngle in -PI..PI) }
    var angle = initialAngle
        private set
    private var cosine = cos(angle)
    private var sine = sin(angle)
    var left = left
        private set
    var top = top
        private set
    var scale = initialScale
        private set

    fun worldLength(pixels: Double) = pixels / scale
    fun worldX(px: Double, py: Double = 0.0) =
        if (angle == 0.0) left + px / scale else left + worldLength(cosine * px + sine * py)
    fun worldY(py: Double, px: Double = 0.0) =
        if (angle == 0.0) top + py / scale else top + worldLength(cosine * py - sine * px)

    fun viewLength(units: Double) = (units * scale).toFloat()
    fun viewX(x: Double, y: Double = top) =
        if (angle == 0.0) ((x - left) * scale).toFloat() else viewLength(cosine * (x - left) - sine * (y - top))
    fun viewY(y: Double, x: Double = left) =
        if (angle == 0.0) ((y - top) * scale).toFloat() else viewLength(cosine * (y - top) + sine * (x - left))

    fun worldBounds(l: Double, t: Double, r: Double, b: Double): InkBounds {
        if (angle == 0.0) {
            val inv = 1.0 / scale
            return InkBounds(left + l * inv, top + t * inv, left + r * inv, top + b * inv)
        }
        val x0 = worldX(l, t); val x1 = worldX(l, b); val x2 = worldX(r, t); val x3 = worldX(r, b)
        val y0 = worldY(t, l); val y1 = worldY(t, r); val y2 = worldY(b, l); val y3 = worldY(b, r)
        return InkBounds(
            minOf(minOf(x0, x1), minOf(x2, x3)),
            minOf(minOf(y0, y1), minOf(y2, y3)),
            maxOf(maxOf(x0, x1), maxOf(x2, x3)),
            maxOf(maxOf(y0, y1), maxOf(y2, y3)),
        )
    }

    /** Project world bounds into view-pixel [left, top, right, bottom] without allocating arrays. */
    fun projectBounds(bounds: InkBounds, out: FloatArray) =
        projectBounds(bounds.left, bounds.top, bounds.right, bounds.bottom, out)

    fun projectBounds(l: Double, t: Double, r: Double, b: Double, out: FloatArray) {
        if (angle == 0.0) {
            out[0] = ((l - left) * scale).toFloat()
            out[1] = ((t - top) * scale).toFloat()
            out[2] = ((r - left) * scale).toFloat()
            out[3] = ((b - top) * scale).toFloat()
            return
        }
        val x0 = viewX(l, t); val x1 = viewX(l, b); val x2 = viewX(r, t); val x3 = viewX(r, b)
        val y0 = viewY(t, l); val y1 = viewY(t, r); val y2 = viewY(b, l); val y3 = viewY(b, r)
        out[0] = minOf(minOf(x0, x1), minOf(x2, x3))
        out[1] = minOf(minOf(y0, y1), minOf(y2, y3))
        out[2] = maxOf(maxOf(x0, x1), maxOf(x2, x3))
        out[3] = maxOf(maxOf(y0, y1), maxOf(y2, y3))
    }

    /** The world point at the center of a sheet, independent of the sheet's pixel size. */
    data class Center(val x: Double, val y: Double, val scale: Double, val angle: Double = 0.0)

    fun center(width: Int, height: Int) =
        Center(worldX(width * 0.5, height * 0.5), worldY(height * 0.5, width * 0.5), scale, angle)

    /** Apply a center to the current sheet, or leave the camera alone if the view is unusable. */
    fun restoreCenter(center: Center, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val worldWidth = width / center.scale
        val worldHeight = height / center.scale
        val c = cos(center.angle)
        val s = sin(center.angle)
        val nextLeft = center.x - (c * worldWidth + s * worldHeight) * 0.5
        val nextTop = center.y - (c * worldHeight - s * worldWidth) * 0.5
        val right = nextLeft + worldWidth
        val bottom = nextTop + worldHeight
        if (!right.isFinite() || right <= nextLeft || !bottom.isFinite() || bottom <= nextTop) return false
        return place(nextLeft, nextTop, center.scale, center.angle)
    }

    /** Snap angle to a nearby cardinal multiple of 90°, keeping the current viewport center fixed. */
    fun snapAngle(width: Int, height: Int, thresholdRad: Double = Math.toRadians(4.0)): Boolean {
        if (width <= 0 || height <= 0 || !thresholdRad.isFinite() || thresholdRad <= 0.0) return false
        var nearest = Double.NaN
        var bestDist = Double.POSITIVE_INFINITY
        for (c in CARDINAL_ANGLES) {
            val d = abs(angle - c)
            if (d < bestDist) {
                bestDist = d
                nearest = c
            }
        }
        if (bestDist > thresholdRad) return false
        val target = if (nearest == -PI) PI else nearest
        if (angle == target) return false
        return restoreCenter(center(width, height).copy(angle = target), width, height)
    }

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

    internal fun navigate(oldX: Double, oldY: Double, newX: Double, newY: Double, ratio: Double, twist: Double = 0.0): Boolean {
        val nextScale = (scale * ratio).coerceIn(MIN_SCALE, MAX_SCALE)
        if (nextScale == scale && twist == 0.0 && oldX == newX && oldY == newY) return false
        val nextAngle = Math.IEEEremainder(angle + twist, 2 * PI)
        val c = cos(nextAngle)
        val s = sin(nextAngle)
        return place(worldX(oldX, oldY) - (c * newX + s * newY) / nextScale,
            worldY(oldY, oldX) - (c * newY - s * newX) / nextScale, nextScale, nextAngle)
    }

    private fun place(nextLeft: Double, nextTop: Double, nextScale: Double, nextAngle: Double = 0.0): Boolean {
        if (left == nextLeft && top == nextTop && scale == nextScale && angle == nextAngle) return false
        if (!valid(nextLeft, nextTop, nextScale) || nextAngle !in -PI..PI) return false
        left = nextLeft
        top = nextTop
        scale = nextScale
        angle = nextAngle
        cosine = cos(angle)
        sine = sin(angle)
        return true
    }

    private companion object {
        const val MIN_SCALE = 0.125
        const val MAX_SCALE = 16.0
        val CARDINAL_ANGLES = doubleArrayOf(0.0, PI / 2, -PI / 2, PI, -PI)

        fun valid(left: Double, top: Double, scale: Double) =
            left.isFinite() && top.isFinite() && scale in MIN_SCALE..MAX_SCALE
    }
}
