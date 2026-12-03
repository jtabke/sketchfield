package org.sketchfield.prototype.checkpoint

import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.sketchfield.core.document.StrokeDelta
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.StrokeEraser
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.checkpoint.EditorSession.Status.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean

/** The input/test thread dispatches the real session's posts. A second pending post fails,
 * rather than stalling either thread. [jobs] counts submissions, including the opening read. */
internal abstract class SessionWorkerTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = Thread.currentThread()
    protected val posted = LinkedBlockingQueue<Runnable>(1)
    protected val worker = Executors.newSingleThreadExecutor()
    protected var jobs = 0
        private set
    private val ownerQueue = Executor { posted.add(it) }
    private val writerQueue = Executor { task ->
        assertSame(owner, Thread.currentThread())
        jobs++
        worker.execute(task)
    }

    @After fun stopWorker() {
        worker.shutdownNow()
        assertTrue(worker.awaitTermination(10, SECONDS))
    }

    protected fun start(dir: Path, write: (Long?, StrokeDocument.Snapshot) -> Long = { base, capture ->
        PrototypeCheckpoint.save(dir, base, capture)
    }) = EditorSession(ownerQueue, writerQueue, recover = {
        assertNotSame(owner, Thread.currentThread())
        PrototypeCheckpoint.recover(dir)
    }, save = { base, capture ->
        assertNotSame(owner, Thread.currentThread())
        write(base, capture)
    })

    protected fun startDelta(
        recover: () -> StrokeDocument? = { StrokeDocument.restoreOrdered(0, 1, emptyList()) },
        publish: (List<StrokeDelta>) -> Long,
    ) = EditorSession(ownerQueue, writerQueue, recover = {
        assertNotSame(owner, Thread.currentThread())
        recover()
    }, trial = EditorSession.DeltaTrial {
        assertNotSame(owner, Thread.currentThread())
        publish(it)
    })

    protected fun next() = checkNotNull(posted.poll(10, SECONDS)) { "Missing session callback" }
    protected fun step() = next().run()
    protected fun saveAndReceive() { step(); step() } // Deferred capture, then the real writer's receipt.
}

internal class EditorSessionTest : SessionWorkerTest() {
    private fun line(id: Int): List<StrokeSample> {
        val x = 1e9 + id * 100.0
        return listOf(StrokeSample(x, -1e9, 8_000_000_000 + id.toLong(), -0.25f),
            StrokeSample(x + 0.125, -1e9 + 0.375, 8_000_000_017 + id.toLong(), 1.25f))
    }

