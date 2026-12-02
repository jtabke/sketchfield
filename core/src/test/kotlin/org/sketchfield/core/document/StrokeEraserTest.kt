package org.sketchfield.core.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.ink.StrokeSample

class StrokeEraserTest {
    private val doc = StrokeDocument()
    private val eraser = StrokeEraser(doc, radius = 2.0)
    private fun point(x: Int, y: Int, pressure: Float = 1f) = StrokeSample(x.toDouble(), y.toDouble(), 10L, pressure)
    private fun dot(x: Int, y: Int) = doc.addStroke(listOf(point(x, y)))
    private fun order(vararg expected: Stroke) {
        assertEquals(expected.size, doc.strokeCount)
        expected.forEachIndexed { i, stroke -> assertSame(stroke, doc[i]) }
    }

    @Test fun oneSweepErasesLineAndDotAndUndoRestoresOriginalObjectsInPainterOrder() {
        val bottom = dot(5, 30)
        val line = doc.addStroke(listOf(point(10, -20), point(10, 20)))
        val middle = dot(20, -30)
        val dot = dot(30, 0)
        val top = dot(35, 6) // Outside 2 units of eraser + 3 units of ink.
        assertFalse(eraser.moveTo(45.0, 0.0))
        assertTrue(eraser.moveTo(-5.0, 0.0)) // Both event positions miss; the sweep crosses both objects.
        assertFalse(eraser.moveTo(45.0, 0.0)) // Revisit them in the opposite order.
        assertTrue(eraser.hides(dot))
        assertTrue(eraser.hides(line))
        assertFalse(eraser.hides(top))
        order(bottom, line, middle, dot, top) // Preview is not an edit.
        assertTrue(eraser.commit())
        assertFalse(eraser.hasHits)
        order(bottom, middle, top)
        doc.undo()
        order(bottom, line, middle, dot, top)
        doc.undo() // The preceding command was the addition of top, not a second erasure.
        order(bottom, line, middle, dot)
        doc.redo()
        doc.redo()
        order(bottom, middle, top)
    }

    @Test fun cancelAndMissDoNotConsumeRedoOrConnectSeparateContacts() {
        val center = dot(0, 0)
        val other = dot(20, 20)
        doc.undo()
        assertTrue(eraser.moveTo(0.0, 0.0))
        eraser.moveTo(-25.0, 0.0)
        eraser.cancel()
        order(center)
        assertFalse(eraser.hasHits)
        assertFalse(eraser.moveTo(25.0, 0.0)) // Must not connect to -25 through center after cancel.
        assertFalse(eraser.commit())
        assertFalse(eraser.moveTo(-25.0, 0.0)) // Nor after a completed miss.
        assertFalse(eraser.commit())
        assertTrue(doc.canRedo)
        doc.redo()
        order(center, other)
    }

    @Test fun acceptedEraseAndThenNewInkCanEachReplaceTheRedoBranch() {
        val a = dot(0, 0)
        val b = dot(40, 0)
        doc.undo()
        eraser.moveTo(0.0, 0.0)
        assertTrue(eraser.commit())
        order()
        assertTrue(doc.canUndo) // Empty sheet, but the erase can be undone.
        assertFalse(doc.canRedo)
        doc.undo()
        order(a)
        val c = dot(80, 0)
        assertNotEquals(b.id, c.id)
        assertFalse(doc.canRedo)
        doc.redo()
        order(a, c)
    }

    @Test fun hitFootprintReplaysTheInitialDotAndTheArrivingSamplesWidth() {
        val stroke = doc.addStroke(listOf(point(0, 0, 1f), point(20, 0, 0f), point(40, 0, 1f)))
        fun tapAt(x: Double, y: Double): Boolean {
            eraser.cancel()
            eraser.moveTo(x, y)
            return eraser.hides(stroke)
        }
        assertTrue(tapAt(-5.0, 0.0)) // Full-width starting dot.
        assertFalse(tapAt(10.0, 4.0)) // The first segment arrives light: reach 2 + 1.
        assertTrue(tapAt(30.0, 5.0)) // The second arrives heavy: reach 2 + 3.
        assertFalse(tapAt(30.0, 5.125))
    }
}
