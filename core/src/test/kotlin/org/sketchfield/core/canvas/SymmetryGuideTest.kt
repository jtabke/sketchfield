package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.ink.StrokeSample

class SymmetryGuideTest {
    @Test fun verticalAndHorizontalMirrorPreservesPressureAndTime() {
        val guide = SymmetryGuide(SymmetryGuide.Mode.VERTICAL, axisWorld = 100.0)
        assertTrue(guide.active)
        val input = listOf(
            StrokeSample(70.0, 20.0, 10L, 0.3f),
            StrokeSample(85.0, 45.0, 25L, 0.8f),
        )
        val vMirrored = guide.mirrorSamples(input)
        assertEquals(2, vMirrored.size)
        assertEquals(130.0, vMirrored[0].x, 1e-6)
        assertEquals(20.0, vMirrored[0].y, 1e-6)
        assertEquals(0.3f, vMirrored[0].pressure, 1e-6f)
        assertEquals(115.0, vMirrored[1].x, 1e-6)
        assertEquals(45.0, vMirrored[1].y, 1e-6)
        assertEquals(25L, vMirrored[1].timeMs)

        guide.mode = SymmetryGuide.Mode.HORIZONTAL
        guide.centerAt(50.0, 200.0)
        assertEquals(200.0, guide.axisWorld, 1e-6)
        val hMirrored = guide.mirrorSamples(input)
        assertEquals(70.0, hMirrored[0].x, 1e-6)
        assertEquals(380.0, hMirrored[0].y, 1e-6)

        guide.mode = SymmetryGuide.Mode.OFF
        assertFalse(guide.active)
        assertTrue(guide.mirrorSamples(input).isEmpty())
    }
}
