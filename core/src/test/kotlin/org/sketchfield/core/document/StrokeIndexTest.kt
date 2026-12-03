package org.sketchfield.core.document

import org.junit.Assert.assertEquals
import org.junit.Test
import org.sketchfield.core.ink.StrokeSample

class StrokeIndexTest {
    private fun dot(x: Double, y: Double) = StrokeSample(x, y, 0, 0.5f)

    @Test fun queriesKeepPainterOrderAcrossRestoreEraseUndoAndRedo() {
        val a = Stroke(3, listOf(dot(-256.0, 0.0)))
        val b = Stroke(1, listOf(dot(-30000.0, 20.0), dot(30000.0, 20.0)))
        val c = Stroke(2, listOf(dot(1e30, 1e30)))
        val doc = StrokeDocument.restoreOrdered(20, 4,
            listOf(PlacedStroke(3, a), PlacedStroke(7, b), PlacedStroke(14, c)))
        val d = doc.addStroke(listOf(dot(-256.0, 0.0)))
        fun local() = doc.strokesIn(-270.0, -5.0, -240.0, 30.0).map { it.id }
        assertEquals(listOf(a.id, b.id, d.id), local())
        assertEquals(listOf(c.id), doc.strokesIn(1e30, 1e30, 1e30, 1e30).map { it.id })
        assertEquals(listOf(a.id, b.id, c.id, d.id), doc.strokesIn(-1e31, -1e31, 1e31, 1e31).map { it.id })
        val sweep = StrokeEraser(doc, 0.0)
        sweep.moveTo(-256.0, 0.0)
        sweep.commit()
        assertEquals(listOf(b.id), local())
        assertEquals(-259.0, doc.lastEditBounds!!.left, 0.0)
        doc.undo()
        assertEquals(listOf(a.id, b.id, d.id), local())
        doc.redo()
        assertEquals(listOf(b.id), local())
    }
}
