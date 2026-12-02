package org.sketchfield.prototype.checkpoint

import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream

/** Draft checkpoint for one synthetic sketch per private directory. */
internal object PrototypeCheckpoint {
    const val NAME = "sheet.sf-checkpoint"
    const val LOCK_NAME = "writer.sf-lock"
    private const val MAGIC = 0x53464350 // SFCP
    private const val DRAFT = 0 // This record layout AND the current BasicPen dot/arriving-width rule.
    private const val SAMPLE_BYTES = 8 + 8 + 8 + 4 // x, y, time, pressure (big endian).
    private const val MAX_STROKES = 20_000
    private const val MAX_SAMPLES = 1_000_000 // Total across all strokes, not per record.

    /** Only absence means a new sheet. Ignore even a complete stage: only a rename publishes it. */
    fun recover(directory: Path): StrokeDocument? {
        val input = try {
            Files.newInputStream(directory.resolve(NAME))
        } catch (_: NoSuchFileException) {
            return null
        }
        return input.use {
            try {
                decode(it)
            } catch (e: EOFException) {
                throw IOException("Truncated prototype checkpoint", e)
            } catch (e: IllegalArgumentException) {
                throw IOException("Invalid prototype checkpoint: ${e.message}", e)
            }
        }
    }

    enum class MoveFence { BEFORE, AFTER }

    /** Synchronous, off the input path. Pass the revision recovered/acknowledged (null for no file).
     * Check that base under the writer lock: an old handoff must not replace a newer commit.
     * Return the new revision only after the closed candidate has atomically replaced the file.
     */
    @Synchronized
    fun save(
        directory: Path, base: Long?, snapshot: StrokeDocument.Snapshot,
        // Host fault injection: interrupt the stream or stop on either side of the real move.
        openStage: (Path) -> OutputStream = { Files.newOutputStream(it) },
        atMove: (MoveFence, Path) -> Unit = { _, _ -> },
    ): Long {
        // Do not lock the file we rename. Serialize same-JVM calls; tryLock fences another process.
        FileChannel.open(directory.resolve(LOCK_NAME), CREATE, WRITE).use { channel ->
            val lock = channel.tryLock() ?: throw IOException("Prototype writer busy; retry")
            lock.use {
                val current = recover(directory)?.revision // Validate the whole old file; no blind overwrite.
                if (base != current || (current != null && snapshot.revision <= current)) {
                    throw IOException("Stale checkpoint: expected $base, found $current, offered ${snapshot.revision}")
                }
                val stage = Files.createTempFile(directory, "pending-", ".sf-stage")
                var replaced = false
                try {
                    val seal = openStage(stage).use { encode(snapshot, it) }
                    verifyStage(stage, seal)
                    atMove(MoveFence.BEFORE, stage)
                    val target = Files.move(stage, directory.resolve(NAME), ATOMIC_MOVE, REPLACE_EXISTING)
                    replaced = true
                    atMove(MoveFence.AFTER, target)
                } finally {
                    if (!replaced) Files.deleteIfExists(stage) // Only this attempt's private stage.
                }
                return snapshot.revision
            }
        }
    }

    private data class Seal(val bytes: Int, val crc: Long)

    private fun encode(snapshot: StrokeDocument.Snapshot, raw: OutputStream): Seal {
        val crc = CRC32()
        val out = DataOutputStream(CheckedOutputStream(raw, crc).buffered())
        out.writeInt(MAGIC)
        out.writeInt(DRAFT)
        out.writeLong(snapshot.revision)
        out.writeLong(snapshot.nextId)
        val count = snapshot.strokes.size
        if (count > MAX_STROKES) throw IOException("Prototype stroke limit exceeded")
        out.writeInt(count)
        var remaining = MAX_SAMPLES
        for (stroke in snapshot.strokes) {
            val n = stroke.samples.size
            if (n !in 1..remaining) throw IOException("Prototype sample count outside limit")
            remaining -= n
            out.writeLong(stroke.id)
            out.writeInt(n)
            for (p in stroke.samples) {
                out.writeDouble(p.x)
                out.writeDouble(p.y)
                out.writeLong(p.timeMs)
                out.writeFloat(p.pressure)
            }
        }
        out.flush()
        out.writeInt(crc.value.toInt()) // Payload CRC for the independent reader.
        out.flush()
        return Seal(out.size(), crc.value) // Expected bytes/CRC of the complete file, including footer.
    }

    /** Read back the closed stage before risking the previous file. No second document allocation. */
    private fun verifyStage(stage: Path, expected: Seal) {
        val crc = CRC32()
        // Use the same read-back on the host and on Android API 29.
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var bytes = 0L
        Files.newInputStream(stage).use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                crc.update(buffer, 0, n)
                bytes += n
            }
        }
        if (bytes != expected.bytes.toLong() || crc.value != expected.crc) {
            throw IOException("Prototype stage differs from encoded checkpoint")
        }
    }

    private fun decode(raw: InputStream): StrokeDocument {
        val crc = CRC32()
        // Buffer below the checksum so read-ahead does not count the trailing CRC as payload.
        val input = DataInputStream(CheckedInputStream(raw.buffered(), crc))
        if (input.readInt() != MAGIC) throw IOException("Not a prototype checkpoint")
        val version = input.readInt()
        if (version != DRAFT) throw IOException("Unsupported prototype checkpoint version: $version")
        val revision = input.readLong()
        val nextId = input.readLong()
        val count = input.readInt()
        if (count !in 0..MAX_STROKES) throw IOException("Invalid prototype stroke count: $count")
        var remaining = MAX_SAMPLES
        val strokes = ArrayList<Stroke>()
        val batch = ByteBuffer.allocate(DEFAULT_BUFFER_SIZE)
        repeat(count) {
            val id = input.readLong()
            val n = input.readInt()
            if (n !in 1..remaining) throw IOException("Invalid prototype sample count: $n")
            remaining -= n
            val samples = ArrayList<StrokeSample>() // Grow only for samples actually read.
            // One checksummed bulk read per batch, not four stream/checksum calls per point.
            // Only request declared sample bytes: read-ahead must not fold the footer into the CRC.
            var left = n
            while (left > 0) {
                val points = minOf(left, batch.capacity() / SAMPLE_BYTES)
                input.readFully(batch.array(), 0, points * SAMPLE_BYTES)
                batch.rewind()
                repeat(points) { samples.add(StrokeSample(batch.double, batch.double, batch.long, batch.float)) }
                left -= points
            }
            strokes.add(Stroke(id, samples)) // Recompute ink bounds; do not persist derived geometry.
        }
        val payloadCrc = crc.value.toInt()
        if (input.readInt() != payloadCrc) throw IOException("Prototype checkpoint checksum mismatch")
        if (input.read() != -1) throw IOException("Trailing data in prototype checkpoint")
        return StrokeDocument(revision, nextId, strokes)
    }
}
