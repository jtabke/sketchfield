package org.sketchfield.prototype.checkpoint

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.fixtures.checkReplayPrefix
import org.sketchfield.fixtures.populateReplayScene
import org.sketchfield.prototype.checkpoint.EditorSession.Status.*
import org.sketchfield.prototype.editor.PenPoint
import org.sketchfield.prototype.editor.RawContact
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal class CheckpointWritingTest : SessionWorkerTest() {
    private fun seed(dir: Path, size: Int) = worker.submit {
        val doc = StrokeDocument()
        populateReplayScene(doc, size)
        assertEquals(size.toLong(), PrototypeCheckpoint.save(dir, null, doc.snapshot()))
    }.get(30, SECONDS)

    // Same nib handoff as the raw editor sheet, without a View, SDK helper or surface post.
    private fun nib(sheet: EditorSession.Attachment, atLift: () -> Unit = {}) =
        RawContact(Viewport(), 4096f, { x, y -> x in 0f..511f && y in 0f..511f }, {}) { samples, radius, _ ->
            atLift()
            assertNull(radius)
            sheet.edit { it.addStroke(samples) }
        }.apply { arm() }

    private fun mark(i: Int): List<PenPoint> {
        val a = PenPoint(320f + i % 10 * 8, 320f + i / 10 * 8, 1024f + i * 2, 1_000_000L + i * 5)
        return if (i % 2 == 0) listOf(a) else listOf(a,
            PenPoint(a.x + 1.25f, a.y + 0.5f, 2048f, a.timeMs + 1), PenPoint(a.x + 2.75f, a.y + 1, 3072f, a.timeMs + 2))
    }

    private fun RawContact.ink(i: Int) {
        val p = mark(i)
        contactDown(); begin(false, p.first())
        if (p.size > 1) { move(false, p[1]); list(false, p) }
        contactUp(); end(false, p.last())
    }

    private fun checkMark(doc: StrokeDocument, size: Int, i: Int) {
        val stroke = doc[size + i]
        assertEquals((size + i + 1).toLong(), stroke.id)
        assertEquals(mark(i).map { StrokeSample(it.x.toDouble(), it.y.toDouble(), it.timeMs, it.force / 4096f) }, stroke.samples)
    }

    private fun checkFile(dir: Path, size: Int, marks: Int, revision: Long, nextId: Long, digest: String? = null) {
        val doc = checkNotNull(PrototypeCheckpoint.recover(dir))
        assertEquals(revision, doc.revision)
        assertEquals(nextId, doc.snapshot().nextId)
        assertEquals(size + marks, doc.strokeCount)
        checkReplayPrefix(doc, size) // Original painter order, IDs and every fixture sample.
        repeat(marks) { checkMark(doc, size, it) }
        if (digest != null) {
            val bytes = Files.readAllBytes(dir.resolve(PrototypeCheckpoint.NAME))
            assertEquals(digest, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
        }
    }

    @Test fun burstWithFirstReplacementStalled() = burst(stall = true)
    @Test fun burstWithUnstalledWriter() = burst(stall = false)

    private fun burst(stall: Boolean) {
        assumeTrue(System.getenv("SKETCHFIELD_W2_BURST") == "1")
        val dir = temp.root.toPath()
        val size = 10_000
        val base = size.toLong()
        seed(dir, size)
        val parked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writing = AtomicBoolean(false)
        val returned = AtomicLong(base)
        val writes = mutableListOf<Pair<Long, Long>>() // Worker only; inspect after receipt delivery.
        val session = start(dir) { prior, capture ->
            writing.set(true)
            val receipt = try {
                PrototypeCheckpoint.save(dir, prior, capture, atMove = { fence, _ ->
                    if (stall && prior == base && fence == PrototypeCheckpoint.MoveFence.BEFORE) {
                        parked.countDown(); check(release.await(30, SECONDS))
                    }
                })
            } finally { writing.set(false) }
            writes.add(checkNotNull(prior) to receipt)
            returned.set(receipt)
            receipt
        }
        val receipts = mutableListOf<Long>()
        val sheet = session.attach { a ->
            val doc = a.document ?: return@attach
            val ack = checkNotNull(session.acknowledged)
            if (receipts.lastOrNull() != ack) receipts.add(ack)
            assertEquals(ack == doc.revision, a.status == SAVED)
            if (a.status == SAVED) assertEquals(returned.get(), ack)
        }
        fun dispatch(task: Runnable) {
            task.run()
            assertTrue("extra outstanding write", jobs - receipts.size in 0..1)
        }
        step() // Opened the seeded sketch, not a new document.
        assertEquals(SAVED, sheet.status)
        var liftsDuringSave = 0
        val pen = nib(sheet) { if (writing.get()) liftsDuringSave++ }
        try {
            repeat(100) { i ->
                val submissions = jobs
                pen.ink(i)
                assertEquals(submissions, jobs) // Even the capture is deferred past END.
                val doc = sheet.document!!
                assertEquals(base + i + 1, doc.revision)
                checkMark(doc, size, i)
                assertEquals(UNSAVED, sheet.status)
                // Give captures AND receipts a turn between contacts. Never wait for Saved here.
                while (true) dispatch(posted.poll() ?: break)
                if (stall && i == 0) assertTrue(parked.await(30, SECONDS))
            }
            if (stall) {
                assertEquals(99, liftsDuringSave)
                assertEquals(2, jobs) // Read plus first write; no capture per queued contact.
                assertTrue(posted.isEmpty())
                assertEquals(listOf(base), receipts)
            }
        } finally { release.countDown() }
        if (stall) {
            val firstReceipt = next() // Writer returned; neither receipt nor next capture has run.
            checkFile(dir, size, 1, base + 1, base + 2)
            assertEquals(base, session.acknowledged)
            dispatch(firstReceipt)
            assertEquals(base + 1, session.acknowledged)
            assertEquals(UNSAVED, sheet.status)
        }
        // At most an earlier receipt, one deferred capture of the latest revision, and its receipt.
        repeat(3) { if (sheet.status == UNSAVED) dispatch(next()) }
        assertEquals(SAVED, sheet.status)
        assertEquals(base + 100, session.acknowledged)
        assertEquals(jobs, receipts.size)
        assertEquals(receipts.zipWithNext(), writes)
        assertTrue(posted.isEmpty())
        if (stall) assertEquals(listOf(base, base + 1, base + 100), receipts)
        checkFile(dir, size, 100, base + 100, base + 101, "912195e808aa2532f69a42ae24f3e62fbf8e54c57f98ff8a4653ba75193a36f1")
        println("CHECKPOINT burst stalled=$stall liftsDuringSave=$liftsDuringSave/100 writes=${writes.map { it.second }}")

        sheet.edit(StrokeDocument::undo)
        step() // The Undo checkpoint can be published while this thread still has the old receipt.
        val receipt = next()
        assertEquals(base + 100, session.acknowledged)
        assertEquals(UNSAVED, sheet.status)
        receipt.run()
        assertEquals(base + 101, session.acknowledged)
        assertEquals(SAVED, sheet.status)
        checkFile(dir, size, 99, base + 101, base + 101, "682a76c9bca858c9e7a051ac22acf99449a86904f5a0b163c5d2ac0ac539e19f")
    }

    @Test fun fullPrivateTmpfsKeepsLastReceiptAndRetryPublishesLatestInk() {
        assumeTrue(System.getenv("SKETCHFIELD_PRIVATE_4M_SHM") == "1")
        // Only the documented disposable Docker --ipc=private --shm-size=4m run. No path argument,
        // no fill-until-error loop. Refuse an unexpected, nonempty, or differently sized mount.
        val shm = Path.of("/dev/shm")
        val store = Files.getFileStore(shm)
        val mib = 1 shl 20
        check(Files.exists(Path.of("/.dockerenv")) && shm == shm.toRealPath() && store.type() == "tmpfs" &&
            store.name() == "shm" && store.totalSpace == 4L * mib && store.usableSpace == store.totalSpace &&
            Files.newDirectoryStream(shm).use { !it.iterator().hasNext() }) { "Need a new private 4 MiB Docker shm" }
        val dir = Files.createTempDirectory(shm, "sheet-")
        seed(dir, 1000) // The known W1 file fits twice until we reserve 1 MiB.
        val target = dir.resolve(PrototypeCheckpoint.NAME)
        val old = Files.readAllBytes(target)
        var failure: IOException? = null
        val session = start(dir) { base, capture ->
            try { PrototypeCheckpoint.save(dir, base, capture) } catch (e: IOException) { failure = e; throw e }
        }
        val announced = mutableListOf<Long>()
        val sheet = session.attach { if (it.status == SAVED) announced.add(it.document!!.revision) }
        step()
        assertEquals(SAVED, sheet.status)
        val filler = Files.write(dir.resolve("test-filler"), ByteArray(mib), CREATE_NEW, WRITE)
        val free = store.usableSpace
        assertTrue(free in 1L until old.size.toLong())
        val pen = nib(sheet)
        pen.ink(0)
        assertEquals(UNSAVED, sheet.status)
        saveAndReceive()
        assertTrue("Expected real ENOSPC, got $failure", failure?.message.orEmpty().contains("No space left on device"))
        assertEquals(SAVE_FAILED, sheet.status)
        assertEquals(1000L, session.acknowledged)
        assertArrayEquals(old, Files.readAllBytes(target))
        checkFile(dir, 1000, 0, 1000, 1001)
        assertTrue(Files.newDirectoryStream(dir, "*.sf-stage").use { !it.iterator().hasNext() })
        pen.ink(1) // The failed dot and this line both need the deliberate Retry.
        assertEquals(SAVE_FAILED, sheet.status)
        assertEquals(2, jobs)
        assertTrue(posted.isEmpty())
        Files.delete(filler) // Only this run's reservation. Never sweep or promote stages.
        sheet.retry()
        assertEquals(UNSAVED, sheet.status)
        saveAndReceive()
        assertEquals(1002L, session.acknowledged)
        assertEquals(SAVED, sheet.status)
        assertEquals(listOf(1000L, 1002L), announced)
        checkFile(dir, 1000, 2, 1002, 1003, "ce2fdc21226b8ece847a86c097d73111bfabd64100c72620c21973d25647eb91")
        println("CHECKPOINT full cap=${store.totalSpace} previous=${old.size} available=$free error=$failure retry=${session.acknowledged}")
    }
}
