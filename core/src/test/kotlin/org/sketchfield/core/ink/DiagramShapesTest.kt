package org.sketchfield.core.ink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagramShapesTest {
    private val a = StrokeSample(0.0, 0.0, 100L, 0.6f)
    private val b = StrokeSample(200.0, 100.0, 200L, 0.8f)

    @Test
    fun generatesClosedContoursForAllBoxAndEllipseShapes() {
        for (kind in listOf(ShapeKind.RECTANGLE, ShapeKind.ROUNDED_RECT, ShapeKind.ELLIPSE, ShapeKind.DIAMOND)) {
            val pts = DiagramShapes.generate(kind, a, b)
            assertTrue("Expected contour points for $kind", pts.size >= 16)
            assertEquals("Start and end should close for $kind", pts.first().x, pts.last().x, 1e-6)
            assertEquals("Start and end should close for $kind", pts.first().y, pts.last().y, 1e-6)
            assertTrue(pts.all { it.x in -1e-6..200.000001 && it.y in -1e-6..100.000001 })
        }
    }

    @Test
    fun generatesArrowWithHeadWingsAnchoredAtEnd() {
        val pts = DiagramShapes.generate(ShapeKind.ARROW, a, StrokeSample(200.0, 0.0, 200L, 0.7f))
        assertTrue(pts.size >= 16)
        assertEquals(0.0, pts.first().x, 1e-6)
        assertEquals(0.0, pts.first().y, 1e-6)
        assertTrue(pts.any { it.y > 5.0 } && pts.any { it.y < -5.0 })
    }

    @Test
    fun applyDashProducesContourBreaksForDashedAndDottedPatterns() {
        val line = DiagramShapes.generate(ShapeKind.LINE, StrokeSample(0.0, 0.0, 0L, 0.5f), StrokeSample(120.0, 0.0, 100L, 0.5f))
        val solid = DiagramShapes.applyDash(line, DashPattern.SOLID, dashLenWorld = 12.0)
        assertTrue(solid.breaks.isEmpty())
        assertEquals(line, solid.samples)

        val dashed = DiagramShapes.applyDash(line, DashPattern.DASHED, dashLenWorld = 12.0)
        assertTrue("Expected multiple dash segments with breaks", dashed.breaks.size >= 4)
        assertTrue(dashed.samples.size >= dashed.breaks.size * 2)

        val dotted = DiagramShapes.applyDash(line, DashPattern.DOTTED, dashLenWorld = 12.0)
        assertTrue("Expected evenly spaced dots with breaks", dotted.breaks.size >= 8)
        assertEquals(dotted.samples.size - 1, dotted.breaks.size)
    }
}
