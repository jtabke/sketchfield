package org.sketchfield.prototype.checkpoint

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import java.io.FilterOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.zip.CRC32

/** Write real bytes into our temp file, then interrupt in the first sample, not just in a buffer. */
internal const val PREFIX_BYTES = 53
internal fun interruptedStage(path: Path, stop: () -> Nothing) = object : FilterOutputStream(Files.newOutputStream(path)) {
    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, minOf(PREFIX_BYTES, len))
        stop()
    }
}

/** Accept the buffer without reporting the missing bytes; stage read-back must reject it. */
internal fun silentlyShortStage(path: Path) = object : FilterOutputStream(Files.newOutputStream(path)) {
    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, minOf(1, len))
}

class CheckpointFailureTest {
    @get:Rule val temp = TemporaryFolder()
    private val dot = listOf(StrokeSample(1e9 + 0.125, -1e9, 40L, 1.25f))

    @Test fun shortWriteAndFailedAtomicMoveKeepTheAcknowledgementAndAllowRetry() {
        val directory = temp.root.toPath()
        val file = directory.resolve(PrototypeCheckpoint.NAME)
        val doc = StrokeDocument()
        doc.addStroke(dot)
        var ack = PrototypeCheckpoint.save(directory, null, doc.snapshot())
        val old = Files.readAllBytes(file)
        doc.addStroke(dot)
        val pending = doc.snapshot()
        fun stillOld() {
            assertEquals(1L, ack)
            assertArrayEquals(old, Files.readAllBytes(file))
            assertEquals(ack, PrototypeCheckpoint.recover(directory)!!.revision)
        }

        val writeFailure = assertThrows(IOException::class.java) {
            ack = PrototypeCheckpoint.save(directory, ack, pending, openStage = { path ->
                interruptedStage(path) { throw IOException("injected short write") }
            })
        }
        assertEquals("injected short write", writeFailure.message)
        stillOld()
        // A short stream that *doesn't* report an error must also be caught before replacement.
        val shortStage = assertThrows(IOException::class.java) {
            ack = PrototypeCheckpoint.save(directory, ack, pending, openStage = ::silentlyShortStage)
        }
        assertTrue(shortStage.message.orEmpty().contains("stage differs"))
        stillOld()
        assertThrows(NoSuchFileException::class.java) {
            ack = PrototypeCheckpoint.save(directory, ack, pending, atMove = { step, stage ->
                if (step == PrototypeCheckpoint.MoveFence.BEFORE) Files.delete(stage) // Fault this attempt only.
            })
        }
        stillOld()
        ack = PrototypeCheckpoint.save(directory, ack, pending) // Retry exactly the same capture.
        val reopened = PrototypeCheckpoint.recover(directory)!!
        assertEquals(2L, ack)
        assertEquals(ack, reopened.revision)
        assertEquals(listOf(1L, 2L), reopened.snapshot().strokes.map { it.id })
        assertEquals(dot, reopened[1].samples)
    }

    @Test fun anOlderCaptureOrAnEditBasedOnAStaleFileCannotOverwriteNewerInk() {
        val directory = temp.root.toPath()
        val doc = StrokeDocument()
        doc.addStroke(dot)
        val base = PrototypeCheckpoint.save(directory, null, doc.snapshot())
        val staleBranch = PrototypeCheckpoint.recover(directory)!!
        doc.addStroke(dot)
        val older = doc.snapshot()
        doc.addStroke(dot)
        val latest = PrototypeCheckpoint.save(directory, base, doc.snapshot())
        val file = directory.resolve(PrototypeCheckpoint.NAME)
        val good = Files.readAllBytes(file)
        assertThrows(IOException::class.java) { PrototypeCheckpoint.save(directory, latest, older) }
        repeat(4) { staleBranch.addStroke(dot) } // Larger revision number but the wrong base.
        assertThrows(IOException::class.java) { PrototypeCheckpoint.save(directory, base, staleBranch.snapshot()) }
        assertArrayEquals(good, Files.readAllBytes(file))
    }

    @Test fun rejectUnsupportedTruncatedAndMalformedFilesWithoutResavingThem() {
        val doc = StrokeDocument()
        repeat(2) { doc.addStroke(dot) }
        val goodDirectory = temp.newFolder().toPath()
        PrototypeCheckpoint.save(goodDirectory, null, doc.snapshot())
        val good = Files.readAllBytes(goodDirectory.resolve(PrototypeCheckpoint.NAME))
        doc.addStroke(dot)
        val next = doc.snapshot()
        fun reject(bytes: ByteArray, reason: String) {
            val directory = temp.newFolder().toPath()
            val file = Files.write(directory.resolve(PrototypeCheckpoint.NAME), bytes)
            fun verify(action: () -> Unit) {
                val error = assertThrows(IOException::class.java) { action() }
                assertTrue("expected $reason, got $error", error.message.orEmpty().contains(reason))
                assertArrayEquals(bytes, Files.readAllBytes(file))
            }
            verify { PrototypeCheckpoint.recover(directory) }
            verify { PrototypeCheckpoint.save(directory, null, next) } // Not permission to start over.
        }
        fun altered(edit: ByteBuffer.() -> Unit): ByteArray = good.copyOf().also { bytes ->
            val buf = ByteBuffer.wrap(bytes)
            buf.edit()
            val crc = CRC32().apply { update(bytes, 0, bytes.size - 4) }
            buf.putInt(bytes.size - 4, crc.value.toInt()) // Invalid record, despite a matching CRC.
        }
        reject(altered { putInt(4, 99) }, "Unsupported")
        for (n in listOf(0, 6, PREFIX_BYTES, good.size - 1)) reject(good.copyOf(n), "Truncated")
        reject(good + 0.toByte(), "Trailing")
        reject(good.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }, "checksum")
        reject(altered { putInt(24, Int.MAX_VALUE) }, "stroke count")
        reject(altered { putInt(36, Int.MAX_VALUE) }, "sample count")
        reject(altered { putDouble(40, Double.NaN) }, "Invalid")
        reject(altered { putLong(68, 1L) }, "duplicate stroke ID") // Second dot with the first dot's ID.
        reject(altered { putLong(16, 0L) }, "next stroke ID")
    }
}
