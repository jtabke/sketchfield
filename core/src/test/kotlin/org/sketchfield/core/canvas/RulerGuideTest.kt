package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class RulerGuideTest {
    @Test
    fun hitTestDetectsBodyAndRespectsRotation() {
        val ruler = RulerGuide(visible = true, cx = 200.0, cy = 300.0, angleRad = 0.0, halfWidthPx = 40.0, halfLengthPx = 500.0)
        assertTrue(ruler.hitTestBody(200.0, 300.0))
        assertTrue(ruler.hitTestBody(450.0, 330.0))
        assertFalse(ruler.hitTestBody(200.0, 420.0))

        // Rotate 90 degrees: ruler now runs vertically through x=200
        ruler.angleRad = PI / 2.0
        assertTrue(ruler.hitTestBody(220.0, 500.0))
        assertFalse(ruler.hitTestBody(350.0, 300.0))
    }

    @Test
    fun stylusProjectsOntoTopAndBottomEdgesAndStaysLocked() {
        val ruler = RulerGuide(visible = true, cx = 500.0, cy = 500.0, angleRad = 0.0, halfWidthPx = 40.0)
        // Near top edge (y = 460)
        val down = ruler.projectStylus(600.0, 445.0, lockedEdge = 0)
        assertNotNull(down)
        assertEquals(-1, down!!.edgeSign)
        assertEquals(600.0, down.x, 1e-6)
        assertEquals(460.0, down.y, 1e-6)

        // Subsequent MOVE drifts vertically away, stays locked on top edge
        val move = ruler.projectStylus(720.0, 300.0, lockedEdge = down.edgeSign)
        assertNotNull(move)
        assertEquals(720.0, move!!.x, 1e-6)
        assertEquals(460.0, move.y, 1e-6)

        // Far away initial contact does not lock
        assertNull(ruler.projectStylus(600.0, 700.0, lockedEdge = 0))
    }

    @Test
    fun twoFingerTransformRotatesAndMagneticallySnaps() {
        val ruler = RulerGuide(visible = true, cx = 100.0, cy = 100.0, angleRad = 0.0)
        // Rotate by ~29.2 degrees (within 2.8° magnetic snap of 30°)
        val rad = Math.toRadians(29.2)
        ruler.transformTwoFinger(
            oldX1 = 0.0, oldY1 = 100.0, oldX2 = 200.0, oldY2 = 100.0,
            newX1 = 100.0 - 100.0 * kotlin.math.cos(rad),
            newY1 = 100.0 - 100.0 * kotlin.math.sin(rad),
            newX2 = 100.0 + 100.0 * kotlin.math.cos(rad),
            newY2 = 100.0 + 100.0 * kotlin.math.sin(rad),
            magneticSnap = true,
        )
        assertEquals(30.0, ruler.displayDegrees(), 1e-6)
    }

    @Test
    fun hitTestCloseRespectsPositionAndRotation() {
        val ruler = RulerGuide(visible = true, cx = 300.0, cy = 400.0, angleRad = 0.0)
        assertTrue(ruler.hitTestClose(300.0 + RulerGuide.CLOSE_BTN_OFFSET_X, 400.0))
        assertFalse(ruler.hitTestClose(300.0, 400.0))
        assertFalse(ruler.hitTestClose(300.0 - RulerGuide.CLOSE_BTN_OFFSET_X, 400.0))

        // Rotate 90° clockwise: local +X maps to screen +Y.
        ruler.angleRad = PI / 2.0
        assertTrue(ruler.hitTestClose(300.0, 400.0 + RulerGuide.CLOSE_BTN_OFFSET_X))
        assertFalse(ruler.hitTestClose(300.0 + RulerGuide.CLOSE_BTN_OFFSET_X, 400.0))

        ruler.visible = false
        assertFalse(ruler.hitTestClose(300.0, 400.0 + RulerGuide.CLOSE_BTN_OFFSET_X))
    }
}