    @Test fun stalledWriterCoalescesABurstOfRealEditsWithoutWaitingOrCallingItSaved() {
        val directory = temp.root.toPath()
        val parked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writes = ArrayList<Pair<Long?, Long>>()
        val session = start(directory) { base, capture ->
            writes.add(base to capture.revision)
            PrototypeCheckpoint.save(directory, base, capture, atMove = { fence, _ ->
                if (base == null && fence == PrototypeCheckpoint.MoveFence.BEFORE) {
                    parked.countDown()
                    check(release.await(10, SECONDS)) { "Input didn't finish while storage was stalled" }
                }
            })
        }
        val shown = ArrayList<EditorSession.Status>()
        val sheet = session.attach { shown.add(it.status) }
        step()
        assertEquals(NEW, sheet.status)
        sheet.edit { it.addStroke(line(1)) }
        assertEquals(1, jobs) // Recovery only. Even the first capture is after input returns.
        step()
        assertTrue(parked.await(10, SECONDS))
        try {
            for (id in 2..65) sheet.edit { it.addStroke(line(id)) }
            sheet.edit { doc ->
                val eraser = StrokeEraser(doc, 1.0)
                val p = line(3).first()
                eraser.moveTo(p.x, p.y)
                assertTrue(eraser.commit())
            }
            sheet.edit { it.undo() }
            sheet.edit { it.redo() }
            sheet.edit { it.addStroke(line(66)) }
            sheet.edit { it.undo() } // Invisible ID 66 is still allocated.
            assertEquals(70L, sheet.document!!.revision)
            assertEquals(2, jobs) // Recovery + the one parked writer. No queued jobs or captures.
            assertTrue(posted.isEmpty())
            assertNull(session.acknowledged)
            assertEquals(UNSAVED, sheet.status)
            assertFalse(SAVED in shown)
            assertFalse(Files.exists(directory.resolve(PrototypeCheckpoint.NAME)))
        } finally { release.countDown() }
        step() // Acknowledges 1, not 70. Only now is one more capture scheduled.
        assertEquals(1L, session.acknowledged)
        assertEquals(UNSAVED, sheet.status)
        assertFalse(SAVED in shown)
        assertEquals(1, posted.size)
        saveAndReceive()
        assertEquals(listOf(null to 1L, 1L to 70L), writes)
        assertEquals(3, jobs)
        assertTrue(posted.isEmpty())
        assertEquals(70L, session.acknowledged)
        assertEquals(SAVED, sheet.status)
        sheet.detach()

        val reopened = start(directory).attach {}
        step()
        assertEquals(SAVED, reopened.status)
        val doc = reopened.document!!
        val expected = (1..65).filter { it != 3 }
        assertEquals(expected.size, doc.strokeCount)
        for ((i, id) in expected.withIndex()) {
            assertEquals(id.toLong(), doc[i].id)
            assertEquals(line(id), doc[i].samples)
        }
        assertEquals(70L, doc.revision)
        assertFalse(doc.canUndo)
        assertFalse(doc.canRedo)
        reopened.edit { assertEquals(67L, it.addStroke(line(67)).id) }
        saveAndReceive()
    }

    @Test fun cancelMissEmptyHistoryAndReattachmentDoNotRequestAWrite() {
        val session = start(temp.root.toPath())
        val sheet = session.attach {}
        step()
        sheet.edit { it.undo(); it.redo() }
        sheet.edit {
            val eraser = StrokeEraser(it, 8.0)
            eraser.moveTo(0.0, 0.0)
            eraser.cancel()
            eraser.moveTo(40.0, 0.0)
            assertFalse(eraser.commit())
        }
        sheet.retry()
        sheet.detach()
        assertEquals(NEW, session.attach {}.status)
        assertTrue(posted.isEmpty())
        assertEquals(1, jobs)
    }

    @Test fun leavingAndReleasingRequireTheDeliveredSaveBoundary() {
        val session = start(temp.root.toPath())
        val sheet = session.attach {}
        assertFalse(sheet.canLeave) // Opening read pending.
        step()
        assertTrue(sheet.canLeave) // Blank slot, no edit.
        assertFalse(session.canRelease) // Still attached.
        sheet.edit { it.addStroke(line(1)) }
        assertFalse(sheet.canLeave) // Capture pending.
        sheet.detach()
        assertFalse(session.canRelease)
        step()
        val receipt = next()
        assertFalse(session.canRelease) // Write returned, but main has not received the acknowledgement.
        val resumed = session.attach {}
        assertFalse(resumed.canLeave)
        receipt.run()
        assertTrue(resumed.canLeave)
        resumed.detach()
        assertTrue(session.canRelease)
    }

