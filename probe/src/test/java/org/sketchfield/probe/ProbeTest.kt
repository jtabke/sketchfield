package org.sketchfield.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProbeTest {
    @Test fun pinchKeepsWorldAnchorAtMovingCentroidEvenAtZoomLimit() {
        val c = Camera(-200.0, 50.0)
        val x = c.worldX(52.0)
        val y = c.worldY(36.0)
        c.navigate(52.0, 36.0, 10.0, 80.0, 200.0)
        assertEquals(16.0, c.scale, 0.0)
        assertEquals(10f, c.viewX(x), 0.001f)
        assertEquals(80f, c.viewY(y), 0.001f)
    }

    @Test fun nearAndFarOriginsRetainSubpixelDifferences() {
        for (origin in listOf(-1e9, 0.0, 1e9)) {
            val c = Camera(origin, -origin)
            c.navigate(0.0, 0.0, 0.0, 0.0, 16.0)
            assertEquals(0.5f, c.viewX(c.worldX(0.5)), 0.001f)
            assertEquals(0.25f, c.viewY(c.worldY(0.25)), 0.001f)
        }
    }

    @Test fun cancellationIsNotAStrokeAndFinishingTwiceDoesNotDuplicate() {
        val ink = InkBuffer()
        val first = Sample(10.0, 20.0, 0.3f, 2L)
        ink.begin(4, first)
        ink.end(commit = false)
        assertEquals(0, ink.strokes.size)
        ink.begin(7, first)
        val last = first.copy(x = 15.0, pressure = 0.9f, timeMs = 3L)
        ink.live!!.points.add(last)
        ink.end(commit = true)
        ink.end(commit = true)
        assertNull(ink.live)
        assertEquals(listOf(first, last), ink.strokes.single())
    }
}
