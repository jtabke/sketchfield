package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.abs

class GridSnapTest {
    @Test
    fun noneReturnsOriginalCoordinates() {
        val p = GridSnap.snap(13.7, -29.2, PaperGrid.NONE, 1.0)
        assertEquals(13.7, p.x, 1e-9)
        assertEquals(-29.2, p.y, 1e-9)
    }

    @Test
    fun squareAndDotsSnapToEffectiveGridIntersections() {
        val step = PaperGrid.effectiveSpacing(1.0)
        val p = GridSnap.snap(step * 2.3, -step * 1.4, PaperGrid.DOTS, 1.0)
        assertEquals(step * 2.0, p.x, 1e-9)
        assertEquals(-step * 1.0, p.y, 1e-9)

        val sq = GridSnap.snap(step * 0.6, step * 0.6, PaperGrid.SQUARE, 1.0)
        assertEquals(step, sq.x, 1e-9)
        assertEquals(step, sq.y, 1e-9)
    }

    @Test
    fun linedSnapsOnlyVerticalCoordinate() {
        val step = PaperGrid.effectiveSpacing(1.0)
        val p = GridSnap.snap(123.45, step * 3.2, PaperGrid.LINED, 1.0)
        assertEquals(123.45, p.x, 1e-9)
        assertEquals(step * 3.0, p.y, 1e-9)
    }

    @Test
    fun isometricSnapsToExactStaggeredTriangularVertices() {
        val step = PaperGrid.effectiveSpacing(1.0)
        val h = step * PaperGrid.SQRT3 * 0.5
        // Near an odd row vertex (row=1, x = 0.5 * step, y = h)
        val p1 = GridSnap.snap(step * 0.45, h * 1.05, PaperGrid.ISOMETRIC, 1.0)
        assertEquals(step * 0.5, p1.x, 1e-6)
        assertEquals(h, p1.y, 1e-6)
        // Verify vertex lies on both +60° and -60° diagonal families: y +/- sqrt(3)*x = 2*k*h
        val diagStep = 2.0 * h
        val cPlus = (p1.y + PaperGrid.SQRT3 * p1.x) / diagStep
        val cMinus = (p1.y - PaperGrid.SQRT3 * p1.x) / diagStep
        assertEquals(0.0, abs(cPlus - Math.round(cPlus)), 1e-6)
        assertEquals(0.0, abs(cMinus - Math.round(cMinus)), 1e-6)

        // Near an even row vertex (row=2, x = 1.0 * step, y = 2 * h)
        val p2 = GridSnap.snap(step * 1.08, h * 1.92, PaperGrid.ISOMETRIC, 1.0)
        assertEquals(step, p2.x, 1e-6)
        assertEquals(2.0 * h, p2.y, 1e-6)
    }

    @Test
    fun isometricLineEndpointSnapsTo30DegreeIncrements() {
        // 28° should snap to 30° on ISOMETRIC
        val rad28 = Math.toRadians(28.0)
        val p = GridSnap.snapLineEndpoint(0.0, 0.0, kotlin.math.cos(rad28) * 100.0, kotlin.math.sin(rad28) * 100.0, PaperGrid.ISOMETRIC)
        val rad30 = Math.toRadians(30.0)
        assertEquals(kotlin.math.cos(rad30) * 100.0, p.x, 1e-6)
        assertEquals(kotlin.math.sin(rad30) * 100.0, p.y, 1e-6)
    }
}
