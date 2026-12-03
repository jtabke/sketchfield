package org.sketchfield.core.document

import org.junit.Assert.*
import org.junit.Test
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

class PartialEraserTest {
    private fun sample(x: Double, y: Double = 0.0) = StrokeSample(x, y, 0, .5f)

    @Test fun cutsSparseWideInkWithoutConnectingTheGapAndUndoesWholeSweep() {
        val doc = StrokeDocument()
        val original = doc.addStroke(listOf(sample(-50.0), sample(50.0)), PenSize.THICK)
        val dot = doc.addStroke(listOf(sample(0.0, 15.0)))
        val after = doc.addStroke(listOf(sample(40.0, 40.0)))
        val erase = PartialEraser(doc, 8.0)
        assertFalse(erase.moveTo(0.0, -30.0))
        assertTrue(erase.moveTo(0.0, 30.0))
        assertSame(original, doc[0])
        assertNull(erase.preview(dot))
        val clipped = checkNotNull(erase.preview(original))
        assertEquals(setOf(2), clipped.breaks)
        assertEquals(-11.3, clipped.samples[1].x, .001)
        assertEquals(11.3, clipped.samples[2].x, .001)
        var segments = 0
        BasicPen.replay(clipped.samples, clipped.size, clipped.breaks, dot = { _, _ -> },
            segment = { a, b, _ -> assertTrue(a.x * b.x > 0); segments++ })
        assertEquals(2, segments)
        assertTrue(erase.commit())
        assertEquals(4L, doc.revision)
        assertEquals(listOf(original.id, after.id), doc.snapshot().strokes.map { it.id })
        doc.undo()
        assertEquals(listOf(original, dot, after), doc.snapshot().strokes)
        doc.redo()
        assertEquals(listOf(clipped, after), doc.snapshot().strokes)
    }

    @Test fun undoFullyErasedRowIsAnInsertNotASecondDelete() {
        val dot = Stroke(1, listOf(sample(0.0)))
        val doc = StrokeDocument.restoreOrdered(1, 2, listOf(PlacedStroke(0, dot)))
        val effects = ArrayList<StrokeDelta>()
        val erase = PartialEraser(doc, 8.0)
        erase.moveTo(0.0, 0.0)
        assertTrue(doc.recordEdits({ true }, { effects.add(it) }) { erase.commit() })
        assertTrue(doc.recordEdits({ true }, { effects.add(it) }) { it.undo() })
        assertEquals(emptyList<PlacedStroke>(), effects[0].touched)
        assertEquals(listOf(PlacedStroke(0, dot)), effects[0].removed)
        assertTrue(effects[1].inserts)
        assertTrue(effects[1].removed.isEmpty())
        assertEquals(listOf(PlacedStroke(0, dot)), effects[1].touched)
        assertSame(dot, doc[0])
    }

    @Test fun abandoningPreviewDoesNotChangeInkAndLaterSweepsRespectBreaks() {
        val doc = StrokeDocument()
        val original = doc.addStroke(listOf(sample(-50.0), sample(50.0)))
        PartialEraser(doc, 8.0).apply { assertTrue(moveTo(0.0, 0.0)) }
        assertSame(original, doc[0])
        assertEquals(1L, doc.revision)
        PartialEraser(doc, 8.0).apply { moveTo(0.0, 0.0); commit() }
        assertFalse(PartialEraser(doc, 3.0).apply { moveTo(0.0, 0.0) }.commit())
    }
}
