package org.sketchfield.prototype.editor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.text.Collator
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.sketchfield.core.canvas.PageFrame
import org.sketchfield.core.canvas.PageFrames
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.ViewBookmark
import org.sketchfield.core.canvas.ViewBookmarks
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.prototype.backup.PortableBackup
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint

/** The main thread owns the active session. One worker handles the list and private sketch files. */
internal class Sketchbook(private val app: EditorApplication) {
    // The fixed title filename is the publication and the backend discriminator. If the
    // SQLite file is missing, its published entry is still SQLite; never try a blank checkpoint.
    enum class Storage(val titleFile: String, val dataFile: String) {
        CHECKPOINT("title", PrototypeCheckpoint.NAME),
        SQLITE("title.sqlite-v1", "sheet.db"),
    }

    enum class Order { NAME_ASC, NAME_DESC, RECENT }
    sealed interface Item
    data class Entry(val id: UUID, val title: String, val storage: Storage)
    data class Row(
        val entry: Entry,
        val pinned: Boolean,
        val folder: UUID?,
        val inkModifiedAt: Long,
        val paperGrid: PaperGrid = PaperGrid.NONE,
    ) : Item
    data class ProjectHeading(val folder: UUID?) : Item
    data class Listing(val folder: UUID?, val allDrawings: Boolean, val folders: Map<UUID, SketchFolders.Folder>,
        val rows: List<Item>) {
        fun project(id: UUID?): UUID? = generateSequence(id) { folders[it]?.parent }
            .take(folders.size).lastOrNull()

        fun path(id: UUID?, excluding: UUID? = null): String {
            val parts = mutableListOf<String>()
            var parent = id
            val seen = hashSetOf<UUID>()
            while (parent != null && parent != excluding && seen.add(parent)) {
                val folder = folders[parent] ?: break
                parts.add(folder.title)
                parent = folder.parent
            }
            return parts.asReversed().joinToString(" / ")
        }
    }

