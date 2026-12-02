package org.sketchfield.prototype.checkpoint

import org.sketchfield.core.document.StrokeDocument
import java.io.IOException
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/** Draft checkpoint for one synthetic sketch per private directory. */
internal object PrototypeCheckpoint {
    const val NAME = "sheet.sf-checkpoint"
    const val LOCK_NAME = "writer.sf-lock"

    /** Only absence means a new sheet. Ignore even a complete stage: only a rename publishes it. */
    fun recover(directory: Path): StrokeDocument? {
        val input = try {
            Files.newInputStream(directory.resolve(NAME))
        } catch (_: NoSuchFileException) {
            return null
        }
        return input.use(Draft0::read)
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
                    val seal = openStage(stage).use { Draft0.write(snapshot, it) }
                    Files.newInputStream(stage).use { Draft0.verify(it, seal) }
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
}
