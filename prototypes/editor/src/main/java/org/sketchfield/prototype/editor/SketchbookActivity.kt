package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import kotlin.math.roundToInt

/** The generic debug app opens this private list from the original editor. */
class SketchbookActivity : Activity() {
    private val book get() = (application as EditorApplication).sketchbook
    private lateinit var newSketch: Button
    private lateinit var list: ListView
    private lateinit var status: TextView
    private var entries = emptyList<Sketchbook.Entry>()
    private var naming: AlertDialog? = null
    private var visit = 0
    private var ready = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.sketchbook)
        newSketch = findViewById(R.id.sketchbook_new)
        list = findViewById(R.id.sketchbook_list)
        status = findViewById(R.id.sketchbook_status)
        newSketch.setOnClickListener { if (ready && naming == null) nameSketch() }
        list.setOnItemClickListener { _, _, position, _ -> if (ready) open(entries[position]) }
    }

    override fun onResume() {
        super.onResume()
        val current = ++visit
        showStatus(R.string.sketchbook_loading)
        allowActions(false)
        book.list { result ->
            if (current != visit || isFinishing) return@list
            result.onSuccess {
                entries = it
                list.adapter = ArrayAdapter(this, R.layout.sketchbook_item, it.map(Sketchbook.Entry::title))
                showStatus(if (it.isEmpty()) R.string.sketchbook_empty else null)
                allowActions(true)
            }.onFailure { showStatus(R.string.sketchbook_list_failed) }
        }
    }

    override fun onPause() {
        // A completed New still appears on the next list visit, but it must not launch an
        // editor in the background or from a destroyed Activity.
        ++visit
        naming?.dismiss()
        naming = null
        super.onPause()
    }

    private fun showStatus(label: Int?) {
        status.text = label?.let(::getText)
        status.visibility = if (label == null) View.GONE else View.VISIBLE
    }

    private fun allowActions(enabled: Boolean) {
        ready = enabled
        newSketch.isEnabled = enabled
        list.isEnabled = enabled
    }

    private fun open(entry: Sketchbook.Entry) {
        allowActions(false)
        startActivity(NamedEditorActivity.intent(this, entry))
    }

    private fun nameSketch() {
        val target = (48 * resources.displayMetrics.density).roundToInt()
        val input = EditText(this).apply {
            hint = getText(R.string.sketchbook_name)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine()
            minHeight = target
            filters = arrayOf(InputFilter.LengthFilter(Sketchbook.TITLE_LIMIT))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.sketchbook_new_title)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.sketchbook_create, null)
            .create()
        dialog.setOnDismissListener { if (naming === dialog) naming = null }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).minimumHeight = target
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                minimumHeight = target
                setOnClickListener {
                    val title = Sketchbook.validTitle(input.text.toString())
                    if (title == null) {
                        input.error = getString(R.string.sketchbook_name_required)
                    } else {
                        dialog.dismiss()
                        create(title)
                    }
                }
            }
        }
        naming = dialog
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
    }

    private fun create(title: String) {
        allowActions(false)
        showStatus(R.string.sketchbook_creating)
        val current = visit
        book.create(title) { result ->
            if (current != visit || isFinishing) return@create
            result.onSuccess(::open).onFailure {
                showStatus(R.string.sketchbook_create_failed)
                allowActions(true)
            }
        }
    }
}

/** Not exported. An editor instance (including recreation) keeps its entry, never a current path. */
class NamedEditorActivity : EditorActivity() {
    internal override val namedSketch by lazy(LazyThreadSafetyMode.NONE) {
        val id = intent.getStringExtra(ID)?.let(Sketchbook::parseId)
        val title = intent.getStringExtra(TITLE)?.let(Sketchbook::validTitle)
        if (id != null && title != null) Sketchbook.Entry(id, title) else null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (namedSketch == null) finish()
    }

    @Suppress("OVERRIDE_DEPRECATION") // This private Activity opts out of predictive back.
    override fun onBackPressed() = returnToSketchbook()

    internal companion object {
        private const val ID = "sketchId"
        private const val TITLE = "sketchTitle"

        fun intent(context: Context, entry: Sketchbook.Entry) = Intent(context, NamedEditorActivity::class.java)
            .putExtra(ID, entry.id.toString())
            .putExtra(TITLE, entry.title)
    }
}
