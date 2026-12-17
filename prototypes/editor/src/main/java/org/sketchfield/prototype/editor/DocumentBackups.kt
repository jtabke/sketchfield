package org.sketchfield.prototype.editor

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.SvgExport
import org.sketchfield.prototype.backup.PortableBackup
import org.sketchfield.prototype.checkpoint.Draft0
import java.io.IOException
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

    fun export(sheet: Sheet, revision: Long, uri: Uri) {
        transfer(uri, R.string.export_failed) {
            encodeBackup(PortableBackup.captureSaved(app.sketchDirectory(sheet), revision), uri)
        }
    }

    fun export(entry: Sketchbook.Entry, revision: Long, uri: Uri) {
        captureAndTransfer(entry, revision, uri, R.string.export_failed) { encodeBackup(it, uri) }
    }

    private fun encodeBackup(snapshot: StrokeDocument.Snapshot, uri: Uri): String {
        PortableBackup.export(snapshot, { read(uri) }, { write(uri) })
        return app.getString(R.string.export_ok, snapshot.revision)
    }

    fun exportView(
        entry: Sketchbook.Entry,
        revision: Long,
        region: ViewPng.Region?,
        uri: Uri,
        entireCanvas: Boolean = false,
        transparentBackground: Boolean = false,
        paperGrid: PaperGrid = PaperGrid.NONE,
    ) {
        captureAndTransfer(entry, revision, uri, R.string.png_export_failed) { snapshot ->
            val target = if (entireCanvas) ViewPng.Region.forEntireCanvas(snapshot) ?: region else region
            if (target == null) throw ViewPng.UnusableRegion()
            ViewPng.write(target, snapshot, { read(uri) }, { write(uri) }, transparentBackground, paperGrid)
            app.getString(R.string.png_export_ok, snapshot.revision)
        }
    }

    fun exportSvg(
        entry: Sketchbook.Entry,
        revision: Long,
        uri: Uri,
        transparentBackground: Boolean = false,
        paperGrid: PaperGrid = PaperGrid.NONE,
        customBounds: InkBounds? = null,
    ) {
        captureAndTransfer(entry, revision, uri, R.string.svg_export_failed) { snapshot ->
            if (read(uri).use { it.read() } != -1) throw PortableBackup.NotEmpty()
            val options = SvgExport.Options(
                transparentBackground = transparentBackground,
                paperGrid = paperGrid,
                customBounds = customBounds,
            )
            write(uri).bufferedWriter(Charsets.UTF_8).use { writer -> SvgExport.write(snapshot, writer, options) }
            app.getString(R.string.svg_export_ok, snapshot.revision)
        }
    }

    fun exportViewPdf(
        entry: Sketchbook.Entry,
        revision: Long,
        region: ViewPng.Region?,
        uri: Uri,
        entireCanvas: Boolean = false,
        paperGrid: PaperGrid = PaperGrid.NONE,
    ) {
        captureAndTransfer(entry, revision, uri, R.string.pdf_export_failed) { snapshot ->
            val target = if (entireCanvas) ViewPng.Region.forEntireCanvas(snapshot) ?: region else region
            if (target == null) throw ViewPng.UnusableRegion()
            ViewPdf.write(target, snapshot, { read(uri) }, { write(uri) }, paperGrid)
            app.getString(R.string.pdf_export_ok, snapshot.revision)
        }
    }

    fun exportFramesPdf(
        entry: Sketchbook.Entry,
        revision: Long,
        frames: List<org.sketchfield.core.canvas.PageFrame>,
        uri: Uri,
        paperGrid: PaperGrid = PaperGrid.NONE,
    ) {
        captureAndTransfer(entry, revision, uri, R.string.pdf_export_failed) { snapshot ->
            ViewPdf.writeFrames(frames, snapshot, { read(uri) }, { write(uri) }, paperGrid)
            app.getString(R.string.pdf_frames_export_ok, frames.size)
        }
    }

    private fun captureAndTransfer(
        entry: Sketchbook.Entry, revision: Long, uri: Uri, failure: Int,
        encode: (StrokeDocument.Snapshot) -> String,
    ) {
        if (!begin(uri)) return
        app.sketchbook.captureSaved(entry, revision) { saved ->
            // The storage worker is finished before we encode or access the provider.
            onWorker({ encode(saved.getOrThrow()) }) { finish(it, failure) }
        }
    }

    fun restore(uri: Uri) {
        transfer(uri, R.string.restore_failed) {
            val revision = PortableBackup.restore(app.sketchDirectory(Sheet.RECOVERED),
                validate = { ImageRaster.validate(it.images) }) { read(uri) }
            app.getString(R.string.restore_ok, revision)
        }
    }

    fun restoreNamed(title: String, uri: Uri, folder: java.util.UUID? = null) {
        if (!begin(uri)) return
        restoringNamed = true
        fun complete(result: Result<String>) {
            finish(result, R.string.sketchbook_restore_failed)
            restoringNamed = false
            namedRestoreFinished.toList().forEach { it() }
        }
        onWorker({ PortableBackup.readForRestore { read(uri) }.also { ImageRaster.validate(it.images) } }) { loaded ->
            loaded.onSuccess { snapshot ->
                app.sketchbook.publishRestored(title, snapshot, folder) { published ->
                    complete(published.map { app.getString(R.string.sketchbook_restore_ok, snapshot.revision, it.title) })
                }
            }.onFailure { complete(Result.failure(it)) }
        }
    }

    private fun transfer(uri: Uri, failure: Int, work: () -> String) {
        if (begin(uri)) onWorker(work) { finish(it, failure) }
    }

    private fun begin(uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) { report(app.getString(R.string.picker_failed)); return false }
        if (busy) { report(app.getString(R.string.backup_busy)); return false }
        busy = true
        notice = app.getString(R.string.backup_busy)
        return true
    }

    private fun <T> onWorker(work: () -> T, done: (Result<T>) -> Unit) {
        worker.execute {
            val result = try { Result.success(work()) } catch (e: Exception) { Result.failure(e) }
            main.post { done(result) }
        }
    }

    private fun finish(result: Result<String>, failure: Int) {
        // Never attach or switch an editor from an I/O callback. Retain the notice across rotation.
        busy = false
        report(result.getOrElse { e ->
            app.getString(when (e) {
                is PortableBackup.RevisionChanged -> R.string.export_changed
                is PortableBackup.NotEmpty -> R.string.export_not_empty
                is PortableBackup.Occupied -> R.string.copy_occupied
                is PortableBackup.TooLarge -> R.string.export_too_large
                is ViewPng.UnusableRegion -> R.string.png_region_unavailable
                is Draft0.UnsupportedVersion -> when (failure) {
                    R.string.export_failed, R.string.png_export_failed -> failure
                    else -> R.string.backup_unsupported
                }
                else -> failure
            })
        })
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

        fun createSvgPicker(revision: Long): Intent = picker(Intent.ACTION_CREATE_DOCUMENT, SvgExport.MIME)
            .putExtra(Intent.EXTRA_TITLE, "sketch-r$revision-${System.currentTimeMillis()}.svg")

        fun createPdfPicker(revision: Long): Intent = picker(Intent.ACTION_CREATE_DOCUMENT, ViewPdf.MIME)
            .putExtra(Intent.EXTRA_TITLE, "sketch-r$revision-${System.currentTimeMillis()}.pdf")

        fun openPicker(): Intent = picker(Intent.ACTION_OPEN_DOCUMENT, "*/*")

        private fun picker(action: String, mime: String): Intent = Intent(action)
            .setType(mime).addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    }
}
