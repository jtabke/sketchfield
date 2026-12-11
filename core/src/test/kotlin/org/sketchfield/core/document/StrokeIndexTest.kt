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

    @Test fun twoLevelGridHandlesCoarseStrokesWideQueriesAndMassDeletions() {
        val doc = StrokeDocument()
        val fine = (0 until 200).map { i ->
            doc.addStroke(listOf(dot(i * 300.0, (i % 7) * 300.0)))
        }
        // Horizontal stroke spanning > 64 fine cells (256u) only when diagonal, so use a diagonal below fine dots.
        val coarse = doc.addStroke(listOf(dot(0.0, 2200.0), dot(3000.0, 5200.0)))
        val hits = doc.strokesIn(1400.0, 3500.0, 1600.0, 3800.0)
        assertEquals(listOf(coarse.id), hits.map { it.id })
        // Zoomed-out Note Air 3 C viewport at 0.5x (~5000 x 3720 world units) stays indexed and ordered.
        val wideView = doc.strokesIn(0.0, 0.0, 5000.0, 3720.0)
        val expected = (fine.filter { it.inkBounds.intersects(0.0, 0.0, 5000.0, 3720.0) } + coarse).map { it.id }
        assertEquals(expected, wideView.map { it.id })
        // Delete half of the fine strokes individually to exercise backward-shift deletion in LongCellMap.
        for (i in 0 until 200 step 2) {
            StrokeEraser(doc, 10.0).apply { moveTo(i * 300.0, (i % 7) * 300.0); commit() }
        }
        val remaining = doc.strokesIn(0.0, 0.0, 5000.0, 3720.0).map { it.id }
        val expectedRemaining = (fine.filterIndexed { i, s ->
            i % 2 == 1 && s.inkBounds.intersects(0.0, 0.0, 5000.0, 3720.0)
        } + coarse).map { it.id }
        assertEquals(expectedRemaining, remaining)
    }
}
