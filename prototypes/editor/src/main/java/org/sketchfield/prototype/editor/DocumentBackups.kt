package org.sketchfield.prototype.editor

import android.content.ContentResolver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.sketchfield.prototype.backup.PortableBackup
import org.sketchfield.prototype.checkpoint.Draft0
import java.io.IOException
import java.util.concurrent.Executors

/** Main-thread requests. The worker holds only app context, fixed sheet identity, revision and
 * one temporary SAF grant. Provider latency does not occupy the private autosave worker. */
internal class DocumentBackups(private val app: EditorApplication) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "synthetic-backup") }
    var busy = false
        private set
    var notice: String? = null
        private set

    private fun read(uri: Uri) = app.contentResolver.openInputStream(uri) ?: throw IOException("No provider input")

    fun export(sheet: Sheet, revision: Long, uri: Uri) = transfer(uri, R.string.export_failed) {
        PortableBackup.export(app.sketchDirectory(sheet), revision, { read(uri) }, {
            app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("No provider output")
        })
        app.getString(R.string.export_ok, revision)
    }

    fun restore(uri: Uri) = transfer(uri, R.string.restore_failed) {
        val revision = PortableBackup.restore(app.sketchDirectory(Sheet.RECOVERED)) { read(uri) }
        app.getString(R.string.restore_ok, revision)
    }

    private fun transfer(uri: Uri, failure: Int, work: () -> String) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) { report(app.getString(R.string.picker_failed)); return }
        if (busy) { report(app.getString(R.string.backup_busy)); return }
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
                    is Draft0.UnsupportedVersion -> if (failure == R.string.restore_failed) R.string.backup_unsupported else failure
                    else -> failure
                })
            }
            // Never attach/switch an editor from an I/O callback. The current Activity can read
            // the same notice from its menu if it missed the toast (including across rotation).
            main.post { busy = false; report(result) }
        }
    }

    fun report(message: String) {
        notice = message
        Toast.makeText(app, message, Toast.LENGTH_LONG).show()
    }
}
