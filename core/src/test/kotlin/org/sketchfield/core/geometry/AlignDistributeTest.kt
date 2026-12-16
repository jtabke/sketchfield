package org.sketchfield.core.geometry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.StrokeSample

class AlignDistributeTest {
    private fun box(doc: StrokeDocument, x: Double, y: Double, w: Double = 40.0, h: Double = 20.0): Long =
        doc.addStroke(
            listOf(
                StrokeSample(x, y, 1L, 0.5f),
                StrokeSample(x + w, y + h, 2L, 0.5f),
            ),
            style = InkStyle.FINELINER,
        ).id

    @Test fun alignsLeftAndDistributesHorizontallyInOneUndoStep() {
        val doc = StrokeDocument()
        val a = box(doc, 10.0, 0.0, 40.0, 20.0)
        val b = box(doc, 60.0, 50.0, 40.0, 20.0)
        val c = box(doc, 210.0, 100.0, 40.0, 20.0)
        val ids = setOf(a, b, c)

        assertTrue(AlignDistribute.apply(doc, ids, AlignOp.DISTRIBUTE_H))
        val mid = (0 until doc.strokeCount).map { doc[it] }.first { it.id == b }
        // Equal gaps between [10..50], [mid], [210..250]: center box lands at x=110..150!
        assertEquals(110.0, mid.x(0), 1e-4)

        assertTrue(AlignDistribute.apply(doc, ids, AlignOp.TOP))
        val strokes = (0 until doc.strokeCount).map { doc[it] }
        assertEquals(strokes[0].y(0), strokes[1].y(0), 1e-4)
        assertEquals(strokes[0].y(0), strokes[2].y(0), 1e-4)

        // Undo reverts AlignOp.TOP cleanly.
        doc.undo()
        val afterUndo = (0 until doc.strokeCount).map { doc[it] }.first { it.id == c }
        assertEquals(100.0, afterUndo.y(0), 1e-4)
    }

    @Test fun keepsGroupedStrokesTogetherAsOneAlignUnit() {
        val doc = StrokeDocument()
        val g1 = box(doc, 0.0, 0.0, 20.0, 20.0)
        val g2 = box(doc, 30.0, 0.0, 20.0, 20.0)
        doc.groupStrokes(setOf(g1, g2))
        val other = box(doc, 200.0, 50.0, 40.0, 20.0)

        assertEquals(2, AlignDistribute.unitCount(doc, setOf(g1, g2, other)))
        assertTrue(AlignDistribute.apply(doc, setOf(g1, g2, other), AlignOp.RIGHT))
        val s1 = (0 until doc.strokeCount).map { doc[it] }.first { it.id == g1 }
        val s2 = (0 until doc.strokeCount).map { doc[it] }.first { it.id == g2 }
        // Relative offset between g1 and g2 (30px) is preserved!
        assertEquals(30.0, s2.x(0) - s1.x(0), 1e-4)
    }
}
