package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TwoFingerNavigationTest {
    private val camera = Viewport(-150.5, 341.75)
    private val fingers = TwoFingerNavigation(camera).apply { startContact() }

    private fun pair(x: Float, y: Float, span: Float) =
        fingers.update(8, x - span / 2, y, 2, x + span / 2, y)

    private fun anchor(wx: Double, wy: Double, x: Float, y: Float) {
        assertEquals(x, camera.viewX(wx), 0.0001f)
        assertEquals(y, camera.viewY(wy), 0.0001f)
    }

    @Test fun offCentreAnchorTracksCombinedTranslationAndScaleInEitherPointerOrder() {
        assertFalse(pair(70f, 45f, 20f))
        val wx = camera.worldX(70.0)
        val wy = camera.worldY(45.0)
        // Exchange indices and rotate the span from horizontal to vertical. This view never rotates.
        assertTrue(fingers.update(2, 42f, 108f, 8, 42f, 48f))
        assertEquals(3.0, camera.scale, 0.0)
        anchor(wx, wy, 42f, 78f)
        anchor(wx + 4.0, wy - 2.0, 54f, 72f)
        assertFalse(fingers.update(8, 42f, 48f, 2, 42f, 108f))
    }

    @Test fun crossingAndPushingAgainstBothZoomLimitsStillPlacesTheAnchor() {
        val wx = camera.worldX(70.0)
        val wy = camera.worldY(45.0)
        pair(70f, 45f, 4f)
        fun step(x: Float, y: Float, span: Float, scale: Double) {
            assertTrue(pair(x, y, span))
            assertEquals(scale, camera.scale, 0.0)
            anchor(wx, wy, x, y)
        }
        step(30f, 84f, 512f, 16.0)
        step(16f, 80f, 2048f, 16.0)
        step(67f, 120f, 2f, 0.125)
        step(42.5f, 19f, 1.25f, 0.125)
    }

    @Test fun subpixelWorldOffsetsSurviveRepeatedPinchAndReturnAtFarOrigins() {
        for (left in listOf(-1e9, 1e9)) {
            val view = Viewport(left, -left)
            val nav = TwoFingerNavigation(view).apply { startContact() }
            fun home() = nav.update(6, 43.25f, 21.75f, 1, 47.25f, 21.75f)
            fun away() = nav.update(1, 258.5f, 193.25f, 6, 194.5f, 193.25f)
            home()
            val wx = view.worldX(45.25)
            val wy = view.worldY(21.75)
            repeat(1024) {
                // A 43/4 zoom makes the inverse pan divide by a non-power-of-two scale.
                nav.update(6, 93f, 42.125f, 1, 136f, 42.125f)
                assertEquals(114.5f, view.viewX(wx), 0.01f)
                assertEquals(42.125f, view.viewY(wy), 0.01f)
                away()
                assertEquals(16.0, view.scale, 0.0)
                // Check the anchor AND a subpixel world offset. A global Float would collapse both.
                assertEquals(226.5f, view.viewX(wx), 0.01f)
                assertEquals(193.25f, view.viewY(wy), 0.01f)
                assertEquals(236.5f, view.viewX(wx + 0.625), 0.01f)
                assertEquals(187.25f, view.viewY(wy - 0.375), 0.01f)
                home()
                assertEquals(45.25f, view.viewX(wx), 0.01f)
                assertEquals(21.75f, view.viewY(wy), 0.01f)
            }
        }
    }

    @Test fun zeroAndTinySpansPanWithoutZoomUntilTwoResolvedSpans() {
        val wx = camera.worldX(2.0)
        val wy = camera.worldY(5.0)
        pair(2f, 5f, 80f)
        for ((i, span) in listOf(0f, 0.125f, 1f, 20f).withIndex()) {
            val x = 70f + i
            assertTrue(pair(x, 45f, span))
            assertEquals(1.0, camera.scale, 0.0)
            anchor(wx, wy, x, 45f)
        }
        pair(73f, 45f, 40f)
        assertEquals(2.0, camera.scale, 0.0)
        anchor(wx, wy, 73f, 45f)
    }

    @Test fun replacementExtraContactAndInvalidSamplesCannotBridgeTwoDifferentPairs() {
        pair(70f, 45f, 20f)
        val wx = camera.worldX(70.0)
        val wy = camera.worldY(45.0)
        assertFalse(fingers.update(8, 30f, 80f, 15, 90f, 90f))
        anchor(wx, wy, 70f, 45f)
        assertTrue(fingers.update(15, 92f, 91f, 8, 32f, 81f))
        anchor(wx, wy, 72f, 46f)

        fingers.clearPair() // A third finger joined; take the next exact pair as a new baseline.
        assertFalse(pair(200f, 300f, 70f))
        assertFalse(fingers.update(8, Float.NaN, 60f, 2, 80f, 60f))
        assertFalse(pair(60f, 70f, 10f))
        anchor(wx, wy, 72f, 46f)
        assertEquals(1.0, camera.scale, 0.0)
    }

    @Test fun cancelBlocksRestingContactsUntilAFreshDown() {
        pair(70f, 45f, 20f)
        val wx = camera.worldX(70.0)
        val wy = camera.worldY(45.0)
        fingers.cancel()
        assertFalse(pair(120f, 80f, 80f))
        fingers.clearPair()
        assertFalse(pair(270f, 115f, 40f))
        anchor(wx, wy, 70f, 45f)
        fingers.startContact()
        assertFalse(pair(30f, 20f, 80f))
        assertTrue(pair(34f, 17f, 80f))
        anchor(wx, wy, 74f, 42f)
    }
}
