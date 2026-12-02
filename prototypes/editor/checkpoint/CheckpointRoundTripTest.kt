package org.sketchfield.prototype.checkpoint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.StrokeSample

class CheckpointRoundTripTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun recoverInkInPainterOrderAfterAddEraseUndoAndRedo() {
        val directory = temp.root.toPath()
        assertNull(PrototypeCheckpoint.recover(directory))
        val doc = StrokeDocument()
        val a = doc.addStroke(listOf(
            StrokeSample(1e9, -1e9, 8_000_000_000L, -0.25f),
            StrokeSample(1e9 + 0.125, -1e9 - 0.375, 8_000_000_000L, 0.5f),
            StrokeSample(1e9 + 0.875, -1e9 - 0.625, 8_000_000_017L, 1.25f),
        ))
        val b = doc.addStroke(listOf(StrokeSample(8.0, -0.0, 41L, 0.125f)))
        val c = doc.addStroke(listOf(StrokeSample(-1e9 - 0.125, 1e9 + 0.25, 42L, 1.25f)))
        val d = doc.addStroke(listOf(StrokeSample(31.0, 0.0, 43L, 0.25f)))
        val full = doc.snapshot()
        assertSame(a, full.strokes[0]) // Handoff captures order but shares immutable sample sources.
        val eraser = StrokeEraser(doc, 2.0)
        eraser.moveTo(0.0, 0.0)
        eraser.moveTo(40.0, 0.0)
        assertEquals(4L, doc.revision) // A preview is not an edit.
        assertTrue(eraser.commit())

        var base: Long? = null
        fun roundTrip(snapshot: StrokeDocument.Snapshot, rev: Long, vararg expected: Stroke): StrokeDocument {
            base = PrototypeCheckpoint.save(directory, base, snapshot)
            assertEquals(rev, base)
            val opened = checkNotNull(PrototypeCheckpoint.recover(directory))
            assertEquals(rev, opened.revision)
            assertEquals(expected.size, opened.strokeCount)
            for ((i, stroke) in expected.withIndex()) {
                assertEquals(stroke.id, opened[i].id)
                assertEquals(stroke.samples, opened[i].samples)
                assertEquals(replay(stroke), replay(opened[i]))
            }
            assertFalse(opened.canUndo)
            assertFalse(opened.canRedo)
            return opened
        }
        val beforeErase = roundTrip(full, 4, a, b, c, d) // The live document has already changed.
        assertEquals(listOf(2f, 4f, 6f), replay(beforeErase[0]).map { it.width })
        roundTrip(doc.snapshot(), 5, a, c)
        doc.undo()
        roundTrip(doc.snapshot(), 6, a, b, c, d)
        doc.redo()
        val opened = roundTrip(doc.snapshot(), 7, a, c)
        assertTrue(opened[1].inkBounds.intersects(-1e9, 1e9, -1e9, 1e9))
        val newStroke = opened.addStroke(b.samples)
        assertEquals(d.id + 1, newStroke.id) // d was erased; max(visible IDs) is not the allocator.
        roundTrip(opened.snapshot(), 8, a, c, newStroke)
    }

    @Test fun aLongRecordSpansReadBatchesWithoutConsumingTheNextStrokeOrFooter() {
        val dir = temp.root.toPath()
        val doc = StrokeDocument()
        val long = doc.addStroke(List(700) { i -> StrokeSample(i + 0.125, -i.toDouble(), 4_000_000_000L + i, i / 64f) })
        val dot = doc.addStroke(long.samples.takeLast(1))
        val rev = PrototypeCheckpoint.save(dir, null, doc.snapshot())
        val opened = checkNotNull(PrototypeCheckpoint.recover(dir))
        assertEquals(rev, opened.revision)
        assertEquals(long.samples, opened[0].samples)
        assertEquals(dot.samples, opened[1].samples)
    }

    @Test fun anEmptyCommittedSheetIsNotAMissingFileAndDoesNotReuseAnUndoneId() {
        val directory = temp.root.toPath()
        val doc = StrokeDocument()
        val dot = doc.addStroke(listOf(StrokeSample(0.0, 0.0, 0L, 0f)))
        doc.undo()
        val rev = PrototypeCheckpoint.save(directory, null, doc.snapshot())
        val empty = checkNotNull(PrototypeCheckpoint.recover(directory))
        assertEquals(0, empty.strokeCount)
        empty.undo()
        empty.redo()
        assertEquals(rev, empty.revision) // No session history, no synthetic edit on reopen.
        assertEquals(dot.id + 1, empty.addStroke(dot.samples).id)
    }

    private data class Mark(val from: StrokeSample, val to: StrokeSample?, val width: Float)

    private fun replay(stroke: Stroke): List<Mark> = buildList {
        BasicPen.replay(stroke.samples, dot = { p, w -> add(Mark(p, null, w)) },
            segment = { a, b, w -> add(Mark(a, b, w)) })
    }
}
