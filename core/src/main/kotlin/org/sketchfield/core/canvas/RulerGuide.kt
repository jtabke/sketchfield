package org.sketchfield.core.canvas

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin

/**
 * Pure-Kotlin interactive straightedge ruler state and projection math in view coordinates.
 * Supports 1-finger drag, 2-finger rotate+translate with magnetic angle snap, and edge-locked stylus drawing.
 */
class RulerGuide(
    var visible: Boolean = false,
    var cx: Double = 0.0,
    var cy: Double = 0.0,
    var angleRad: Double = 0.0,
    val halfWidthPx: Double = DEFAULT_HALF_WIDTH_PX,
    val halfLengthPx: Double = DEFAULT_HALF_LENGTH_PX,
) {
    data class Projected(val x: Double, val y: Double, val edgeSign: Int)

    /** Reset ruler cleanly into the center of a view with horizontal orientation. */
    fun centerIn(viewWidth: Int, viewHeight: Int) {
        if (viewWidth > 0 && viewHeight > 0) {
            cx = viewWidth * 0.5
            cy = viewHeight * 0.5
        }
        angleRad = 0.0
    }

    /** True if a touch point (px, py) lies inside the ruler body (with a small finger-friendly margin). */
    fun hitTestBody(px: Double, py: Double, marginPx: Double = 14.0): Boolean {
        if (!visible) return false
        val c = cos(angleRad); val s = sin(angleRad)
        val dx = px - cx; val dy = py - cy
        val localX = c * dx + s * dy
        val localY = -s * dx + c * dy
        return abs(localX) <= halfLengthPx + marginPx && abs(localY) <= halfWidthPx + marginPx
    }

    /** True if a touch/stylus tap lands on the on-ruler 1-tap `×` close pill next to the angle badge. */
    fun hitTestClose(px: Double, py: Double, marginPx: Double = 14.0): Boolean {
        if (!visible) return false
        val c = cos(angleRad); val s = sin(angleRad)
        val dx = px - cx; val dy = py - cy
        val localX = c * dx + s * dy
        val localY = -s * dx + c * dy
        val ddx = localX - CLOSE_BTN_OFFSET_X
        val r = CLOSE_BTN_RADIUS + marginPx
        return ddx * ddx + localY * localY <= r * r
    }

    /** Translate ruler by view-pixel delta. */
    fun translate(dx: Double, dy: Double) {
        if (!dx.isFinite() || !dy.isFinite()) return
        cx += dx
        cy += dy
    }

    /** Translate by midpoint shift and rotate by two-finger twist, with optional soft snap to 15° increments. */
    fun transformTwoFinger(
        oldX1: Double, oldY1: Double, oldX2: Double, oldY2: Double,
        newX1: Double, newY1: Double, newX2: Double, newY2: Double,
        magneticSnap: Boolean = true,
    ) {
        val oldMidX = (oldX1 + oldX2) * 0.5
        val oldMidY = (oldY1 + oldY2) * 0.5
        val newMidX = (newX1 + newX2) * 0.5
        val newMidY = (newY1 + newY2) * 0.5
        cx += newMidX - oldMidX
        cy += newMidY - oldMidY

        val oldAng = atan2(oldY2 - oldY1, oldX2 - oldX1)
        val newAng = atan2(newY2 - newY1, newX2 - newX1)
        val delta = Math.IEEEremainder(newAng - oldAng, 2.0 * PI)
        val raw = Math.IEEEremainder(angleRad + delta, 2.0 * PI)
        angleRad = if (magneticSnap) snapAngle(raw) else raw
    }

    /** Display angle in degrees normalized to (-90°, 90°] for crisp engineering readability. */
    fun displayDegrees(): Double {
        var deg = Math.toDegrees(angleRad)
        while (deg <= -90.0) deg += 180.0
        while (deg > 90.0) deg -= 180.0
        return if (abs(deg) < 0.05) 0.0 else deg
    }

    /**
     * Project a stylus contact onto either the top edge (-1) or bottom edge (+1) of the ruler.
     * Pass [lockedEdge] = 0 on ACTION_DOWN to acquire an edge if within [snapMarginPx],
     * then pass the returned [Projected.edgeSign] on subsequent ACTION_MOVE events so the line
     * stays laser-locked to that edge until pen-up.
     */
    fun projectStylus(
        px: Double,
        py: Double,
        lockedEdge: Int = 0,
        snapMarginPx: Double = DEFAULT_SNAP_MARGIN_PX,
    ): Projected? {
        if (!visible) return null
        val c = cos(angleRad); val s = sin(angleRad)
        val dx = px - cx; val dy = py - cy
        val localX = c * dx + s * dy
        val localY = -s * dx + c * dy
        val edge = when {
            lockedEdge == -1 || lockedEdge == 1 -> lockedEdge
            abs(localX) > halfLengthPx + snapMarginPx -> return null
            abs(localY - (-halfWidthPx)) <= snapMarginPx && localY <= 0.0 -> -1
            abs(localY - halfWidthPx) <= snapMarginPx && localY >= 0.0 -> 1
            else -> return null
        }
        val clampedX = localX.coerceIn(-halfLengthPx, halfLengthPx)
        val edgeY = edge * halfWidthPx
        val outX = cx + c * clampedX - s * edgeY
        val outY = cy + s * clampedX + c * edgeY
        return Projected(outX, outY, edge)
    }

    companion object {
        const val DEFAULT_HALF_WIDTH_PX = 38.0
        const val DEFAULT_HALF_LENGTH_PX = 1400.0
        const val DEFAULT_SNAP_MARGIN_PX = 46.0
        const val CLOSE_BTN_OFFSET_X = 76.0
        const val CLOSE_BTN_RADIUS = 19.0
        private val SNAP_STEP_RAD = Math.toRadians(15.0)
        private val SNAP_THRESHOLD_RAD = Math.toRadians(2.8)

        fun snapAngle(rad: Double): Double {
            val nearest = round(rad / SNAP_STEP_RAD) * SNAP_STEP_RAD
            return if (abs(rad - nearest) <= SNAP_THRESHOLD_RAD) {
                Math.IEEEremainder(nearest, 2.0 * PI)
            } else rad
        }
    }
}
