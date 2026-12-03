package org.sketchfield.core.document

import org.junit.Assert.*
import org.junit.Test
import org.sketchfield.core.ink.StrokeSample

class StrokeDeltaTest {
    private fun dot(x: Double, y: Double = 0.0) = listOf(StrokeSample(x, y, 123L, 1.25f))

    @Test fun deltasRestoreNonAdjacentStrokesInArbitraryPainterOrder() {
        val a = PlacedStroke(2, Stroke(5, dot(0.0)))
        val b = PlacedStroke(6, Stroke(3, dot(20.0, 50.0)))
        val c = PlacedStroke(9, Stroke(1, dot(40.0)))
        val doc = StrokeDocument.restoreOrdered(11, 7, listOf(a, b, c))
        val eraser = StrokeEraser(doc, 1.0)

        fun apply(inserts: Boolean, expectedNext: Long, action: (StrokeDocument) -> Unit): StrokeDelta {
            val base = doc.revision
            var admitted: StrokeDelta? = null
            var applied: StrokeDelta? = null
            assertTrue(doc.recordEdits(admit = {
                assertNull(admitted)
                assertEquals(base, doc.revision)
                admitted = it
                true
            }, applied = {
                assertNull(applied)
                assertEquals(base + 1, doc.revision)
                assertEquals(expectedNext, doc.snapshot().nextId)
                applied = it
            }, action = action))
            return checkNotNull(applied).also {
                assertSame(admitted, it)
                assertEquals(base, it.base)
                assertEquals(base + 1, it.revision)
                assertEquals(expectedNext, it.nextId)
                assertEquals(inserts, it.inserts)
            }
        }

        assertTrue(doc.recordEdits({ error("Admission for a no-op") }, { error("No-op delta") }) {
            it.undo()
            it.redo()
            eraser.moveTo(0.0, 0.0)
            assertTrue(eraser.hasHits)
            eraser.cancel()
            eraser.moveTo(60.0, 40.0)
            assertFalse(eraser.commit())
        })
        assertEquals(11L, doc.revision)

        val erased = apply(false, 7) {
            eraser.moveTo(-10.0, 0.0)
            eraser.moveTo(50.0, 0.0)
            assertTrue(eraser.commit())
        }
        assertEquals(listOf(a, c), erased.touched)
        assertEquals(listOf(b.stroke), doc.snapshot().strokes)
        assertEquals(erased.touched, apply(true, 7, StrokeDocument::undo).touched)
        assertEquals(listOf(a.stroke, b.stroke, c.stroke), doc.snapshot().strokes)
        assertEquals(erased.touched, apply(false, 7, StrokeDocument::redo).touched)

        val input = dot(80.0).toMutableList()
        val added = apply(true, 8) { it.addStroke(input) }
        input.clear()
        val row = added.touched.single()
        assertEquals(14L, row.order)
        assertEquals(7L, row.stroke.id)
        assertEquals(dot(80.0), row.stroke.samples)
        assertThrows(UnsupportedOperationException::class.java) { (erased.touched as MutableList).clear() }
        assertEquals(added.touched, apply(false, 8, StrokeDocument::undo).touched)
        assertEquals(added.touched, apply(true, 8, StrokeDocument::redo).touched)
        apply(false, 8, StrokeDocument::undo)

        // An unaccepted branch cannot discard Redo or advance the high-water ID.
        assertFalse(doc.recordEdits({ false }, { error("Refused delta") }) { it.addStroke(dot(81.0)) })
        assertTrue(doc.canRedo)
        assertEquals(18L, doc.revision)
        val branch = apply(true, 9) { it.addStroke(dot(82.0)) }
        assertEquals(8L, branch.touched.single().stroke.id)
        assertEquals(listOf(3L, 8L), doc.snapshot().strokes.map { it.id })
        assertFalse(doc.canRedo)
        assertEquals(listOf(a, c), erased.touched) // Later edits did not modify the retained delta.
    }

    @Test fun refusingEraseUndoAndRedoDoesNotMutateTheDocumentOrKeepTheEraserPreview() {
        val doc = StrokeDocument.restoreOrdered(0, 1, emptyList())
        val stroke = doc.addStroke(dot(0.0))
        val erase = StrokeEraser(doc, 1.0)
        fun refuse(action: (StrokeDocument) -> Unit) {
            val before = doc.snapshot()
            val cursor = doc.canUndo to doc.canRedo
            assertFalse(doc.recordEdits({ false }, { error("Refused delta") }, action))
            assertEquals(cursor, doc.canUndo to doc.canRedo)
            assertEquals(before.revision, doc.revision)
            assertEquals(before.nextId, doc.snapshot().nextId)
            assertEquals(before.strokes, doc.snapshot().strokes)
        }

        erase.moveTo(0.0, 0.0)
        assertTrue(erase.hasHits)
        refuse { erase.commit() }
        assertFalse(erase.hasHits)
        assertSame(stroke, doc[0])
        refuse(StrokeDocument::undo)
        doc.undo()
        refuse(StrokeDocument::redo)
    }
}
