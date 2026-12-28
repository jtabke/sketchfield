package org.sketchfield.v2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.PackedMask

class SpatialAndDeltaUndoTest {
    private fun strokeAt(x: Double, y: Double, len: Double = 40.0): PackedSamples = PackedSamples.from(
        listOf(InputPoint(x, y, 1L, 0.5f), InputPoint(x + len, y + 10.0, 2L, 0.5f)),
    )

    @Test
    fun spatialIndexMatchesLinearScanInExactZOrderAcross5000Strokes() {
        val doc = SceneDocument()
        // Populate 5,000 strokes across a 20,000 x 20,000 world grid plus 2 oversized strokes.
        for (i in 0 until 5000) {
            val gx = (i % 100) * 200.0
            val gy = (i / 100) * 400.0
            doc.addStroke(ProductBrush.FINELINER, PaletteColor.BLACK, 1f, strokeAt(gx, gy))
        }
        doc.addStroke(ProductBrush.CONTOUR, PaletteColor.BLUE, 1f, strokeAt(0.0, 0.0, len = 18000.0))

        // Query a local viewport and compare against brute-force linear scan.
        val view = WorldBounds(1000.0, 1200.0, 2200.0, 2600.0)
        val indexed = doc.queryBounds(view)
        val linear = doc.objects.filter { it.bounds.intersects(view) }
        assertEquals(linear.map { it.id }, indexed.map { it.id })
        assertTrue("Expected local query to return a small subset", indexed.size in 10..200)

        // Incremental append after index is warm must also be returned accurately.
        val added = doc.addStroke(ProductBrush.PENCIL, PaletteColor.RED, 1f, strokeAt(1500.0, 1500.0))!!
        val afterAppend = doc.queryBounds(view)
        assertEquals(added.id, afterAppend.last().id)
        assertEquals(indexed.size + 1, afterAppend.size)
    }

    @Test
    fun deltaUndoRedoRoundTripsAllEditTypesAndPreservesSnapshots() {
        val doc = SceneDocument()
        val s1 = doc.addStroke(ProductBrush.PENCIL, PaletteColor.BLACK, 1f, strokeAt(10.0, 10.0))!!
        val batch = doc.addStrokeBatch(
            ProductBrush.FINELINER,
            PaletteColor.BLUE,
            1f,
            listOf(strokeAt(100.0, 10.0), strokeAt(200.0, 10.0)),
        )
        val snapBeforeFill = doc.snapshot()
        assertEquals(3, snapBeforeFill.objects.size)

        // Fill inserts behind strokes on layer 1.
        val mask = PackedMask.fromAlpha(2, 2, byteArrayOf(-1, -1, -1, -1))
        val fill = doc.addFill(WorldBounds(0.0, 0.0, 50.0, 50.0), PaletteColor.YELLOW, mask)!!
        assertEquals(fill.id, doc.objects.first().id)
        // Earlier snapshot must remain completely immutable despite subsequent mutations!
        assertEquals(3, snapBeforeFill.objects.size)

        // Transform + recolor + remove.
        assertTrue(doc.transformObjects(setOf(s1.id), 30.0, 40.0, 20.0, 20.0))
        assertTrue(doc.recolorObjects(setOf(batch[0].id), PaletteColor.RED))
        assertTrue(doc.removeObjects(setOf(batch[1].id)))
        assertEquals(3, doc.objects.size)

        // Undo all 6 operations back to empty document.
        repeat(6) { assertTrue(doc.undo()) }
        assertEquals(0, doc.objects.size)

        // Redo all 6 operations and verify exact restored state.
        repeat(6) { assertTrue(doc.redo()) }
        assertEquals(listOf(fill.id, s1.id, batch[0].id), doc.objects.map { it.id })
        assertEquals(PaletteColor.RED, (doc.objects[2] as org.sketchfield.v2.document.StrokeObject).color)
    }
}
