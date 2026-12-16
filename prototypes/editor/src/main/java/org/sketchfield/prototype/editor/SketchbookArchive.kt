package org.sketchfield.prototype.editor

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.persistence.SketchbookArchiveManifest
import org.sketchfield.prototype.backup.PortableBackup
import org.sketchfield.prototype.checkpoint.Draft0

/**
 * Full-sketchbook `.zip` backup/restore and Syncthing-ready SAF sync-folder mirror.
 * Zero extra dependencies (uses standard java.util.zip and Android DocumentsContract).
 */
internal class SketchbookArchive(private val app: EditorApplication) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "sketchbook-archive") }
    private val prefs by lazy { app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    @Volatile var busy = false
        private set

    data class ExportSummary(val sketches: Int, val folders: Int)
    data class ImportSummary(val sketches: Int, val folders: Int)
    data class SyncSummary(val updated: Int, val unchanged: Int, val failed: Int)

    fun savedSyncTreeUri(): Uri? = prefs.getString(KEY_SYNC_TREE, null)?.let(Uri::parse)

    fun rememberSyncTree(uri: Uri) {
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            app.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {
            // Best-effort; some document providers grant ephemeral tree access.
        }
        prefs.edit().putString(KEY_SYNC_TREE, uri.toString()).apply()
    }

    fun exportZip(uri: Uri, done: (Result<ExportSummary>) -> Unit) = runTask(done) {
        val dump = app.sketchbook.captureFullArchiveSync()
        val folders = dump.folders.values.map {
            SketchbookArchiveManifest.FolderEntry(it.id.toString(), it.title, it.parent?.toString())
        }
        val entries = ArrayList<SketchbookArchiveManifest.SketchEntry>(dump.sketches.size)
        val out = app.contentResolver.openOutputStream(uri, "w") ?: throw IOException("Cannot open destination ZIP")
        out.use { raw ->
            ZipOutputStream(raw).use { zip ->
                for (item in dump.sketches) {
                    val stem = SketchbookArchiveManifest.safeFileStem(item.entry.title, item.entry.id.toString())
                    val relPath = "sketches/$stem.sf-backup"
                    val payload = ByteArrayOutputStream()
                    Draft0.write(item.snapshot, payload)
                    zip.putNextEntry(ZipEntry(relPath))
                    zip.write(payload.toByteArray())
                    zip.closeEntry()
                    entries.add(
                        SketchbookArchiveManifest.SketchEntry(
                            id = item.entry.id.toString(),
                            title = item.entry.title,
                            folderId = item.folder?.toString(),
                            pinned = item.pinned,
                            paperGridWire = item.paperGrid.wire,
                            modifiedAtMs = item.modifiedAtMs,
                            fileName = relPath,
                        ),
                    )
                }
                val manifest = SketchbookArchiveManifest.Manifest(
                    exportedAtMs = System.currentTimeMillis(),
                    folders = folders,
                    sketches = entries,
                )
                zip.putNextEntry(ZipEntry(MANIFEST_NAME))
                zip.write(SketchbookArchiveManifest.encode(manifest).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        ExportSummary(entries.size, folders.size)
    }

    fun importZip(uri: Uri, done: (Result<ImportSummary>) -> Unit) = runTask(done) {
        val input = app.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open archive ZIP")
        var manifestText: String? = null
        val payloads = LinkedHashMap<String, ByteArray>()
        var totalBytes = 0L
        input.use { raw ->
            ZipInputStream(raw).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (!entry.isDirectory) {
                        val name = entry.name.trimStart('/')
                        if (".." in name) throw IOException("Unsafe archive path: $name")
                        val bytes = readBounded(zip, MAX_ENTRY_BYTES)
                        totalBytes += bytes.size
                        if (totalBytes > MAX_ARCHIVE_BYTES) throw IOException("Archive exceeds size limit")
                        if (name == MANIFEST_NAME) {
                            manifestText = bytes.toString(Charsets.UTF_8)
                        } else if (name.endsWith(".sf-backup")) {
                            payloads[name] = bytes
                        }
                    }
                    zip.closeEntry()
                }
            }
        }
        val manifest = SketchbookArchiveManifest.decode(
            manifestText ?: throw IOException("Missing $MANIFEST_NAME in archive"),
        )
        // Validate every sketch payload before publishing anything to disk.
        val validated = ArrayList<Pair<SketchbookArchiveManifest.SketchEntry, org.sketchfield.core.document.StrokeDocument.Snapshot>>()
        for (record in manifest.sketches) {
            val bytes = payloads[record.fileName] ?: continue
            val snapshot = PortableBackup.readForRestore { ByteArrayInputStream(bytes) }
            ImageRaster.validate(snapshot.images)
            validated.add(record to snapshot)
        }
        if (validated.isEmpty()) throw IOException("No valid Sketchfield drawings found in archive")

        val folderMap = app.sketchbook.ensureFoldersForArchiveSync(manifest.folders)
        var imported = 0
        for ((record, snapshot) in validated) {
            val destFolder = record.folderId?.let(folderMap::get)
            val grid = PaperGrid.decode(record.paperGridWire)
            val title = Sketchbook.validTitle(record.title) ?: "Restored Sketch"
            app.sketchbook.publishArchivedSketchSync(
                title = title,
                snapshot = snapshot,
                folder = destFolder,
                grid = grid,
                pinned = record.pinned,
            )
            imported++
        }
        ImportSummary(imported, folderMap.size)
    }

    /** Mirror sketches incrementally into a user-selected SAF tree (e.g. a Syncthing-Fork folder). */
    fun syncToTree(treeUri: Uri, done: (Result<SyncSummary>) -> Unit) = runTask(done) {
        val resolver = app.contentResolver
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val existingByName = listTreeChildren(resolver, treeUri, treeDocId)
        val dump = app.sketchbook.captureFullArchiveSync()
        val folders = dump.folders.values.map {
            SketchbookArchiveManifest.FolderEntry(it.id.toString(), it.title, it.parent?.toString())
        }
        val manifestEntries = ArrayList<SketchbookArchiveManifest.SketchEntry>(dump.sketches.size)
        var updated = 0
        var unchanged = 0
        var failed = 0
        val editor = prefs.edit()

        for (item in dump.sketches) {
            val idStr = item.entry.id.toString()
            val fileName = "${SketchbookArchiveManifest.safeFileStem(item.entry.title, idStr)}.sf-backup"
            manifestEntries.add(
                SketchbookArchiveManifest.SketchEntry(
                    id = idStr,
                    title = item.entry.title,
                    folderId = item.folder?.toString(),
                    pinned = item.pinned,
                    paperGridWire = item.paperGrid.wire,
                    modifiedAtMs = item.modifiedAtMs,
                    fileName = fileName,
                ),
            )
            val stampKey = "$KEY_SYNC_STAMP_PREFIX$idStr"
            val lastSynced = prefs.getLong(stampKey, Long.MIN_VALUE)
            val existingUri = existingByName[fileName]
            if (existingUri != null && lastSynced == item.modifiedAtMs) {
                unchanged++
                continue
            }
            try {
                val targetUri = existingUri ?: createTreeDocument(resolver, treeUri, treeDocId, "application/octet-stream", fileName)
                val payload = ByteArrayOutputStream()
                Draft0.write(item.snapshot, payload)
                resolver.openOutputStream(targetUri, "wt")?.use { it.write(payload.toByteArray()) }
                    ?: throw IOException("Cannot write $fileName")
                editor.putLong(stampKey, item.modifiedAtMs)
                updated++
            } catch (_: Exception) {
                failed++
            }
        }
        // Always refresh the human-readable manifest in the sync folder.
        val manifest = SketchbookArchiveManifest.Manifest(
            exportedAtMs = System.currentTimeMillis(),
            folders = folders,
            sketches = manifestEntries,
        )
        val manifestUri = existingByName[MANIFEST_NAME]
            ?: createTreeDocument(resolver, treeUri, treeDocId, "application/json", MANIFEST_NAME)
        resolver.openOutputStream(manifestUri, "wt")?.use {
            it.write(SketchbookArchiveManifest.encode(manifest).toByteArray(Charsets.UTF_8))
        }
        editor.apply()
        SyncSummary(updated, unchanged, failed)
    }

    private fun listTreeChildren(resolver: ContentResolver, treeUri: Uri, parentDocId: String): Map<String, Uri> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        )
        val map = HashMap<String, Uri>()
        resolver.query(childrenUri, cols, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val docId = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                map[name] = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            }
        }
        return map
    }

    private fun createTreeDocument(
        resolver: ContentResolver,
        treeUri: Uri,
        parentDocId: String,
        mimeType: String,
        displayName: String,
    ): Uri {
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        return DocumentsContract.createDocument(resolver, parentUri, mimeType, displayName)
            ?: throw IOException("Could not create $displayName in sync folder")
    }

    private fun readBounded(input: ZipInputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            if (out.size() + n > maxBytes) throw IOException("Archive entry exceeds limit")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun <T> runTask(done: (Result<T>) -> Unit, work: () -> T) {
        if (busy) {
            done(Result.failure(IOException("Another archive or sync task is already running")))
            return
        }
        busy = true
        worker.execute {
            val result = try { Result.success(work()) }
            catch (e: Exception) { Result.failure(e) }
            main.post {
                busy = false
                done(result)
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "sketchbook-archive"
        private const val KEY_SYNC_TREE = "syncTreeUri"
        private const val KEY_SYNC_STAMP_PREFIX = "syncStamp_"
        private const val MANIFEST_NAME = "manifest.json"
        private const val MAX_ENTRY_BYTES = 32 * 1024 * 1024
        private const val MAX_ARCHIVE_BYTES = 256L * 1024 * 1024

        fun createArchivePicker(): Intent {
            val stamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
            return Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, "sketchfield-backup-$stamp.zip")
        }

        fun openArchivePicker(): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")

        fun openSyncFolderPicker(): Intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
                )
    }
}
