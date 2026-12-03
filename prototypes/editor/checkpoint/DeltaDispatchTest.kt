package org.sketchfield.prototype.checkpoint

import org.junit.Assert.*
import org.junit.Test
import org.sketchfield.core.document.StrokeDelta
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.checkpoint.EditorSession.EditResult.*
import org.sketchfield.prototype.checkpoint.EditorSession.Status.*
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS

internal class DeltaDispatchTest : SessionWorkerTest() {
    private fun dot(x: Int, samples: Int = 1) = List(samples) { i ->
        StrokeSample(x.toDouble(), i * 0.125, 100L + i, -0.25f)
    }

    @Test fun stalledAndHeldReceiptCountAgainstTheLimitAndRetryKeepsEveryEffect() {
        val parked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = ArrayList<List<StrokeDelta>>()
        val session = startDelta { deltas ->
            attempts.add(deltas)
            if (attempts.size == 1) {
                parked.countDown()
                check(release.await(10, SECONDS))
            }
            if (attempts.size == 2) throw IOException("Injected rollback")
            deltas.last().revision
        }
        val old = session.attach {}
        step() // Recover an empty saved store.
        assertEquals(SAVED, old.status)
        fun offer(sheet: EditorSession.Attachment, x: Int) = sheet.edit { it.addStroke(dot(x)) }
        assertEquals(APPLIED, offer(old, 1))
        assertEquals(1, jobs)
        step()
        val receipt = try {
            assertTrue(parked.await(10, SECONDS))
            assertEquals(APPLIED, offer(old, 2))
            assertEquals(APPLIED, offer(old, 3))
            assertTrue(posted.isEmpty())
            assertEquals(2, jobs)
            release.countDown()
            next()
        } finally { release.countDown() }

        val shown = mutableListOf<EditorSession.Status>()
        val current = session.attach { shown.add(it.status) }
        old.detach()
        assertEquals(NONE, offer(old, 99))
        assertEquals(APPLIED, offer(current, 4))
        assertEquals(REFUSED, offer(current, 99)) // Includes rev 1 despite write return.
        val expected = (1..4).fold(ExpectedSketch()) { sketch, i -> sketch.add(dot(i)) }
        expected.check(checkNotNull(current.document))
        assertEquals(UNSAVED, current.status)
        assertEquals(0L, session.acknowledged)
        assertEquals(2, jobs)
        receipt.run()
        assertEquals(1L, session.acknowledged)
        assertEquals(UNSAVED, current.status)
        saveAndReceive() // The first try at [1,4] fails.
        assertEquals(SAVE_FAILED, current.status)
        assertEquals(1L, session.acknowledged)
        old.retry()
        assertEquals(APPLIED, current.edit(StrokeDocument::undo))
        val undone = expected.copy(revision = 5, strokes = expected.strokes.dropLast(1))
        undone.check(checkNotNull(current.document))
        assertEquals(SAVE_FAILED, current.status)
        assertTrue(posted.isEmpty())
        assertFalse(SAVED in shown)

        current.retry()
        current.retry()
        assertEquals(1, posted.size)
        saveAndReceive()
        assertEquals(SAVED, current.status)
        assertEquals(5L, session.acknowledged)
        assertEquals(listOf(1L, 4L, 5L), attempts.map { it.last().revision })
        assertEquals(attempts[1], attempts[2].take(3)) // The same immutable effects, not a net diff.
        assertEquals(listOf(1L, 2L, 3L, 4L), attempts[2].map { it.base })
        assertFalse(attempts[2].last().inserts)
        assertEquals(4L, attempts[2].last().touched.single().stroke.id)
        assertTrue(posted.isEmpty())
        assertEquals(4, jobs)
    }

    @Test fun byteBudgetIncludesInFlightAndRefusalDoesNotSpendAnIdOrEraseTheRedoBranch() {
        val session = startDelta { it.last().revision }
        val sheet = session.attach {}
        step()
        val long = dot(1, 200) // 5,649 bytes.
        val medium = dot(2, 100) // 2,849 bytes. Together they exceed 8 KiB, even at only two edits.
        assertEquals(REFUSED, sheet.edit { it.addStroke(dot(9, 400)) })
        assertEquals(SAVED, sheet.status)
        ExpectedSketch().check(checkNotNull(sheet.document))
        assertTrue(posted.isEmpty())

        assertEquals(APPLIED, sheet.edit { it.addStroke(long) })
        step()
        val held = next()
        assertEquals(REFUSED, sheet.edit { it.addStroke(medium) })
        assertEquals(REFUSED, sheet.edit(StrokeDocument::undo)) // Counts retained delete samples too.
        val expected = ExpectedSketch().add(long)
        expected.check(checkNotNull(sheet.document))
        held.run()
        assertEquals(APPLIED, sheet.edit(StrokeDocument::undo))
        saveAndReceive()
        assertEquals(REFUSED, sheet.edit { it.addStroke(dot(9, 400)) })
        assertTrue(sheet.document!!.canRedo)
        assertEquals(APPLIED, sheet.edit { it.addStroke(medium) })
        saveAndReceive()
        expected.add(medium).copy(revision = 3L, strokes = listOf(ExpectedStroke(2L, medium)))
            .check(checkNotNull(sheet.document))
        assertFalse(sheet.document!!.canRedo)
        assertEquals(SAVED, sheet.status)
    }

    @Test fun badReceiptDoesNotAcknowledgeAndMissingTrialStateNeverOpensBlank() {
        val session = startDelta { it.last().revision + 1 }
        val sheet = session.attach {}
        step()
        assertEquals(APPLIED, sheet.edit { it.addStroke(dot(1)) })
        saveAndReceive()
        assertEquals(SAVE_FAILED, sheet.status)
        assertEquals(0L, session.acknowledged)
        assertTrue(posted.isEmpty())

        val missing = startDelta(recover = { null }) { error("Must not replace unreadable state") }.attach {}
        step()
        assertEquals(OPEN_FAILED, missing.status)
        assertNull(missing.document)
        assertEquals(NONE, missing.edit { error("Editable without recovery") })
        assertTrue(posted.isEmpty())
    }
}
