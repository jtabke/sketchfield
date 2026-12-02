package org.sketchfield.core.canvas

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.StrokeSample

class OverviewTest {
    private val view = Viewport(257.25, -112.75)
    private val doc = StrokeDocument()
    private fun point(x: Double, y: Double) = StrokeSample(x, y, 0, 1f)
    // Asymmetric padding: the writable 400 × 300 area has center (219, 181), margin 15.
    private fun fit() = view.fitInk(doc.inkBounds(), 19, 31, 419, 331)
    private fun screen(x: Double, y: Double, px: Float, py: Float) {
        assertEquals(px, view.viewX(x), 0.001f)
        assertEquals(py, view.viewY(y), 0.001f)
    }

    @Test fun emptyOrUnusableLayoutLeavesTheExistingCameraAlone() {
        view.navigate(12.0, 10.0, 17.0, 3.0, 2.0)
        val left = view.worldX(0.0)
        val top = view.worldY(0.0)
        assertNull(doc.inkBounds())
        assertFalse(fit())
        doc.addStroke(listOf(point(-32.0, 0.0)))
        assertFalse(view.fitInk(doc.inkBounds(), 20, 30, 20, 300))
        assertFalse(view.fitInk(doc.inkBounds(), 20, 30, 400, 29))
        assertEquals(2.0, view.scale, 0.0)
        screen(left, top, 0f, 0f)
    }

    @Test fun dotUsesPaintedDiameterEvenWhenItsCenterlineIsAPoint() {
        doc.addStroke(listOf(point(-1e9, 1e9)))
        assertTrue(fit())
        assertEquals(16.0, view.scale, 0.0)
        screen(-1e9, 1e9, 219f, 181f)
        assertTrue(view.fitInk(doc.inkBounds(), 0, 0, 50, 40))
        // 40 px tall minus 2 px on each edge; the 6-unit dot, not its zero sample span, determines zoom.
        assertEquals(6.0, view.scale, 0.0)
        screen(-1e9 - 3, 1e9 - 3, 7f, 2f)
        screen(-1e9 + 3, 1e9 + 3, 43f, 38f)
        assertTrue(view.fitInk(InkBounds(4.0, 8.0, 4.0, 8.0), 3, 7, 203, 307))
        assertEquals(16.0, view.scale, 0.0)
        screen(4.0, 8.0, 103f, 157f)
    }

    @Test fun fitsBothThickCapsAndCentersSubpixelWorldBoundsAtEitherFarOrigin() {
        for (origin in listOf(-1e9, 1e9)) {
            val x = origin + 0.125
            val y = -origin - 0.375
            doc.addStroke(listOf(point(x, y), point(x + 250, y + 24)))
            assertTrue(fit())
            val scale = 370.0 / 256 // Available width / (centerline extent + two round caps).
            assertEquals(scale, view.scale, 0.0)
            screen(x - 3, y - 3, 34f, (181 - 15 * scale).toFloat())
            screen(x + 253, y + 27, 404f, (181 + 15 * scale).toFloat())
            screen(x + 125, y + 12, 219f, 181f)
            assertFalse(fit()) // Repeated Overview does not walk the camera or request another frame.
            doc.undo()
        }
    }

    @Test fun fitsOnlyTheCurrentPainterOrderListIncludingEditsOutsideTheViewport() {
        val a = doc.addStroke(listOf(point(0.0, 20.0)))
        val b = doc.addStroke(listOf(point(8.0, 170.0)))
        val outlier = doc.addStroke(listOf(point(-2_000.0, 10.0)))
        val erase = StrokeEraser(doc, 8.0)
        erase.moveTo(-2_000.0, 10.0)
        assertTrue(erase.commit())
        fun fittedPair() {
            val rev = doc.revision
            fit()
            assertEquals(270.0 / 156, view.scale, 0.0) // Height, not width, limits these two dots.
            screen(4.0, 95.0, 219f, 181f)
            assertEquals(listOf(a, b), (0 until doc.strokeCount).map { doc[it] })
            assertEquals(rev, doc.revision)
        }
        fittedPair()
        doc.undo() // Undo erase; fit the outlier too, not just the strokes in the last view.
        assertTrue(fit())
        assertEquals(370.0 / 2014, view.scale, 0.0)
        assertTrue(doc.canRedo)
        doc.redo()
        fittedPair()
        doc.undo()
        doc.undo() // The outlier add is now undone, not erased.
        fittedPair()
        assertTrue(doc.canRedo)
        doc.redo()
        assertTrue(fit())
        assertEquals(listOf(a, b, outlier), (0 until doc.strokeCount).map { doc[it] })
    }

    @Test fun impossibleSpanCentersAtMinimumWithoutClaimingTheEndsFit() {
        doc.addStroke(listOf(point(-1e9, -123.25)))
        doc.addStroke(listOf(point(1e9 + 0.5, -123.25)))
        assertTrue(fit())
        assertEquals(0.125, view.scale, 0.0)
        screen(0.25, -123.25, 219f, 181f)
        assertTrue(view.viewX(-1e9) < 19 && view.viewX(1e9 + 0.5) > 419)
        assertFalse(fit())
    }
}
