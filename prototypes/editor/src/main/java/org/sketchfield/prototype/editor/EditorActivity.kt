package org.sketchfield.prototype.editor

import android.app.Activity
import android.os.Bundle
import android.widget.Button

class EditorActivity : Activity() {
    private lateinit var sheet: EditorSheet

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.editor)
        sheet = findViewById(R.id.sheet)
        val undo = findViewById<Button>(R.id.undo)
        val redo = findViewById<Button>(R.id.redo)
        val document = sheet.document

        fun updateButtons() {
            undo.isEnabled = document.canUndo
            redo.isEnabled = document.canRedo
        }
        fun edit(change: () -> Unit) {
            sheet.cancelGesture()
            change()
            updateButtons()
            sheet.invalidate()
        }
        undo.setOnClickListener { edit(document::undo) }
        redo.setOnClickListener { edit(document::redo) }
        sheet.onStrokeCommitted = ::updateButtons
        updateButtons()
    }

    override fun onPause() {
        sheet.cancelGesture()
        super.onPause()
    }
}
