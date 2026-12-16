package org.sketchfield.core.canvas

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.sin

/** Pure-Kotlin world-space grid snapping aligned with CanvasGrid rendering rules. */
object GridSnap {
    data class Point(val x: Double, val y: Double)

    /** Snap a world coordinate to the nearest visible guide vertex/line for [grid] at [scale]. */
    fun snap(x: Double, y: Double, grid: PaperGrid, scale: Double): Point {
        if (!x.isFinite() || !y.isFinite()) return Point(x, y)
        val step = PaperGrid.effectiveSpacing(scale)
        return when (grid) {
            PaperGrid.NONE -> Point(x, y)
            PaperGrid.DOTS, PaperGrid.SQUARE -> Point(
                round(x / step) * step,
                round(y / step) * step,
            )
            PaperGrid.LINED -> Point(x, round(y / step) * step)
            PaperGrid.ISOMETRIC -> snapIsometric(x, y, step)
        }
    }

    /**
     * Snap to the nearest triangular lattice vertex matching CanvasGrid.drawIsometric:
     * horizontal rows at y = row * h (h = step * sqrt(3)/2), with even rows at x = col * step
     * and odd rows staggered by 0.5 * step.
     */
    private fun snapIsometric(x: Double, y: Double, step: Double): Point {
        val h = step * PaperGrid.SQRT3 * 0.5
        val r0 = floor(y / h).toLong()
        var bestX = x
        var bestY = y
        var bestDistSq = Double.POSITIVE_INFINITY
        for (row in r0..(r0 + 1L)) {
            val cy = row * h
            val halfOffset = if ((row and 1L) != 0L) step * 0.5 else 0.0
            val cx = round((x - halfOffset) / step) * step + halfOffset
            val dx = cx - x
            val dy = cy - y
            val d2 = dx * dx + dy * dy
            if (d2 < bestDistSq) {
                bestDistSq = d2
                bestX = cx
                bestY = cy
            }
        }
        return Point(bestX, bestY)
    }

    /**
     * Snap a line segment endpoint to clean angular increments:
     * 30° increments on ISOMETRIC grids (matching 0°/30°/60°/90° isometric axes),
     * 45° increments on all other grids.
     */
    fun snapLineEndpoint(x0: Double, y0: Double, x1: Double, y1: Double, grid: PaperGrid): Point {
        val dx = x1 - x0
        val dy = y1 - y0
        val len = hypot(dx, dy)
        if (len < 1e-6) return Point(x1, y1)
        val stepRad = if (grid == PaperGrid.ISOMETRIC) PI / 6.0 else PI / 4.0
        val snappedAngle = round(atan2(dy, dx) / stepRad) * stepRad
        return Point(x0 + cos(snappedAngle) * len, y0 + sin(snappedAngle) * len)
    }
}
