package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.sketchfield.core.ink.InkBounds

class OffscreenCompassTest {
    @Test
    fun returnsNullWhenBlankOrVisible() {
        val camera = Viewport()
        assertNull(OffscreenCompass.directionArrow(camera, 800, 600, null))
        assertNull(OffscreenCompass.directionArrow(camera, 800, 600, InkBounds(100.0, 100.0, 200.0, 200.0)))
    }

    @Test
    fun reportsAllEightCompassSectorsAccurately() {
        assertEquals("\u2192", OffscreenCompass.arrowForDelta(100f, 0f))    // →
        assertEquals("\u2198", OffscreenCompass.arrowForDelta(100f, 100f))  // ↘
        assertEquals("\u2193", OffscreenCompass.arrowForDelta(0f, 100f))    // ↓
        assertEquals("\u2199", OffscreenCompass.arrowForDelta(-100f, 100f)) // ↙
        assertEquals("\u2190", OffscreenCompass.arrowForDelta(-100f, 0f))   // ←
        assertEquals("\u2196", OffscreenCompass.arrowForDelta(-100f, -100f))// ↖
        assertEquals("\u2191", OffscreenCompass.arrowForDelta(0f, -100f))   // ↑
        assertEquals("\u2197", OffscreenCompass.arrowForDelta(100f, -100f)) // ↗
    }

    @Test
    fun pointsBackTowardOffscreenSceneAfterPan() {
        val camera = Viewport()
        // Pan viewport far to the bottom-right so marks at (100, 100) are off-screen to the top-left.
        camera.restoreCenter(Viewport.Center(x = 2400.0, y = 2400.0, scale = 1.0), 800, 600)
        val arrow = OffscreenCompass.directionArrow(camera, 800, 600, InkBounds(50.0, 50.0, 150.0, 150.0))
        assertEquals("\u2196", arrow) // ↖
    }
}
