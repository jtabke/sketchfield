package org.sketchfield.prototype.editor

import android.app.Activity
import android.os.Bundle
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.TextView
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.prototype.checkpoint.EditorSession.Attachment
import org.sketchfield.prototype.checkpoint.EditorSession.Status

class EditorActivity : Activity() {
    private lateinit var sheet: EditorSheet
    private lateinit var status: TextView
    private lateinit var retry: Button
    private lateinit var undo: Button
    private lateinit var redo: Button
    private var attachment: Attachment? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.editor)
        sheet = findViewById(R.id.sheet)
        status = findViewById(R.id.status)
        retry = findViewById(R.id.retry)
        undo = findViewById(R.id.undo)
        redo = findViewById(R.id.redo)
        sheet.commitEdit = { change -> attachment?.edit(change) }
        retry.setOnClickListener { attachment?.retry() }
        undo.setOnClickListener { history(StrokeDocument::undo) }
        redo.setOnClickListener { history(StrokeDocument::redo) }
    }

    private fun history(change: (StrokeDocument) -> Unit) {
        sheet.cancelGesture()
        attachment?.edit(change)
        sheet.invalidate()
    }

    private fun render(editor: Attachment) {
        val doc = editor.document
        sheet.display(doc)
        undo.isEnabled = doc?.canUndo == true
        redo.isEnabled = doc?.canRedo == true
        val state = editor.status
        retry.visibility = if (state == Status.OPEN_FAILED || state == Status.SAVE_FAILED) View.VISIBLE else View.INVISIBLE
        val label = getText(when (state) {
            Status.INACTIVE -> R.string.inactive
            Status.OPENING -> R.string.opening
            Status.OPEN_FAILED -> R.string.open_failed
            Status.NEW -> R.string.new_sheet
            Status.UNSAVED -> R.string.unsaved
            Status.SAVE_FAILED -> R.string.save_failed
            Status.SAVED -> R.string.saved
        })
        if (!TextUtils.equals(status.text, label)) status.text = label
    }

    override fun onResume() {
        super.onResume()
        attachment = (application as EditorApplication).session.attach(::render)
    }

    override fun onPause() {
        sheet.cancelGesture()
        attachment?.detach()
        attachment = null
        super.onPause()
    }
}
