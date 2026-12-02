package org.sketchfield.prototype.checkpoint

import org.junit.Assert.*
import org.junit.Test
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.checkpoint.EditorSession.Status.*
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit.SECONDS

internal class CheckpointStrokeFenceTest : SessionWorkerTest() {
    private fun dot(id: Int) = listOf(StrokeSample(
        1e9 + id * 0.125, -1e9 - id % 200 * 0.375, 8_000_000_000L + id,
        if (id % 2 == 0) 1.25f else -0.25f,
    ))

    @Test fun strokeLimitReceiptSurvivesUnchangedRetryButUndoThenRetrySaves() {
        val limit = 20_000
        val base = limit.toLong()
        val dir = temp.root.toPath()
        val target = dir.resolve(PrototypeCheckpoint.NAME)
        val seed = StrokeDocument().apply { repeat(limit) { addStroke(dot(it + 1)) } }.snapshot()
        assertEquals(base, worker.submit<Long> { PrototypeCheckpoint.save(dir, null, seed) }.get(10, SECONDS))
        val prior = Files.readAllBytes(target)

        fun checkOriginal(doc: StrokeDocument, revision: Long, nextId: Long) {
            assertEquals(revision, doc.revision)
            assertEquals(nextId, doc.snapshot().nextId)
            assertEquals(limit, doc.strokeCount)
            repeat(limit) { i ->
                assertEquals(i + 1L, doc[i].id)
                assertEquals(dot(i + 1), doc[i].samples)
            }
        }

        data class Attempt(val base: Long?, val revision: Long, val count: Int, val nextId: Long)
        val attempts = mutableListOf<Attempt>()
        var failure: IOException? = null // Written by the worker; read after taking its receipt.
        val session = start(dir) { from, capture ->
            attempts.add(Attempt(from, capture.revision, capture.strokes.size, capture.nextId))
            failure = null
            try {
                PrototypeCheckpoint.save(dir, from, capture)
            } catch (e: IOException) {
                failure = e
                throw e
            }
        }
        val shownSaved = mutableListOf<Long>()
        val sheet = session.attach { attachment ->
            if (attachment.status == SAVED) {
                val live = attachment.document!!.revision
                assertEquals(live, session.acknowledged)
                shownSaved.add(live)
            }
        }
        step()
        checkOriginal(sheet.document!!, base, base + 1)
        assertEquals(SAVED, sheet.status)

        val tooMany = Attempt(base, base + 1, limit + 1, base + 2)
        fun checkFailure(priorJobs: Int) {
            assertEquals(UNSAVED, sheet.status)
            assertEquals(priorJobs, jobs)
            assertEquals(1, posted.size) // Capture hasn't run yet.
            step()
            val failedReceipt = next()
            assertEquals(tooMany, attempts.last())
            assertTrue(failure is Draft0.StrokeLimitExceeded)
            assertArrayEquals(prior, Files.readAllBytes(target))
            assertTrue(Files.newDirectoryStream(dir, "*.sf-stage").use { !it.iterator().hasNext() })
            assertEquals(UNSAVED, sheet.status) // Publish the failure only on receipt.
            failedReceipt.run()
            assertEquals(STROKE_LIMIT, sheet.status)
            assertEquals(base, session.acknowledged)
            val live = sheet.document!!
            assertEquals(base + 1, live.revision)
            assertEquals(limit + 1, live.strokeCount)
            assertEquals(base + 1, live[limit].id)
            assertEquals(dot(limit + 1), live[limit].samples)
            assertTrue(live.canUndo)
            assertTrue(posted.isEmpty())
            assertEquals(listOf(base), shownSaved)
        }

        sheet.edit { doc -> assertEquals(base + 1, doc.addStroke(dot(limit + 1)).id) }
        checkFailure(priorJobs = 1)

        // No filler or injected faults; headroom for more than two baseline files.
        assertTrue(Files.getFileStore(dir).usableSpace > prior.size * 2L)
        sheet.retry()
        checkFailure(priorJobs = 2)

        sheet.edit(StrokeDocument::undo)
        checkOriginal(sheet.document!!, base + 2, base + 2)
        assertEquals(STROKE_LIMIT, sheet.status)
        assertEquals(base, session.acknowledged)
        assertTrue(posted.isEmpty()) // Undo alone doesn't clear the failure latch.
        assertArrayEquals(prior, Files.readAllBytes(target))

        sheet.retry()
        assertEquals(UNSAVED, sheet.status)
        step()
        val savedReceipt = next()
        assertEquals(listOf(tooMany, tooMany, Attempt(base, base + 2, limit, base + 2)), attempts)
        assertNull(failure)
        assertFalse(prior.contentEquals(Files.readAllBytes(target))) // Real replacement returned.
        assertEquals(UNSAVED, sheet.status)
        assertEquals(base, session.acknowledged)
        assertEquals(listOf(base), shownSaved)
        savedReceipt.run()
        assertEquals(SAVED, sheet.status)
        assertEquals(base + 2, session.acknowledged)
        assertEquals(listOf(base, base + 2), shownSaved)
        assertTrue(posted.isEmpty())
        sheet.detach()

        val reopened = start(dir)
        val reopenedSheet = reopened.attach {}
        step()
        assertEquals(SAVED, reopenedSheet.status)
        assertEquals(base + 2, reopened.acknowledged)
        val recovered = reopenedSheet.document!!
        checkOriginal(recovered, base + 2, base + 2)
        assertFalse(recovered.canUndo)
        assertFalse(recovered.canRedo)
    }
}
