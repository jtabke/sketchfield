package org.sketchfield.core.geometry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

class LassoSelectionTest {
    private fun p(x: Double, y: Double) = StrokeSample(x, y, 0, 0.5f)

    @Test fun polygonEnclosureHandlesConcaveAndFarOrigins() {
        for (origin in listOf(0.0, -1e9, 1e9)) {
            // U-shaped concave polygon.
            val poly = listOf(
                p(origin + 0.0, origin + 0.0),
                p(origin + 100.0, origin + 0.0),
                p(origin + 100.0, origin + 100.0),
                p(origin + 70.0, origin + 100.0),
                p(origin + 70.0, origin + 30.0),
                p(origin + 30.0, origin + 30.0),
                p(origin + 30.0, origin + 100.0),
                p(origin + 0.0, origin + 100.0),
            )
            assertTrue(LassoSelection.pointInPolygon(origin + 15.0, origin + 50.0, poly))
            assertTrue(LassoSelection.pointInPolygon(origin + 85.0, origin + 50.0, poly))
            assertFalse(LassoSelection.pointInPolygon(origin + 50.0, origin + 60.0, poly)) // Inside the U notch.
            assertFalse(LassoSelection.pointInPolygon(origin - 10.0, origin + 50.0, poly))
        }
    }

    @Test fun selectMoveScaleRestyleDuplicateDeleteAndUndo() {
        val doc = StrokeDocument()
        val a = doc.addStroke(listOf(p(10.0, 10.0), p(20.0, 20.0)), PenSize.MEDIUM, color = InkColor.BLACK)
        val b = doc.addStroke(listOf(p(200.0, 200.0), p(220.0, 220.0)), PenSize.MEDIUM, color = InkColor.BLACK)
        val loop = listOf(p(0.0, 0.0), p(40.0, 0.0), p(40.0, 40.0), p(0.0, 40.0))

        val selected = LassoSelection.select(doc, loop, tapRadius = 8.0)
        assertEquals(setOf(a.id), selected)

        // Move and scale as one Undo step.
        assertTrue(doc.transformStrokes(selected, dx = 50.0, dy = -10.0, pivotX = 10.0, pivotY = 10.0, scale = 2.0))
        assertEquals(60.0, doc[0].samples[0].x, 1e-9)
        assertEquals(0.0, doc[0].samples[0].y, 1e-9)
        assertEquals(80.0, doc[0].samples[1].x, 1e-9)
        assertEquals(20.0, doc[0].samples[1].y, 1e-9)
        assertEquals(200.0, doc[1].samples[0].x, 1e-9) // Unselected b untouched.
        doc.undo()
        assertEquals(10.0, doc[0].samples[0].x, 1e-9)

        // Restyle color & size as one Undo step.
        assertTrue(doc.restyleStrokes(selected, color = InkColor.RED, size = PenSize.THICK))
        assertEquals(InkColor.RED, doc[0].color)
        assertEquals(PenSize.THICK, doc[0].size)
        doc.undo()
        assertEquals(InkColor.BLACK, doc[0].color)

        // Duplicate offsets copy without touching original.
        val copies = doc.duplicateStrokes(selected, dx = 25.0, dy = 25.0)
        assertEquals(1, copies.size)
        assertEquals(3, doc.strokeCount)
        assertEquals(35.0, copies[0].samples[0].x, 1e-9)
        assertEquals(b.id, doc[1].id)

        // Delete selection as one Undo step.
        assertTrue(doc.deleteStrokes(selected))
        assertEquals(2, doc.strokeCount)
        doc.undo()
        assertEquals(3, doc.strokeCount)
        assertEquals(a.id, doc[0].id)
    }

    @Test fun selectionRespectsActiveLayerAndTapFallback() {
        val doc = StrokeDocument()
        val bottom = doc.addStroke(listOf(p(50.0, 50.0)))
        doc.addLayer("Top")
        val top = doc.addStroke(listOf(p(50.0, 50.0)))
        // Single-point tap hits only the active top layer stroke.
        assertEquals(setOf(top.id), LassoSelection.select(doc, listOf(p(52.0, 50.0)), tapRadius = 8.0))
        // Locking the active layer blocks selection.
        doc.setLayerLocked(doc.activeLayerId, true)
        assertEquals(emptySet<Long>(), LassoSelection.select(doc, listOf(p(50.0, 50.0)), tapRadius = 8.0))
        // Switching back to base layer selects bottom.
        doc.selectLayer(bottom.layerId)
        assertEquals(setOf(bottom.id), LassoSelection.select(doc, listOf(p(50.0, 50.0)), tapRadius = 8.0))
    }

    @Test fun rotateSelectionAndMoveToLayerUndoCleanly() {
        val doc = StrokeDocument()
        val s = doc.addStroke(listOf(p(10.0, 0.0), p(20.0, 0.0)))
        assertTrue(doc.transformStrokes(setOf(s.id), dx = 0.0, dy = 0.0, pivotX = 0.0, pivotY = 0.0, scale = 1.0, angleRad = Math.PI / 2))
        assertEquals(0.0, doc[0].x(0), 1e-9)
        assertEquals(10.0, doc[0].y(0), 1e-9)
        assertEquals(0.0, doc[0].x(1), 1e-9)
        assertEquals(20.0, doc[0].y(1), 1e-9)
        doc.undo()
        assertEquals(10.0, doc[0].x(0), 1e-9)
        assertEquals(0.0, doc[0].y(0), 1e-9)

        val baseId = doc.activeLayerId
        doc.addLayer("Overlay")
        val overlayId = doc.activeLayerId
        doc.selectLayer(baseId)
        assertTrue(doc.restyleStrokes(setOf(s.id), targetLayerId = overlayId))
        assertEquals(overlayId, doc[0].layerId)
        doc.undo()
        assertEquals(baseId, doc[0].layerId)
    }

    @Test fun zoomScaledStrokePreservesAndScalesWidthScale() {
        val doc = StrokeDocument()
        val tiny = doc.addStroke(listOf(p(10.0, 10.0), p(20.0, 10.0)), PenSize.MEDIUM, widthScale = 0.125f)
        assertEquals(0.125f, tiny.widthScale, 0f)
        // Scaling 2x scales widthScale proportionally and Undo restores it.
        assertTrue(doc.transformStrokes(setOf(tiny.id), dx = 0.0, dy = 0.0, pivotX = 10.0, pivotY = 10.0, scale = 2.0))
        assertEquals(0.25f, doc[0].widthScale, 1e-6f)
        doc.undo()
        assertEquals(0.125f, doc[0].widthScale, 0f)
        // Restyling and duplicating preserve widthScale.
        assertTrue(doc.restyleStrokes(setOf(tiny.id), color = InkColor.BLUE))
        assertEquals(0.125f, doc[0].widthScale, 0f)
        val copies = doc.duplicateStrokes(setOf(tiny.id), dx = 5.0, dy = 5.0)
        assertEquals(0.125f, copies.single().widthScale, 0f)
    }
}