    @Test fun failedWriteRetainsLastFileAndLiveEditsUntilDeliberateRetry() {
        val directory = temp.root.toPath()
        val file = directory.resolve(PrototypeCheckpoint.NAME)
        val fail = AtomicBoolean(false)
        val session = start(directory) { base, capture ->
            PrototypeCheckpoint.save(directory, base, capture, openStage = { path ->
                if (fail.get()) interruptedStage(path) { throw IOException("stage full") } else Files.newOutputStream(path)
            })
        }
        val sheet = session.attach {}
        step()
        sheet.edit { it.addStroke(line(1)) }
        saveAndReceive()
        assertEquals(SAVED, sheet.status)
        val old = Files.readAllBytes(file)
        fail.set(true)
        sheet.edit { it.addStroke(line(2)) }
        assertEquals(UNSAVED, sheet.status)
        saveAndReceive()
        assertEquals(SAVE_FAILED, sheet.status)
        assertFalse(sheet.canLeave)
        assertEquals(1L, session.acknowledged)
        assertEquals(line(2), sheet.document!![1].samples)
        fail.set(false)
        val resumed = session.attach {}
        resumed.edit { it.addStroke(line(3)) }
        assertEquals(SAVE_FAILED, resumed.status)
        sheet.retry() // Stale attachment can't start a writer.
        assertEquals(3, jobs)
        assertTrue(posted.isEmpty())
        assertArrayEquals(old, Files.readAllBytes(file))
        resumed.retry()
        resumed.retry()
        assertEquals(UNSAVED, resumed.status)
        assertEquals(1, posted.size)
        saveAndReceive()
        assertEquals(SAVED, resumed.status)
        assertEquals(3L, session.acknowledged)
        val doc = PrototypeCheckpoint.recover(directory)!!
        assertEquals(3L, doc.revision)
        for (i in 0..2) assertEquals(line(i + 1), doc[i].samples)
    }

    @Test fun unknownAndTruncatedRecoveryStayBlockedAndRetryOnlyReads() {
        val goodDir = temp.newFolder().toPath()
        val doc = StrokeDocument().apply { addStroke(line(1)) }
        PrototypeCheckpoint.save(goodDir, null, doc.snapshot())
        val good = Files.readAllBytes(goodDir.resolve(PrototypeCheckpoint.NAME))
        for (bytes in listOf(good.copyOf().also { it[7] = 99 }, good.copyOf(12))) {
            val directory = temp.newFolder().toPath()
            val file = Files.write(directory.resolve(PrototypeCheckpoint.NAME), bytes)
            val session = start(directory) { _, _ -> error("Must not submit a blank replacement") }
            val sheet = session.attach {}
            repeat(2) { attempt ->
                if (attempt != 0) sheet.retry()
                assertEquals(OPENING, sheet.status)
                sheet.edit { fail("Writable during recovery") }
                step()
                assertEquals(OPEN_FAILED, sheet.status)
                assertTrue(sheet.canLeave)
                assertNull(sheet.document)
                sheet.edit { fail("Writable after blocked recovery") }
                assertNull(session.acknowledged)
                assertTrue(posted.isEmpty())
                assertArrayEquals(bytes, Files.readAllBytes(file))
            }
        }
    }

    @Test fun recoveryAndLateReceiptGoOnlyToTheCurrentAttachment() {
        val session = start(temp.root.toPath())
        val oldEvents = ArrayList<EditorSession.Status>()
        val old = session.attach { oldEvents.add(it.status) }
        val opened = session.attach {}
        old.detach()
        step()
        assertEquals(listOf(OPENING, INACTIVE), oldEvents)
        assertNull(old.document)
        old.edit { fail("Revoked editor accepted input") }
        opened.edit { it.addStroke(line(1)) }
        step()
        val late = next() // The write actually returned, but its receipt isn't on screen yet.
        val doc = opened.document
        val shown = ArrayList<EditorSession.Status>()
        val current = session.attach { shown.add(it.status) }
        opened.detach()
        opened.edit { it.undo() }
        assertSame(doc, current.document)
        assertTrue(current.document!!.canUndo)
        current.edit { it.addStroke(line(2)) }
        late.run()
        assertFalse(SAVED in shown)
        assertEquals(2L, current.document!!.revision)
        assertEquals(1L, session.acknowledged)
        saveAndReceive()
        assertEquals(SAVED, current.status)
        assertEquals(2L, session.acknowledged)
        assertEquals(listOf(OPENING, INACTIVE), oldEvents)
    }
}
