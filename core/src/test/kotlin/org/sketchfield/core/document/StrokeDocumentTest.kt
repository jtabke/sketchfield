package org.sketchfield.core.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.StrokeSample

class StrokeDocumentTest {
    @Test fun committedStrokeSurvivesClearingAndReusingTheInputBuffer() {
        val doc = StrokeDocument()
        val a = StrokeSample(12.75, 3.0, 41L, 0.3f)
        val b = StrokeSample(13.25, 5.5, 41L, 1.2f) // Same timestamp, distinct point.
        val input = arrayListOf(a, b)
        val first = doc.addStroke(input)
        input.clear()
        input.add(StrokeSample(-4.25, 1.0, 95L, 0f))
        val second = doc.addStroke(input)
        input[0] = a

        assertEquals(listOf(a, b), first.samples)
        assertEquals(listOf(StrokeSample(-4.25, 1.0, 95L, 0f)), second.samples)
        assertNotEquals(first.id, second.id)
    }

    @Test fun pressureRampReplaysInOrderAtFarOriginsWithoutQuantizingTheSource() {
        val dx = listOf(0.0, 0.125, 0.25, 0.375, 0.5)
        val pressure = listOf(-0.25f, 0.25f, 0.5f, 0.75f, 1.25f)
        for (origin in listOf(-1e9, 1e9)) {
            val input = dx.mapIndexed { i, delta ->
                StrokeSample(origin + delta, -origin - delta, 8_000_000_000L + i, pressure[i])
            }
            val stroke = StrokeDocument().addStroke(input)
            repeat(2) {
                val ends = mutableListOf<StrokeSample>()
                val widths = mutableListOf<Float>()
                BasicPen.replay(stroke.samples, dot = { p, width ->
                    assertTrue(ends.isEmpty())
                    ends.add(p)
                    widths.add(width)
                }, segment = { from, to, width ->
                    assertEquals(ends.last(), from)
                    ends.add(to)
                    widths.add(width)
                })
                assertEquals(input, ends) // Includes the original times and unclamped pressure.
                assertEquals(dx, ends.map { it.x - origin })
                assertEquals(dx, ends.map { -origin - it.y })
                assertEquals(listOf(2f, 3f, 4f, 5f, 6f), widths)
            }
        }
    }

    @Test fun inkBoundsIncludeTheDotAndBothCapsAtTheArrivingWidth() {
        for (origin in listOf(-1e9, 1e9)) {
            fun sample(x: Double, y: Double, pressure: Float) = StrokeSample(origin + x, -origin + y, 0L, pressure)
            val doc = StrokeDocument()
            val start = sample(0.25, 0.75, -1f)
            val end = sample(8.25, 0.75, 1.2f)
            val path = arrayListOf(start, end)
            val line = doc.addStroke(path)
            path.clear()
            // The first sample is light, but the segment arriving at end gives *both* caps radius 3.
            assertTrue(line.inkBounds.intersects(start.x - 4, start.y, start.x - 3, start.y + 1))
            assertTrue(line.inkBounds.intersects(end.x + 3, end.y, end.x + 4, end.y + 1))
            assertFalse(line.inkBounds.intersects(start.x, start.y - 20, end.x, start.y - 10))
            val dot = doc.addStroke(listOf(end))
            assertTrue(dot.inkBounds.intersects(end.x, end.y + 3, end.x + 1, end.y + 4))
            doc.undo()
            doc.redo()
            assertSame(dot.inkBounds, doc[1].inkBounds)
        }
    }

    @Test fun undoRedoRestoreTheSameStrokesAndNewInkReplacesOnlyTheRedoBranch() {
        val doc = StrokeDocument()
        doc.undo()
        doc.redo()
        assertFalse(doc.canUndo)
        assertFalse(doc.canRedo)
        val a = listOf(StrokeSample(0.0, 0.0, 10L, 0.1f))
        val b = listOf(StrokeSample(2.0, 3.25, 20L, 0.6f), StrokeSample(6.0, 4.5, 28L, 0.9f))
        val first = doc.addStroke(a)
        val second = doc.addStroke(b)
        doc.undo()
        assertEquals(1, doc.strokeCount)
        assertSame(first, doc[0])
        assertThrows(IndexOutOfBoundsException::class.java) { doc[1] }
        assertTrue(doc.canRedo)
        doc.redo()
        assertEquals(2, doc.strokeCount)
        assertSame(first, doc[0])
        assertSame(second, doc[1])
        assertEquals(a, doc[0].samples)
        assertEquals(b, doc[1].samples)

        doc.undo()
        val c = listOf(StrokeSample(-0.75, 6.0, 40L, 0.5f))
        val third = doc.addStroke(c)
        assertNotEquals(second.id, third.id)
        assertFalse(doc.canRedo)
        doc.redo()
        assertEquals(2, doc.strokeCount)
        assertSame(first, doc[0])
        assertSame(third, doc[1])
        doc.undo()
        doc.undo()
        assertEquals(0, doc.strokeCount)
        doc.redo()
        doc.redo()
        assertEquals(a, doc[0].samples)
        assertEquals(c, doc[1].samples)
    }

