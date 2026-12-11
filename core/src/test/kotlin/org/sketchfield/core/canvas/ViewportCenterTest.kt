package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewportCenterTest {
    @Test fun centersTheSameWorldPointOnTheActualSheetAtTheSavedScale() {
        for (scale in listOf(0.125, 1.75, 16.0)) {
            val old = Viewport(-1e9 + 0.125, 1e9 - 0.375, scale)
            val center = old.center(721, 1019)
            val restored = Viewport()
            assertTrue(restored.restoreCenter(center, 721, 1019))
            assertEquals(old.worldX(0.0), restored.worldX(0.0), 2e-7)
            assertEquals(old.worldY(0.0), restored.worldY(0.0), 2e-7)
            assertTrue(restored.restoreCenter(center, 480, 633))
            assertEquals(240f, restored.viewX(center.x), 0.001f)
            assertEquals(316.5f, restored.viewY(center.y), 0.001f)
            assertEquals(scale, restored.scale, 0.0)
        }
    }

    @Test fun unusableViewDoesNotChangeTheCamera() {
        val camera = Viewport()
        val valid = Viewport.Center(-250.0, 625.0, 2.0)
        val invalid = listOf(
            valid.copy(x = Double.NaN), valid.copy(y = Double.POSITIVE_INFINITY),
            valid.copy(x = Double.MAX_VALUE), valid.copy(scale = Double.NaN),
            valid.copy(scale = 0.0), valid.copy(scale = 0.124), valid.copy(scale = 16.001),
        )
        for (view in invalid) assertFalse(camera.restoreCenter(view, 720, 1019))
        assertFalse(camera.restoreCenter(valid, 0, 1019))
        assertFalse(camera.restoreCenter(valid, 720, 0))
        assertEquals(1.0, camera.scale, 0.0)
        assertEquals(0.0, camera.worldX(0.0), 0.0)
        assertEquals(0.0, camera.worldY(0.0), 0.0)
    }

    @Test fun projectBoundsAndWorldBoundsMatchUnrotatedAndRotatedCameras() {
        val out = FloatArray(4)
        val unrotated = Viewport(10.0, 20.0, 2.0, 0.0)
        val b = org.sketchfield.core.ink.BasicPen.bounds(
            listOf(org.sketchfield.core.ink.StrokeSample(20.0, 30.0, 0, 0.5f),
                org.sketchfield.core.ink.StrokeSample(40.0, 50.0, 1, 0.5f)),
        )
        unrotated.projectBounds(b, out)
        assertEquals(unrotated.viewX(b.left, b.top), out[0], 0f)
        assertEquals(unrotated.viewY(b.top, b.left), out[1], 0f)
        assertEquals(unrotated.viewX(b.right, b.bottom), out[2], 0f)
        assertEquals(unrotated.viewY(b.bottom, b.right), out[3], 0f)

        val rotated = Viewport(10.0, 20.0, 2.0, Math.PI / 4)
        rotated.projectBounds(b, out)
        val xs = floatArrayOf(rotated.viewX(b.left, b.top), rotated.viewX(b.left, b.bottom),
            rotated.viewX(b.right, b.top), rotated.viewX(b.right, b.bottom))
        val ys = floatArrayOf(rotated.viewY(b.top, b.left), rotated.viewY(b.top, b.right),
            rotated.viewY(b.bottom, b.left), rotated.viewY(b.bottom, b.right))
        assertEquals(xs.min(), out[0], 1e-4f)
        assertEquals(ys.min(), out[1], 1e-4f)
        assertEquals(xs.max(), out[2], 1e-4f)
        assertEquals(ys.max(), out[3], 1e-4f)
    }
}
