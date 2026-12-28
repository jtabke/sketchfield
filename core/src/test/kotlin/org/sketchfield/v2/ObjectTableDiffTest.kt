package org.sketchfield.v2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.document.ObjectTableDiff
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.PackedMask

class ObjectTableDiffTest {
    private fun sampleStroke(x0: Double): PackedSamples = PackedSamples.from(
        listOf(InputPoint(x0, 0.0, 1L, 0.5f), InputPoint(x0 + 20.0, 10.0, 2L, 0.5f)),
    )

    @Test
    fun incrementalAddUndoRedoRecolorAndFillBehindStrokes() {
        val doc = SceneDocument()
        val s1 = doc.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, sampleStroke(0.0))!!
        var tracked = ObjectTableDiff.track(doc.objects)

        // Add s2 -> only s2 is upserted; s1 is untouched.
        val s2 = doc.addStroke(ProductBrush.FINELINER, PaletteColor.BLUE, 1f, sampleStroke(50.0))!!
        val pAdd = ObjectTableDiff.compute(tracked, doc.objects)
        assertEquals(listOf(s2.id), pAdd.upserts.map { it.ref.id })
        assertTrue(pAdd.reorders.isEmpty())
        assertTrue(pAdd.deletes.isEmpty())
        tracked = pAdd.nextTracked

        // Recolor s1 -> only s1 is upserted (new immutable instance), s2 untouched.
        assertTrue(doc.recolorObjects(setOf(s1.id), PaletteColor.RED))
        val pRecolor = ObjectTableDiff.compute(tracked, doc.objects)
        assertEquals(listOf(s1.id), pRecolor.upserts.map { it.ref.id })
        assertTrue(pRecolor.reorders.isEmpty())
        assertTrue(pRecolor.deletes.isEmpty())
        tracked = pRecolor.nextTracked

        // Insert fill behind strokes -> fill upserted at z=0, s1 & s2 only reordered (no BLOB re-encode!).
        val mask = PackedMask.fromAlpha(2, 2, byteArrayOf(-1, -1, -1, -1))
        val fill = doc.addFill(WorldBounds(0.0, 0.0, 10.0, 10.0), PaletteColor.YELLOW, mask)!!
        val pFill = ObjectTableDiff.compute(tracked, doc.objects)
        assertEquals(listOf(fill.id), pFill.upserts.map { it.ref.id })
        assertEquals(listOf(s1.id to 1, s2.id to 2), pFill.reorders)
        assertTrue(pFill.deletes.isEmpty())
        tracked = pFill.nextTracked

        // Undo fill -> fill deleted, s1 & s2 reordered back to 0, 1 with zero upserts!
        assertTrue(doc.undo())
        val pUndo = ObjectTableDiff.compute(tracked, doc.objects)
        assertTrue(pUndo.upserts.isEmpty())
        assertEquals(listOf(s1.id to 0, s2.id to 1), pUndo.reorders)
        assertEquals(listOf(fill.id), pUndo.deletes)
    }
}
