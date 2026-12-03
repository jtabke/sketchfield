package org.sketchfield.core.canvas

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI

class RotationAndTapTest {
    @Test fun rotationPreservesTheMovingMidpointAndUsesIds() {
        val camera = Viewport()
        val nav = TwoFingerNavigation(camera).apply { rotationEnabled = true; startContact() }
        nav.update(3, 20f, 30f, 9, 80f, 30f)
        assertTrue(nav.update(9, 70f, 110f, 3, 70f, -10f))
        assertEquals(PI / 2, camera.angle, 1e-10)
        assertEquals(2.0, camera.scale, 1e-10)
        assertEquals(50.0, camera.worldX(70.0, 50.0), 1e-10)
        assertEquals(30.0, camera.worldY(50.0, 70.0), 1e-10)
        assertEquals(70f, camera.viewX(50.0, 30.0), 1e-5f)
        assertEquals(50f, camera.viewY(30.0, 50.0), 1e-5f)
        val saved = camera.center(200, 300)
        val restored = Viewport()
        assertTrue(restored.restoreCenter(saved, 100, 200))
        assertEquals(saved.x, restored.center(100, 200).x, 1e-10)
        assertEquals(saved.y, restored.center(100, 200).y, 1e-10)
        assertEquals(saved.angle, restored.angle, 1e-10)
    }

    @Test fun twoCleanContactsAreRequiredAndConsumed() {
        val tap = TwoFingerDoubleTap(8f, 50f, 300)
        fun pair(time: Long, moved: Boolean = false): Boolean {
            tap.begin(time, 10f, 10f)
            tap.join(time + 20)
            tap.move(!moved)
            tap.leave(time + 50)
            return tap.end(time + 70)
        }
        assertFalse(pair(100))
        assertTrue(pair(230))
        assertFalse(pair(360))
        assertFalse(pair(490, moved = true))
        assertFalse(pair(620))
        tap.cancel()
        assertFalse(pair(750))
        assertFalse(pair(1300))
    }
}