    private inner class Active(val entry: Entry) {
        // Only the immutable ID selects the directory. Even resolving noBackupFilesDir can
        // touch disk, so access this value only on the worker.
        private val directory by lazy(LazyThreadSafetyMode.NONE) { entryDirectory(entry) }
        var lastView: Viewport.Center? = null
            private set
        var paperGrid: PaperGrid = PaperGrid.NONE
            private set
        var bookmarks: List<ViewBookmark> = emptyList()
            private set
        var pageFrames: List<PageFrame> = emptyList()
            private set

        private var sqlite: SqliteStrokeStore? = null // Worker-owned, from recovery through release.

        val session = EditorSession(Executor { main.post(it) }, worker,
            recover = {
                checkPublication(directory, entry)
                val document = when (entry.storage) {
                    Storage.CHECKPOINT -> PrototypeCheckpoint.recover(directory)?.also { ImageRaster.prepare(it.images) }
                    Storage.SQLITE -> openSqlite()
                }
                val view = readLastView(directory)
                val grid = readPaperGrid(directory)
                val savedViews = readBookmarks(directory)
                val savedFrames = readPageFrames(directory)
                // Publish UI metadata to main before the session publishes the editable document.
                main.post { lastView = view; paperGrid = grid; bookmarks = savedViews; pageFrames = savedFrames }
                document
            },
            trial = if (entry.storage == Storage.SQLITE) {
                EditorSession.DeltaTrial(maxEdits = 128, maxBytes = SqliteStrokeStore.MAX_PENDING_BYTES) { prefix ->
                    checkNotNull(sqlite).publish(prefix).revision
                }
            } else null,
            revisionZeroIsNew = entry.storage == Storage.SQLITE,
            save = { base, snapshot -> PrototypeCheckpoint.save(directory, base, snapshot) },
        )

        private fun openSqlite(): StrokeDocument {
            check(sqlite == null)
            val store = SqliteStrokeStore.openSketch(sqliteFile(directory))
            try {
                return store.readOnWriter().first.also {
                    ImageRaster.prepare(it.images)
                    sqlite = store
                }
            } catch (failure: Throwable) {
                runCatching { store.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }

        fun captureSqlite(revision: Long) = sqlite?.captureBackup(revision)

        fun close() {
            if (entry.storage == Storage.SQLITE) worker.execute {
                sqlite?.close()
                sqlite = null
            }
        }

        fun rememberBookmarks(next: List<ViewBookmark>) {
            bookmarks = next
            val copy = next.toList()
            worker.execute {
                try { writeBookmarks(directory, copy) } catch (_: Exception) { }
            }
        }

        fun rememberPageFrames(next: List<PageFrame>) {
            pageFrames = next
            val copy = next.toList()
            worker.execute {
                try { writePageFrames(directory, copy) } catch (_: Exception) { }
            }
        }

        fun rememberPaperGrid(grid: PaperGrid) {
            if (grid == paperGrid) return
            paperGrid = grid
            worker.execute {
                try { writePaperGrid(directory, grid) } catch (_: Exception) { }
            }
        }

        fun rememberView(view: Viewport.Center) {
            if (view == lastView) return
            worker.execute {
                try {
                    writeLastView(directory, view)
                } catch (_: Exception) {
                    // Best effort. A failed view write does not affect ink or the previous view.
                }
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "sketchbook-preview") }
    private var active: Active? = null
    private var changingEntry = false

    private fun root() = app.noBackupFilesDir.toPath().resolve("sketchbook-preview")

    private fun folders() = SketchFolders(root())

    fun list(requested: UUID?, allDrawings: Boolean, order: Order, groupByProject: Boolean, query: String,
        done: (Result<Listing>) -> Unit) = io(done) {
        val index = folders()
        val folders = index.all().let { all ->
            all.mapValues { (_, folder) -> if (folder.parent in all) folder else folder.copy(parent = null) }
        }
        val current = if (allDrawings) null else requested?.takeIf { it in folders }
        val scope = Listing(current, allDrawings, folders, emptyList())
        val terms = query.lowercase(Locale.ROOT).split(Regex("[/\\s]+")).filter { it.isNotEmpty() }
        val paths = hashMapOf<UUID?, String>()
        val names = Collator.getInstance()
        val byName = compareBy<Row, String>(names) { it.entry.title }
        val ordering = when (order) {
            Order.NAME_ASC -> byName
            Order.NAME_DESC -> byName.reversed()
            Order.RECENT -> compareByDescending<Row> { it.inkModifiedAt }.then(byName)
        }
        val sketches = Files.newDirectoryStream(Files.createDirectories(root())).use { slots ->
            slots.mapNotNull { directory ->
                val id = parseId(directory.fileName.toString()) ?: return@mapNotNull null
                try {
                    val folder = index.membership(directory)?.takeIf { it in folders }
                    if (!allDrawings && current != folder) return@mapNotNull null
                    val entry = readEntry(directory, id)
                    if (terms.isNotEmpty()) {
                        val path = paths.getOrPut(folder) {
                            (if (folder == null) app.getString(R.string.sketchbook_root) else scope.path(folder))
                                .lowercase(Locale.ROOT)
                        }
                        val title = entry.title.lowercase(Locale.ROOT)
                        if (!terms.all { it in title || it in path }) return@mapNotNull null
                    }
                    val stamp = inkModifiedAt(directory.resolve(entry.storage.dataFile))
                    val grid = readPaperGrid(directory)
                    Row(entry, Files.isRegularFile(directory.resolve(PINNED)), folder, stamp, grid)
                } catch (_: NoSuchFileException) {
                    null // An interrupted New or Restore never published a title.
                }
            }.sortedWith(compareByDescending<Row> { it.pinned }.then(ordering).thenBy { it.entry.id })
        }
        val children = if (allDrawings) emptyList() else folders.values.filter { folder ->
            folder.parent == current && (terms.isEmpty() || terms.all { it in folder.title.lowercase(Locale.ROOT) })
        }.sortedWith(compareBy(names) { it.title })
        val listing = scope.copy(rows = children + sketches)
        if (!allDrawings || !groupByProject) listing else {
            // groupBy preserves the selected order inside each project, including its pins.
            val groups = sketches.groupBy { listing.project(it.folder) }
            val projects = groups.keys.sortedWith(compareBy<UUID?> { it == null }
                .then(compareBy(names) { folders[it]?.title.orEmpty() }))
            listing.copy(rows = projects.flatMap { listOf(ProjectHeading(it)) + groups.getValue(it) })
        }
    }

    // Use the ink file, not the title, folder marker or remembered view. No database is
    // opened for sorting and no extra work is added to the stroke save path.
    private fun inkModifiedAt(file: Path): Long = try {
        Files.getLastModifiedTime(file).toMillis()
    } catch (_: IOException) { Long.MIN_VALUE }

    fun create(
        title: String,
        folder: UUID?,
        grid: PaperGrid = PaperGrid.NONE,
        done: (Result<Entry>) -> Unit,
    ) = io(done) {
        publish(title, StrokeDocument().snapshot(), folder = folder, grid = grid)
    }

    fun createFolder(title: String, parent: UUID?, done: (Result<Unit>) -> Unit) = changeEntry(done) {
        folders().create(title, parent)
    }

    fun renameFolder(folder: SketchFolders.Folder, title: String, done: (Result<Unit>) -> Unit) = changeEntry(done) {
        folders().rename(folder.id, title)
    }

    fun moveFolder(folder: SketchFolders.Folder, targetParent: UUID?, done: (Result<Unit>) -> Unit) = changeEntry(done) {
        folders().move(folder.id, targetParent)
    }

    fun deleteFolder(folder: SketchFolders.Folder, done: (Result<Unit>) -> Unit) = changeEntry(done) {
        val dirs = ArrayList<Path>()
        val rootDir = root()
        if (Files.isDirectory(rootDir)) {
            Files.newDirectoryStream(rootDir).use { stream ->
                for (path in stream) if (parseId(path.fileName.toString()) != null) dirs.add(path)
            }
        }
        folders().delete(folder.id, dirs)
    }

    fun delete(entry: Entry, done: (Result<Unit>) -> Unit): Boolean = changeEntry(done) {
        val directory = publishedDirectory(entry)
        // Remove the publication title first so the sketch vanishes atomically even if cleanup is interrupted.
        Files.delete(directory.resolve(entry.storage.titleFile))
        directory.toFile().deleteRecursively()
    }

    fun deleteMany(entries: List<Entry>, done: (Result<Unit>) -> Unit): Boolean = changeEntry(done) {
        for (entry in entries) {
            val directory = publishedDirectory(entry)
            Files.delete(directory.resolve(entry.storage.titleFile))
            directory.toFile().deleteRecursively()
        }
    }

    fun move(entry: Entry, target: UUID?, done: (Result<Unit>) -> Unit) = changeEntry(done) {
        folders().assign(publishedDirectory(entry), target)
    }

    fun moveMany(entries: List<Entry>, target: UUID?, done: (Result<Unit>) -> Unit): Boolean = changeEntry(done) {
        val index = folders()
        for (entry in entries) index.assign(publishedDirectory(entry), target)
    }

    // A paused editor can still own a picker, and a transfer can outlive its editor.
    // Keep their fixed Entry valid until release and transfer completion.
    fun rename(entry: Entry, title: String, done: (Result<Unit>) -> Unit): Boolean = changeEntry(done) {
        writeTitleAtomically(entry, title)
    }

    /** Safely rename the currently open named sketch in place without disrupting its live data session. */
    fun renameActive(entry: Entry, title: String, done: (Result<String>) -> Unit): Boolean {
        if (active?.entry?.id != entry.id || app.backups.busy || changingEntry) return false
        val valid = validTitle(title) ?: return false
        changingEntry = true
        io({ result ->
            changingEntry = false
            done(result)
        }) {
            writeTitleAtomically(entry, valid)
            valid
        }
        return true
    }

    private fun writeTitleAtomically(entry: Entry, title: String) {
        require(validTitle(title) == title)
        val directory = publishedDirectory(entry)
        val target = directory.resolve(entry.storage.titleFile)
        val stage = directory.resolve("${entry.storage.titleFile}.pending")
        try {
            Files.write(stage, title.toByteArray(Charsets.UTF_8))
            Files.move(stage, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(stage) }
            throw e
        }
    }

    fun duplicate(entry: Entry, title: String, done: (Result<Entry>) -> Unit): Boolean = changeEntry(done) {
        require(validTitle(title) == title)
        val directory = publishedDirectory(entry)
        // Read a committed snapshot via the source backend. Never clone a live DB or its WAL files.
        val folder = folders().let { index -> index.membership(directory)?.takeIf { it in index.all() } }
        publish(
            title,
            readCommitted(directory, entry).snapshot(),
            readLastView(directory),
            folder,
            readPaperGrid(directory),
            readBookmarks(directory),
            readPageFrames(directory),
        )
    }

    fun createFromTemplate(
        entry: Entry,
        title: String,
        destinationFolder: UUID?,
        keepOnlyLockedLayers: Boolean,
        done: (Result<Entry>) -> Unit,
    ): Boolean = changeEntry(done) {
        require(validTitle(title) == title)
        val directory = publishedDirectory(entry)
        val folder = destinationFolder?.takeIf { it in folders().all() }
            ?: folders().let { index -> index.membership(directory)?.takeIf { it in index.all() } }
        publish(
            title,
            readCommitted(directory, entry).templateSnapshot(keepOnlyLockedLayers),
            readLastView(directory),
            folder,
            readPaperGrid(directory),
            readBookmarks(directory),
            readPageFrames(directory),
        )
    }

    fun setPinned(entry: Entry, pinned: Boolean, done: (Result<Unit>) -> Unit): Boolean = changeEntry(done) {
        val marker = publishedDirectory(entry).resolve(PINNED)
        if (pinned) {
            if (!Files.isRegularFile(marker)) Files.createFile(marker)
        } else Files.deleteIfExists(marker)
    }

    private fun <T> changeEntry(done: (Result<T>) -> Unit, work: () -> T): Boolean {
        if (active != null || app.backups.busy || changingEntry) return false
        changingEntry = true
        io({ result ->
            changingEntry = false
            done(result)
        }, work)
        return true
    }

    // Called only with the owned snapshot from a validated, closed provider stream.
    fun publishRestored(title: String, snapshot: StrokeDocument.Snapshot, folder: UUID?, done: (Result<Entry>) -> Unit) =
        io(done) { publish(title, snapshot, folder = folder) }

    data class ArchivedSketch(
        val entry: Entry,
        val snapshot: StrokeDocument.Snapshot,
        val folder: UUID?,
        val pinned: Boolean,
        val paperGrid: PaperGrid,
        val modifiedAtMs: Long,
    )

    data class ArchiveDump(
        val folders: Map<UUID, SketchFolders.Folder>,
        val sketches: List<ArchivedSketch>,
    )

    /** Worker-thread only: read every published sketch's committed snapshot for full-archive export or sync. */
    fun captureFullArchiveSync(): ArchiveDump {
        val index = folders()
        val allFolders = index.all().let { all ->
            all.mapValues { (_, f) -> if (f.parent in all) f else f.copy(parent = null) }
        }
        val rootDir = Files.createDirectories(root())
        val out = ArrayList<ArchivedSketch>()
        Files.newDirectoryStream(rootDir).use { slots ->
            for (directory in slots) {
                val id = parseId(directory.fileName.toString()) ?: continue
                val entry = try { readEntry(directory, id) } catch (_: Exception) { continue }
                val snapshot = try { readCommitted(directory, entry).snapshot() } catch (_: Exception) { continue }
                val folder = index.membership(directory)?.takeIf { it in allFolders }
                val pinned = Files.isRegularFile(directory.resolve(PINNED))
                val grid = readPaperGrid(directory)
                val mtime = inkModifiedAt(directory.resolve(entry.storage.dataFile))
                out.add(ArchivedSketch(entry, snapshot, folder, pinned, grid, mtime))
            }
        }
        return ArchiveDump(allFolders, out)
    }

    /** Worker-thread only: ensure archived folders exist (deduplicating by title+parent) and map old IDs -> local UUIDs. */
    fun ensureFoldersForArchiveSync(
        entries: List<org.sketchfield.core.persistence.SketchbookArchiveManifest.FolderEntry>,
    ): Map<String, UUID> {
        val index = folders()
        val idMap = LinkedHashMap<String, UUID>()
        val remaining = ArrayList(entries)
        var progress = true
        while (remaining.isNotEmpty() && progress) {
            progress = false
            val iter = remaining.iterator()
            while (iter.hasNext()) {
                val f = iter.next()
                val parentLocal: UUID? = if (f.parentId == null) null else idMap[f.parentId] ?: continue
                val existing = index.all().values.firstOrNull {
                    it.parent == parentLocal && it.title.equals(f.title, ignoreCase = true)
                }
                val localId = if (existing != null) {
                    existing.id
                } else {
                    val valid = SketchFolders.validTitle(f.title) ?: "Restored Folder"
                    index.create(valid, parentLocal)
                    index.all().values.first { it.parent == parentLocal && it.title.equals(valid, ignoreCase = true) }.id
                }
                idMap[f.id] = localId
                iter.remove()
                progress = true
            }
        }
        return idMap
    }

    /** Worker-thread only: publish one validated sketch from a full archive or sync folder without overwriting existing sketches. */
    fun publishArchivedSketchSync(
        title: String,
        snapshot: StrokeDocument.Snapshot,
        folder: UUID?,
        grid: PaperGrid,
        pinned: Boolean,
        fixedId: UUID? = null,
        modifiedAtMs: Long? = null,
    ): Entry {
        require(validTitle(title) == title)
        val id = fixedId?.takeUnless { Files.exists(root().resolve(it.toString())) } ?: UUID.randomUUID()
        val entry = Entry(id, title, Storage.SQLITE)
        val directory = Files.createDirectory(Files.createDirectories(root()).resolve(entry.id.toString()))
        try {
            val db = sqliteFile(directory)
            SqliteStrokeStore.seedSketch(db, snapshot)
            if (modifiedAtMs != null && modifiedAtMs > 0L) db.setLastModified(modifiedAtMs)
            if (grid != PaperGrid.NONE) writePaperGrid(directory, grid)
            if (folder != null) folders().assign(directory, folder)
            if (pinned) {
                val marker = directory.resolve(PINNED)
                if (!Files.isRegularFile(marker)) Files.createFile(marker)
            }
            val name = entry.storage.titleFile
            val stage = Files.write(directory.resolve("$name.pending"), title.toByteArray(Charsets.UTF_8), CREATE_NEW, WRITE)
            Files.move(stage, directory.resolve(name), ATOMIC_MOVE)
            return entry
        } catch (e: Exception) {
            runCatching { directory.toFile().deleteRecursively() }
            throw e
        }
    }

    /** Worker-thread only: atomically update an idle local sketch from a newer remote sync copy. */
    fun replaceSyncedSketchSync(
        entry: Entry,
        snapshot: StrokeDocument.Snapshot,
        folder: UUID?,
        grid: PaperGrid,
        pinned: Boolean,
        modifiedAtMs: Long,
    ): Boolean {
        if (active?.entry?.id == entry.id) return false
        val directory = publishedDirectory(entry)
        val dbFile = sqliteFile(directory)
        val stageFile = directory.resolve("${Storage.SQLITE.dataFile}.sync-pending").toFile()
        try {
            if (stageFile.exists()) stageFile.delete()
            SqliteStrokeStore.seedSketch(stageFile, snapshot)
            Files.deleteIfExists(directory.resolve("${Storage.SQLITE.dataFile}-wal"))
            Files.deleteIfExists(directory.resolve("${Storage.SQLITE.dataFile}-shm"))
            Files.move(stageFile.toPath(), dbFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            if (modifiedAtMs > 0L) dbFile.setLastModified(modifiedAtMs)
            writePaperGrid(directory, grid)
            if (folder != null) folders().assign(directory, folder)
            val marker = directory.resolve(PINNED)
            if (pinned) {
                if (!Files.isRegularFile(marker)) Files.createFile(marker)
            } else {
                Files.deleteIfExists(marker)
            }
            Files.deleteIfExists(directory.resolve(PREVIEW_PNG))
            Files.deleteIfExists(directory.resolve(PREVIEW_META))
            return true
        } catch (e: Exception) {
            runCatching { stageFile.delete() }
            throw e
        }
    }

    fun preview(entry: Entry, done: (Result<Bitmap>) -> Unit) = io(done) {
        try {
            val directory = publishedDirectory(entry)
            val stamp = previewStamp(directory.resolve(entry.storage.dataFile))
            if (stamp != null) readCachedPreview(directory, stamp)?.let { return@io it }
            val rendered = SketchPreview.render(readCommitted(directory, entry))
            if (stamp != null) writeCachedPreview(directory, stamp, rendered)
            rendered
        } catch (e: OutOfMemoryError) { throw IOException("Could not allocate sketch preview", e) }
    }

    private fun previewStamp(dataFile: Path): String? = try {
        "${Files.getLastModifiedTime(dataFile).toMillis()}:${Files.size(dataFile)}"
    } catch (_: IOException) { null }

    private fun readCachedPreview(directory: Path, expectedStamp: String): Bitmap? = try {
        val meta = directory.resolve(PREVIEW_META)
        val png = directory.resolve(PREVIEW_PNG)
        if (!Files.isRegularFile(meta) || !Files.isRegularFile(png)) null
        else if (Files.readAllBytes(meta).toString(Charsets.UTF_8) != expectedStamp) null
        else BitmapFactory.decodeFile(png.toFile().path)
    } catch (_: Exception) { null }

    private fun writeCachedPreview(directory: Path, stamp: String, bitmap: Bitmap) {
        val pngStage = directory.resolve("$PREVIEW_PNG.pending")
        val metaStage = directory.resolve("$PREVIEW_META.pending")
        try {
            Files.newOutputStream(pngStage).use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) return
            }
            Files.move(pngStage, directory.resolve(PREVIEW_PNG), ATOMIC_MOVE, REPLACE_EXISTING)
            Files.write(metaStage, stamp.toByteArray(Charsets.UTF_8))
            Files.move(metaStage, directory.resolve(PREVIEW_META), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: Exception) {
            runCatching { Files.deleteIfExists(pngStage) }
            runCatching { Files.deleteIfExists(metaStage) }
        }
    }

    private fun readCommitted(directory: Path, entry: Entry) = when (entry.storage) {
        Storage.CHECKPOINT -> checkNotNull(PrototypeCheckpoint.recover(directory))
        Storage.SQLITE -> SqliteStrokeStore.openSketch(sqliteFile(directory)).use { it.readOnWriter().first }
    }

    private fun publish(
        title: String,
        snapshot: StrokeDocument.Snapshot,
        view: Viewport.Center? = null,
        folder: UUID? = null,
        grid: PaperGrid = PaperGrid.NONE,
        bookmarks: List<ViewBookmark> = emptyList(),
        pageFrames: List<PageFrame> = emptyList(),
    ): Entry {
        require(validTitle(title) == title)
        val entry = Entry(UUID.randomUUID(), title, Storage.SQLITE)
        val directory = Files.createDirectory(Files.createDirectories(root()).resolve(entry.id.toString()))
        try {
            SqliteStrokeStore.seedSketch(sqliteFile(directory), snapshot)
            if (view != null) writeLastView(directory, view)
            if (grid != PaperGrid.NONE) writePaperGrid(directory, grid)
            if (bookmarks.isNotEmpty()) writeBookmarks(directory, bookmarks)
            if (pageFrames.isNotEmpty()) writePageFrames(directory, pageFrames)
            if (folder != null) folders().assign(directory, folder)
            // Publish only after the new DB and its metadata are complete.
            val name = entry.storage.titleFile
            val stage = Files.write(directory.resolve("$name.pending"), title.toByteArray(Charsets.UTF_8), CREATE_NEW, WRITE)
            Files.move(stage, directory.resolve(name), ATOMIC_MOVE)
            return entry
        } catch (e: Exception) {
            // This invocation owns the fresh UUID directory. Never clean up the source sketch.
            runCatching { directory.toFile().deleteRecursively() }
            throw e
        }
    }

    fun captureSaved(entry: Entry, revision: Long, done: (Result<StrokeDocument.Snapshot>) -> Unit) {
        val owner = active?.takeIf { it.entry == entry }
        // Capture is queued before any later release. The snapshot has no handle, cursor or
        // main-thread document. A picker result after process death may precede editor resume.
        io(done) {
            val directory = publishedDirectory(entry)
            when (entry.storage) {
                Storage.CHECKPOINT -> PortableBackup.captureSaved(directory, revision)
                Storage.SQLITE -> owner?.captureSqlite(revision)
                    ?: SqliteStrokeStore.openSketch(sqliteFile(directory)).use { it.captureBackup(revision) }
            }
        }
    }

    // Worker only. Validate the fixed entry, not whichever sheet is on screen now.
    fun publishedDirectory(entry: Entry): Path = entryDirectory(entry).also { checkPublication(it, entry) }

    private fun entryDirectory(entry: Entry) = root().resolve(entry.id.toString())
    private fun sqliteFile(directory: Path) = directory.resolve(Storage.SQLITE.dataFile).toFile()

    private fun readEntry(directory: Path, id: UUID): Entry = try {
        Entry(id, readTitle(directory.resolve(Storage.SQLITE.titleFile)), Storage.SQLITE)
    } catch (_: NoSuchFileException) {
        Entry(id, readTitle(directory.resolve(Storage.CHECKPOINT.titleFile)), Storage.CHECKPOINT)
    }

    private fun checkPublication(directory: Path, entry: Entry) {
        if (readEntry(directory, entry.id) != entry) throw IOException("Sketch publication changed")
    }

    fun open(entry: Entry): EditorSession? {
        if (changingEntry) return null
        // Only a deliberate return releases ownership. Detach also happens for pickers.
        active?.let { return if (it.entry == entry) it.session else null }
        return Active(entry).also { active = it }.session
    }

    fun lastView(entry: Entry): Viewport.Center? = active?.takeIf { it.entry == entry }?.lastView

    fun paperGrid(entry: Entry): PaperGrid = active?.takeIf { it.entry == entry }?.paperGrid ?: PaperGrid.NONE

    fun setPaperGrid(entry: Entry, grid: PaperGrid) {
        active?.takeIf { it.entry == entry }?.rememberPaperGrid(grid)
    }

    fun bookmarks(entry: Entry): List<ViewBookmark> = active?.takeIf { it.entry == entry }?.bookmarks ?: emptyList()

    fun setBookmarks(entry: Entry, next: List<ViewBookmark>) {
        active?.takeIf { it.entry == entry }?.rememberBookmarks(next)
    }

    fun pageFrames(entry: Entry): List<PageFrame> = active?.takeIf { it.entry == entry }?.pageFrames ?: emptyList()

    fun setPageFrames(entry: Entry, next: List<PageFrame>) {
        active?.takeIf { it.entry == entry }?.rememberPageFrames(next)
    }

    fun release(entry: Entry, lastView: Viewport.Center?) {
        val current = active ?: return
        if (current.entry == entry && current.session.canRelease) {
            lastView?.let(current::rememberView)
            current.close() // Queue before the list can submit another open.
            active = null
        }
    }

    private fun writeBookmarks(directory: Path, bookmarks: List<ViewBookmark>) {
        val stage = directory.resolve("$BOOKMARKS.pending")
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { ViewBookmarks.encode(bookmarks, it) }
        Files.write(stage, bytes.toByteArray())
        Files.move(stage, directory.resolve(BOOKMARKS), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private fun readBookmarks(directory: Path): List<ViewBookmark> = try {
        DataInputStream(Files.newInputStream(directory.resolve(BOOKMARKS))).use { ViewBookmarks.decode(it) }
    } catch (_: Exception) { emptyList() }

    private fun writePageFrames(directory: Path, frames: List<PageFrame>) {
        val stage = directory.resolve("$PAGE_FRAMES.pending")
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { PageFrames.encode(frames, it) }
        Files.write(stage, bytes.toByteArray())
        Files.move(stage, directory.resolve(PAGE_FRAMES), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private fun readPageFrames(directory: Path): List<PageFrame> = try {
        DataInputStream(Files.newInputStream(directory.resolve(PAGE_FRAMES))).use { PageFrames.decode(it) }
    } catch (_: Exception) { emptyList() }

    private fun writePaperGrid(directory: Path, grid: PaperGrid) {
        val stage = directory.resolve("$PAPER_GRID.pending")
        Files.write(stage, byteArrayOf(grid.wire.toByte()))
        Files.move(stage, directory.resolve(PAPER_GRID), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private fun readPaperGrid(directory: Path): PaperGrid = try {
        val bytes = Files.readAllBytes(directory.resolve(PAPER_GRID))
        if (bytes.size == 1) PaperGrid.decode(bytes[0].toInt() and 0xFF) else PaperGrid.NONE
    } catch (_: Exception) { PaperGrid.NONE }

    private fun writeLastView(directory: Path, view: Viewport.Center) {
        val stage = directory.resolve("$LAST_VIEW.pending")
        val bytes = ByteBuffer.allocate(4 * Double.SIZE_BYTES)
            .putDouble(view.x).putDouble(view.y).putDouble(view.scale).putDouble(view.angle).array()
        Files.write(stage, bytes)
        Files.move(stage, directory.resolve(LAST_VIEW), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    // Optional local state, never part of the checkpoint or a portable backup.
    private fun readLastView(directory: Path): Viewport.Center? = try {
        DataInputStream(Files.newInputStream(directory.resolve(LAST_VIEW))).use { input ->
            val view = Viewport.Center(input.readDouble(), input.readDouble(), input.readDouble())
            when (input.available()) {
                0 -> view // Earlier local view record.
                Double.SIZE_BYTES -> view.copy(angle = input.readDouble())
                else -> null
            }
        }
    } catch (_: Exception) {
        null // Missing, unreadable or truncated. Use the default camera.
    }

    private fun readTitle(file: Path): String {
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
        private const val LAST_VIEW = "last-view"
        private const val PAPER_GRID = "paper-grid"
        private const val BOOKMARKS = "view-bookmarks"
        private const val PAGE_FRAMES = "page-frames"
        private const val PREVIEW_PNG = "preview-cache.png"
        private const val PREVIEW_META = "preview-cache.meta"
        private const val PINNED = "pinned"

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
