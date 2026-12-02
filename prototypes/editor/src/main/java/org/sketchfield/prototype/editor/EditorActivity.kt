package org.sketchfield.prototype.editor

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.PopupMenu
import android.widget.TextView
import java.io.FileDescriptor
import java.io.PrintWriter
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.prototype.checkpoint.EditorSession.Attachment
import org.sketchfield.prototype.checkpoint.EditorSession.Status

open class EditorActivity : Activity() {
    internal open val slot = Sheet.ORIGINAL
    private val app get() = application as EditorApplication
    private var picker = 0
    private var exportRevision = -1L
    private lateinit var sheet: EditorPane
    private lateinit var toolbar: EditorToolbar
    private lateinit var overview: Button
    private lateinit var status: TextView
    private lateinit var retry: Button
    private lateinit var undo: Button
    private lateinit var redo: Button
    private var attachment: Attachment? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.editor)
        sheet = findViewById<View>(R.id.sheet) as EditorPane
        toolbar = findViewById(R.id.toolbar)
        overview = findViewById(R.id.overview)
        overview.setOnClickListener { sheet.overview() }
        status = findViewById(R.id.status)
        retry = findViewById(R.id.retry)
        undo = findViewById(R.id.undo)
        redo = findViewById(R.id.redo)
        if (slot == Sheet.RECOVERED) findViewById<TextView>(R.id.sheet_title).setText(R.string.recovered_title)
        picker = savedInstanceState?.getInt("picker") ?: 0
        exportRevision = savedInstanceState?.getLong("exportRevision", -1L) ?: -1L
        findViewById<View>(R.id.more).setOnClickListener(::showMenu)
        sheet.page.commitEdit = { change -> attachment?.edit(change) }
        retry.setOnClickListener { attachment?.retry() }
        undo.setOnClickListener { history(StrokeDocument::undo) }
        redo.setOnClickListener { history(StrokeDocument::redo) }
    }

    private fun showMenu(anchor: View) {
        val transfers = app.backups
        val editor = attachment ?: return
        val revision = editor.document?.revision?.takeIf { editor.status == Status.SAVED }
        val ready = !transfers.busy && picker == 0
        val popup = PopupMenu(this, anchor)
        with(popup.menu) {
            fun overflow(button: Button) {
                if (button.visibility == View.GONE) add(button.text).apply {
                    isEnabled = button.isEnabled
                    setOnMenuItemClickListener { button.performClick() }
                }
            }
            overflow(undo)
            overflow(redo)
            if (toolbar.needsRetry) overflow(retry)
            add(R.string.backup_heading).isEnabled = false
            add(revision?.let { getString(R.string.export_saved, it) } ?: getString(R.string.export_disabled)).apply {
                isEnabled = ready && revision != null
                setOnMenuItemClickListener { pick(EXPORT, revision); true }
            }
            if (slot == Sheet.ORIGINAL) {
                add(R.string.restore_copy).apply {
                    isEnabled = ready
                    setOnMenuItemClickListener { pick(RESTORE); true }
                }
                add(R.string.open_copy).apply {
                    isEnabled = ready
                    setOnMenuItemClickListener { startActivity(Intent(this@EditorActivity, RecoveredActivity::class.java)); true }
                }
            } else add(R.string.back_to_original).setOnMenuItemClickListener { finish(); true }
            transfers.notice?.let { add(it).isEnabled = false }
        }
        popup.setOnDismissListener { sheet.menuVisible(false) }
        sheet.menuVisible(true)
        popup.show()
    }

    @Suppress("DEPRECATION") // Framework-only Activity, no Activity Result library in this APK.
    private fun pick(request: Int, revision: Long? = null) {
        val editor = attachment ?: return
        if (picker != 0 || app.backups.busy) return
        val intent = if (request == EXPORT) {
            if (revision == null || editor.status != Status.SAVED || editor.document?.revision != revision) {
                app.backups.report(getString(R.string.export_changed)); return
            }
            exportRevision = revision
            Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE,
                "synthetic-r$exportRevision-${System.currentTimeMillis()}.sf-backup")
        } else {
            if (slot != Sheet.ORIGINAL) return
            Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
        }
        picker = request
        try {
            startActivityForResult(intent.addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_LOCAL_ONLY, true), request)
        } catch (_: ActivityNotFoundException) {
            picker = 0
            app.backups.report(getString(R.string.picker_failed))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("picker", picker)
        outState.putLong("exportRevision", exportRevision)
    }

    @Deprecated("Framework picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != picker || picker == 0) return
        picker = 0 // Consume once, even on cancellation. The Activity need not be resumed yet.
        val uri = data?.data
        when {
            resultCode == RESULT_CANCELED -> app.backups.report(getString(R.string.picker_canceled))
            resultCode != RESULT_OK || uri == null -> app.backups.report(getString(R.string.picker_failed))
            requestCode == EXPORT && exportRevision >= 0 -> app.backups.export(slot, exportRevision, uri)
            requestCode == RESTORE && slot == Sheet.ORIGINAL -> app.backups.restore(uri)
        }
    }

    private fun history(change: (StrokeDocument) -> Unit) {
        sheet.cancelGesture()
        attachment?.edit(change)
        sheet.page.redraw()
    }

    private fun render(editor: Attachment) {
        val doc = editor.document
        sheet.display(doc)
        overview.isEnabled = doc != null
        undo.isEnabled = doc?.canUndo == true
        redo.isEnabled = doc?.canRedo == true
        val state = editor.status
        toolbar.needsRetry = state == Status.OPEN_FAILED || state == Status.SAVE_FAILED
        val label = getText(when (state) {
            Status.INACTIVE -> R.string.inactive
            Status.OPENING -> R.string.opening
            Status.OPEN_FAILED -> if (slot == Sheet.RECOVERED) R.string.cannot_open_copy else R.string.open_failed
            Status.NEW -> R.string.new_sheet
            Status.UNSAVED -> R.string.unsaved
            Status.SAVE_FAILED -> R.string.save_failed
            Status.SAVED -> R.string.saved
        })
        if (!TextUtils.equals(status.text, label)) status.text = label
    }

    override fun onResume() {
        super.onResume()
        attachment = (if (slot == Sheet.ORIGINAL) app.session else app.recoveredSession).attach(::render)
        // A prior visit may have found the slot empty, before the user restored a copy.
        if (slot == Sheet.RECOVERED && attachment?.status == Status.OPEN_FAILED) attachment?.retry()
    }

    override fun onPause() {
        sheet.cancelGesture()
        attachment?.detach()
        attachment = null
        super.onPause()
    }

    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        if (args?.firstOrNull() == "sf-pen" && ::sheet.isInitialized) {
            sheet.penDiagnostics()?.let { writer.println(it); return }
        }
        super.dump(prefix, fd, writer, args)
    }

    private companion object { const val EXPORT = 10; const val RESTORE = 11 }
}

/** Not exported. Back returns to the original; no callback or intent data selects a file. */
class RecoveredActivity : EditorActivity() {
    override val slot = Sheet.RECOVERED
}
