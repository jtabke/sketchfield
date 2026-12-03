package org.sketchfield.prototype.editor

import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint

/** The main thread owns the active session. One worker handles the list, titles and checkpoints. */
internal class Sketchbook(private val app: EditorApplication) {
    data class Entry(val id: UUID, val title: String)
    private data class Active(val entry: Entry, val session: EditorSession)

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "sketchbook-preview") }
    private var active: Active? = null

    private fun root() = app.noBackupFilesDir.toPath().resolve("sketchbook-preview")

    fun list(done: (Result<List<Entry>>) -> Unit) = io(done) {
        Files.newDirectoryStream(Files.createDirectories(root())).use { slots ->
            slots.mapNotNull { directory ->
                val id = parseId(directory.fileName.toString()) ?: return@mapNotNull null
                try {
                    Entry(id, readTitle(directory))
                } catch (_: NoSuchFileException) {
                    null // An interrupted New or Restore never published a title.
                }
            }.sortedWith(compareBy(Entry::title, Entry::id))
        }
    }

    fun create(title: String, done: (Result<Entry>) -> Unit) = io(done) { publish(title) {} }

    // Backup worker only, after the source has been validated and closed.
    fun publishRestored(title: String, snapshot: StrokeDocument.Snapshot) = publish(title) {
        PrototypeCheckpoint.save(it, null, snapshot)
    }

    private fun publish(title: String, populate: (Path) -> Unit): Entry {
        require(validTitle(title) == title)
        val entry = Entry(UUID.randomUUID(), title)
        val directory = Files.createDirectory(Files.createDirectories(root()).resolve(entry.id.toString()))
        populate(directory) // A failed write leaves no title, so the list never shows an empty restore.
        val stage = Files.write(directory.resolve("title.pending"), title.toByteArray(Charsets.UTF_8), CREATE_NEW, WRITE)
        Files.move(stage, directory.resolve(TITLE), ATOMIC_MOVE)
        return entry
    }

    // Worker only. A fixed entry identifies the export regardless of which editor is open.
    fun publishedDirectory(entry: Entry): Path = entryDirectory(entry).also { checkTitle(it, entry) }

    private fun entryDirectory(entry: Entry) = root().resolve(entry.id.toString())

    private fun checkTitle(directory: Path, entry: Entry) {
        if (readTitle(directory) != entry.title) throw IOException("Sketch title changed")
    }

    fun open(entry: Entry): EditorSession? {
        active?.let {
            if (it.entry == entry) return it.session // Activity recreation of the same editor.
            if (!it.session.canRelease) return null
        }

        // Only this immutable ID selects the directory. Both closures run on the worker;
        // even resolving noBackupFilesDir can touch disk. A title never becomes a path.
        val directory by lazy(LazyThreadSafetyMode.NONE) { entryDirectory(entry) }
        return EditorSession(Executor { main.post(it) }, worker,
            recover = {
                checkTitle(directory, entry)
                PrototypeCheckpoint.recover(directory)
            },
            save = { base, snapshot -> PrototypeCheckpoint.save(directory, base, snapshot) },
        ).also { active = Active(entry, it) }
    }

    fun release(entry: Entry) {
        val current = active ?: return
        if (current.entry == entry && current.session.canRelease) active = null
    }

    private fun readTitle(directory: Path): String {
        val file = directory.resolve(TITLE)
        if (Files.size(file) !in 1L..(3L * TITLE_LIMIT)) throw IOException("Invalid sketch title length")
        val title = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(file))).toString()
        if (validTitle(title) != title) throw IOException("Invalid sketch title")
        return title
    }

    private fun <T> io(done: (Result<T>) -> Unit, work: () -> T) {
        worker.execute {
            val result = try { Result.success(work()) } catch (e: Exception) { Result.failure(e) }
            main.post { done(result) }
        }
    }

    companion object {
        const val TITLE_LIMIT = 32
        private const val TITLE = "title"

        fun validTitle(input: String): String? = input.trim().takeIf {
            it.isNotEmpty() && it.length <= TITLE_LIMIT && it.none { c ->
                c.isISOControl() || c == '\u2028' || c == '\u2029'
            } && Charsets.UTF_8.newEncoder().canEncode(it)
        }

        fun parseId(input: String): UUID? = try {
            UUID.fromString(input).takeIf { it.toString() == input }
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
