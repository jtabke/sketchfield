package org.sketchfield.prototype.editor

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.sketchfield.prototype.backup.PortableBackup
import org.sketchfield.prototype.checkpoint.Draft0
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.Executors

/** Main-thread requests. The worker holds only app context, fixed selection values and
 * one temporary SAF grant. Provider latency does not occupy the private autosave worker. */
internal class DocumentBackups(private val app: EditorApplication) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "synthetic-transfer") }
    var busy = false
        private set
    var notice: String? = null
        private set
    var restoringNamed = false
        private set
    // The list subscribes only while resumed. No provider task holds an Activity.
    val namedRestoreFinished = mutableSetOf<() -> Unit>()

    private fun read(uri: Uri) = app.contentResolver.openInputStream(uri) ?: throw IOException("No provider input")
    private fun write(uri: Uri) = app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("No provider output")

    fun export(sheet: Sheet, revision: Long, uri: Uri) = export(revision, uri) { app.sketchDirectory(sheet) }

    fun export(entry: Sketchbook.Entry, revision: Long, uri: Uri) {
        val book = app.sketchbook
        export(revision, uri) { book.publishedDirectory(entry) }
    }

    private fun export(revision: Long, uri: Uri, source: () -> Path) {
        transfer(uri, R.string.export_failed) {
            PortableBackup.export(source(), revision, { read(uri) }, { write(uri) })
            app.getString(R.string.export_ok, revision)
        }
    }

    fun exportView(entry: Sketchbook.Entry, revision: Long, region: ViewPng.Region, uri: Uri) {
        val book = app.sketchbook
        transfer(uri, R.string.png_export_failed) {
            // Read only the published file for the selected ID, not a session or a pending stage.
            val doc = PrototypeCheckpoint.recover(book.publishedDirectory(entry))
            if (doc == null || doc.revision != revision) throw PortableBackup.RevisionChanged()
            ViewPng.write(region, doc.snapshot(), { read(uri) }, { write(uri) })
            app.getString(R.string.png_export_ok, revision)
        }
    }

    fun restore(uri: Uri) {
        transfer(uri, R.string.restore_failed) {
            val revision = PortableBackup.restore(app.sketchDirectory(Sheet.RECOVERED)) { read(uri) }
            app.getString(R.string.restore_ok, revision)
        }
    }

    fun restoreNamed(title: String, uri: Uri) {
        val book = app.sketchbook
        val started = transfer(uri, R.string.sketchbook_restore_failed, finished = {
            restoringNamed = false
            namedRestoreFinished.toList().forEach { it() }
        }) {
            val snapshot = PortableBackup.readForRestore { read(uri) }
            book.publishRestored(title, snapshot)
            app.getString(R.string.sketchbook_restore_ok, snapshot.revision, title)
        }
        if (started) restoringNamed = true
    }

    private fun transfer(uri: Uri, failure: Int, finished: () -> Unit = {}, work: () -> String): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) { report(app.getString(R.string.picker_failed)); return false }
        if (busy) { report(app.getString(R.string.backup_busy)); return false }
        busy = true
        notice = app.getString(R.string.backup_busy)
        worker.execute {
            val result = try {
                work()
            } catch (e: Exception) {
                app.getString(when (e) {
                    is PortableBackup.RevisionChanged -> R.string.export_changed
                    is PortableBackup.NotEmpty -> R.string.export_not_empty
                    is PortableBackup.Occupied -> R.string.copy_occupied
                    is ViewPng.UnusableRegion -> R.string.png_region_unavailable
                    is Draft0.UnsupportedVersion -> when (failure) {
                        R.string.export_failed, R.string.png_export_failed -> failure
                        else -> R.string.backup_unsupported
                    }
                    else -> failure
                })
            }
            // Never attach/switch an editor from an I/O callback. The current Activity can read
            // the same notice from its menu if it missed the toast (including across rotation).
            main.post {
                busy = false
                report(result)
                finished()
            }
        }
        return true
    }

    fun report(message: String) {
        notice = message
        Toast.makeText(app, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        fun createPicker(revision: Long): Intent = picker(Intent.ACTION_CREATE_DOCUMENT, "application/octet-stream")
            .putExtra(Intent.EXTRA_TITLE, "synthetic-r$revision-${System.currentTimeMillis()}.sf-backup")

        fun createPngPicker(revision: Long): Intent = picker(Intent.ACTION_CREATE_DOCUMENT, ViewPng.MIME)
            .putExtra(Intent.EXTRA_TITLE, "synthetic-r$revision-${System.currentTimeMillis()}.png")

        fun openPicker(): Intent = picker(Intent.ACTION_OPEN_DOCUMENT, "*/*")

        private fun picker(action: String, mime: String): Intent = Intent(action)
            .setType(mime).addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    }
}
