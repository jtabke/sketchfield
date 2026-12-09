package org.sketchfield.prototype.backup

import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.prototype.checkpoint.Draft0
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path

/** Synchronous worker boundary. Only the app chooses private directories; no names or paths
 * come from the backup. The picker grants streams for one document, not a filesystem path. */
internal object PortableBackup {
    class RevisionChanged : IOException("The selected Saved revision is no longer on disk")
    class Occupied : IOException("The recovered copy already exists")
    class NotEmpty : IOException("Choose a fresh empty destination")
    open class TooLarge(message: String = "Draft 0 sketch limits exceeded") : IOException(message)

    // An external file must not be able to exhaust the editor's revision / ID counters on lift.
    // nextId - 1 <= revision is already checked by the shared reader.
    private fun requireEditable(revision: Long) {
        if (revision > Long.MAX_VALUE / 2) throw IOException("Revision outside experimental backup limit")
    }

    fun captureSaved(source: Path, savedRevision: Long): StrokeDocument.Snapshot {
        // Recover reads one published inode, never a stage or the UI-owned document.
        val doc = PrototypeCheckpoint.recover(source) ?: throw RevisionChanged()
        if (doc.revision != savedRevision) throw RevisionChanged()
        return doc.snapshot()
    }

    fun export(
        source: Path, savedRevision: Long, readCreated: () -> InputStream, writeCreated: () -> OutputStream,
    ) = export(captureSaved(source, savedRevision), readCreated, writeCreated)

    fun export(snapshot: StrokeDocument.Snapshot, readCreated: () -> InputStream, writeCreated: () -> OutputStream) {
        requireEditable(snapshot.revision)
        if (snapshot.strokes.size > Draft0.MAX_STROKES ||
            snapshot.strokes.sumOf { it.samples.size.toLong() } > Draft0.MAX_SAMPLES) throw TooLarge()
        if (readCreated().use { it.read() } != -1) throw NotEmpty()
        val seal = writeCreated().use { Draft0.write(snapshot, it) }
        readCreated().use { Draft0.verify(it, seal) } // Includes provider close, exact length and EOF.
    }

    fun readForRestore(readSource: () -> InputStream): StrokeDocument.Snapshot {
        val doc = readSource().use(Draft0::read) // Validate *and close* before any publication.
        requireEditable(doc.revision)
        return doc.snapshot()
    }

    fun restore(copyDirectory: Path, readSource: () -> InputStream): Long =
        restore(copyDirectory, validate = {}, readSource)

    fun restore(copyDirectory: Path, validate: (StrokeDocument.Snapshot) -> Unit, readSource: () -> InputStream): Long {
        if (Files.exists(copyDirectory.resolve(PrototypeCheckpoint.NAME))) throw Occupied()
        val snapshot = readForRestore(readSource)
        validate(snapshot)
        Files.createDirectories(copyDirectory)
        // Null base also checks absence UNDER the writer lock. An occupied or unreadable copy
        // cannot be replaced even if it appeared while the picker or the provider was open.
        return PrototypeCheckpoint.save(copyDirectory, null, snapshot)
    }
}