    @Test fun packedStrokeArraysMatchSampleViewAndBounds() {
        val xs = doubleArrayOf(-10.0, 25.5, 40.0)
        val ys = doubleArrayOf(5.0, -12.25, 30.0)
        val ts = longArrayOf(1L, 2L, 3L)
        val ps = floatArrayOf(0.2f, 0.7f, 1.0f)
        val packed = Stroke.fromArrays(7L, xs, ys, ts, ps)
        assertEquals(3, packed.sampleCount)
        assertEquals(3, packed.samples.size)
        for (i in 0 until 3) {
            assertEquals(xs[i], packed.x(i), 0.0)
            assertEquals(ys[i], packed.y(i), 0.0)
            assertEquals(ts[i], packed.timeMs(i))
            assertEquals(ps[i], packed.pressure(i), 0f)
            assertEquals(StrokeSample(xs[i], ys[i], ts[i], ps[i]), packed.samples[i])
        }
    }

    @Test fun boundedHistoryEvictsOldestEditsWhilePreservingLatestUndo() {
        val doc = StrokeDocument()
        doc.setHistoryBounds(maxEdits = 3, maxBytes = 1024L * 1024L)
        repeat(5) { i -> doc.addStroke(listOf(StrokeSample(i.toDouble(), 0.0, i.toLong(), 0.5f))) }
        assertEquals(5, doc.strokeCount)
        assertEquals(3, doc.historyCount)
        repeat(3) { assertTrue(doc.canUndo); doc.undo() }
        assertFalse(doc.canUndo)
        assertEquals(2, doc.strokeCount) // Oldest 2 strokes remain committed after bounded undo.

        // Byte budget still preserves at least the single latest oversized edit.
        doc.setHistoryBounds(maxEdits = 50, maxBytes = 256L)
        val big = List(50) { i -> StrokeSample(i.toDouble(), i.toDouble(), i.toLong(), 0.5f) }
        doc.addStroke(big)
        assertEquals(1, doc.historyCount)
        assertTrue(doc.canUndo)
        doc.undo()
        assertEquals(2, doc.strokeCount)
    }

    @Test fun layerOpacityValidatesClampsAndSupportsUndoRedo() {
        assertEquals(1f, DocumentLayer(1L, "Base").opacity, 0f)
        assertEquals(0.4f, DocumentLayer(1L, "Tint", opacity = 0.4f).opacity, 0f)
        assertThrows(IllegalArgumentException::class.java) { DocumentLayer(1L, "Low", opacity = 0.05f) }
        assertThrows(IllegalArgumentException::class.java) { DocumentLayer(1L, "High", opacity = 1.1f) }
        assertThrows(IllegalArgumentException::class.java) { DocumentLayer(1L, "NaN", opacity = Float.NaN) }
        assertThrows(IllegalArgumentException::class.java) { DocumentLayer(1L, "Inf", opacity = Float.POSITIVE_INFINITY) }

        val doc = StrokeDocument()
        val id = doc.activeLayerId
        doc.setLayerOpacity(id, 0.5f)
        assertEquals(0.5f, doc.layer(id)!!.opacity, 0f)
        val revAfterFirst = doc.revision

        // No-op when value is unchanged
        doc.setLayerOpacity(id, 0.5f)
        assertEquals(revAfterFirst, doc.revision)

        // Clamping at lower and upper bounds
        doc.setLayerOpacity(id, 0f)
        assertEquals(DocumentLayer.MIN_OPACITY, doc.layer(id)!!.opacity, 0f)
        doc.setLayerOpacity(id, 2.5f)
        assertEquals(1f, doc.layer(id)!!.opacity, 0f)

        // Undo / Redo steps back cleanly through each LayerEdit
        doc.undo()
        assertEquals(DocumentLayer.MIN_OPACITY, doc.layer(id)!!.opacity, 0f)
        doc.undo()
        assertEquals(0.5f, doc.layer(id)!!.opacity, 0f)
        doc.undo()
        assertEquals(1f, doc.layer(id)!!.opacity, 0f)
        doc.redo()
        assertEquals(0.5f, doc.layer(id)!!.opacity, 0f)
    }
}
