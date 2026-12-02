package org.sketchfield.core.geometry

/**
 * Tests a straight sweep of a round eraser against a round-ended ink segment. Tangency counts.
 * Coordinates and radii must be finite and in the same world units; radii are nonnegative half
 * widths. Repeat the eraser endpoints for a tap, or the ink endpoints for a dot.
 */
fun eraserSweepHitsSegment(
    eraserX0: Double, eraserY0: Double, eraserX1: Double, eraserY1: Double, eraserRadius: Double,
    inkX0: Double, inkY0: Double, inkX1: Double, inkY1: Double, inkRadius: Double,
): Boolean {
    // A proper crossing can be far from all four endpoints.
    if (straddlesLine(eraserX0, eraserY0, eraserX1, eraserY1, inkX0, inkY0, inkX1, inkY1) &&
        straddlesLine(inkX0, inkY0, inkX1, inkY1, eraserX0, eraserY0, eraserX1, eraserY1)
    ) return true

    // Otherwise a closest pair includes an endpoint. The two radii add along that gap.
    val reach = eraserRadius + inkRadius
    val reachSquared = reach * reach
    return withinReachOfSegment(eraserX0, eraserY0, inkX0, inkY0, inkX1, inkY1, reachSquared) ||
        withinReachOfSegment(eraserX1, eraserY1, inkX0, inkY0, inkX1, inkY1, reachSquared) ||
        withinReachOfSegment(inkX0, inkY0, eraserX0, eraserY0, eraserX1, eraserY1, reachSquared) ||
        withinReachOfSegment(inkX1, inkY1, eraserX0, eraserY0, eraserX1, eraserY1, reachSquared)
}

// Are P and Q strictly on opposite sides of the line from A to B?
private fun straddlesLine(
    ax: Double, ay: Double, bx: Double, by: Double,
    px: Double, py: Double, qx: Double, qy: Double,
): Boolean {
    val dx = bx - ax
    val dy = by - ay
    val p = dx * (py - ay) - dy * (px - ax)
    val q = dx * (qy - ay) - dy * (qx - ax)
    return (p < 0.0 && q > 0.0) || (p > 0.0 && q < 0.0)
}

private fun withinReachOfSegment(
    px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double, reachSquared: Double,
): Boolean {
    val dx = bx - ax
    val dy = by - ay
    val apX = px - ax
    val apY = py - ay
    if (apX * dx + apY * dy <= 0.0) { // A is closest (also handles A == B).
        return apX * apX + apY * apY <= reachSquared
    }
    val bpX = px - bx
    val bpY = py - by
    if (bpX * dx + bpY * dy >= 0.0) {
        return bpX * bpX + bpY * bpY <= reachSquared
    }
    // Interior: perpendicular distance is |AB × AP| / |AB|. Stay in local differences so
    // rounding a projected point back to a large world coordinate cannot change the hit.
    val cross = dx * apY - dy * apX
    return cross * cross <= reachSquared * (dx * dx + dy * dy)
}
