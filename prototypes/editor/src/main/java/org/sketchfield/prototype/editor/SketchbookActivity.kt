package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import kotlin.math.roundToInt

/** Generic launcher and the task's root. The named and test editors open above it. */
class SketchbookActivity : Activity() {
    private val app get() = application as EditorApplication
    private val book get() = app.sketchbook
    private val backups get() = app.backups
    private lateinit var newSketch: Button
    private lateinit var restoreSketch: Button
    private lateinit var list: ListView
    private lateinit var status: TextView
    private var naming: AlertDialog? = null
    private var pendingRestoreTitle: String? = null
    private var visit = 0
    private var ready = false
    private val onRestoreFinished: () -> Unit = { if (!isFinishing) reload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.sketchbook)
        newSketch = findViewById(R.id.sketchbook_new)
        restoreSketch = findViewById(R.id.sketchbook_restore)
        list = findViewById(R.id.sketchbook_list)
        status = findViewById(R.id.sketchbook_status)
        pendingRestoreTitle = savedInstanceState?.getString("restoreTitle")?.let(Sketchbook::validTitle)
        newSketch.setOnClickListener {
            if (ready && naming == null) {
                nameSketch(R.string.sketchbook_new_title, R.string.sketchbook_create, done = ::create)
            }
        }
        restoreSketch.setOnClickListener {
            if (ready && naming == null && pendingRestoreTitle == null) {
                if (backups.busy) backups.report(getString(R.string.backup_busy))
                else nameSketch(R.string.sketchbook_restore_title, R.string.sketchbook_choose_file, done = ::pickBackup)
            }
        }
        findViewById<View>(R.id.more).setOnClickListener(::showMenu)
        list.itemsCanFocus = true
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(R.string.sketchbook_open_original).setOnMenuItemClickListener {
                // Ignore an in-flight New callback as soon as we leave the list.
                ++visit
                allowActions(false)
                startActivity(Intent(this@SketchbookActivity, EditorActivity::class.java))
                true
            }
            show()
        }
    }

    override fun onResume() {
        super.onResume()
        backups.namedRestoreFinished += onRestoreFinished
        reload()
    }

    private fun reload() {
        val current = ++visit
        allowActions(false)
        if (backups.restoringNamed) {
            showStatus(R.string.sketchbook_restoring)
            return
        }
        showStatus(R.string.sketchbook_loading)
        book.list { result ->
            if (current != visit || isFinishing) return@list
            result.onSuccess {
                list.adapter = SketchRows(it)
                showStatus(if (it.isEmpty()) R.string.sketchbook_empty else null)
                allowActions(true)
            }.onFailure { showStatus(R.string.sketchbook_list_failed) }
        }
    }

    override fun onPause() {
        // A completed New or Restore still appears on the next visit. Never launch an
        // editor in the background or from a destroyed Activity.
        ++visit
        backups.namedRestoreFinished -= onRestoreFinished
        naming?.dismiss()
        naming = null
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("restoreTitle", pendingRestoreTitle)
    }

    private fun showStatus(label: Int?) {
        status.text = label?.let(::getText)
        status.visibility = if (label == null) View.GONE else View.VISIBLE
    }

    private fun allowActions(enabled: Boolean) {
        ready = enabled
        newSketch.isEnabled = enabled
        restoreSketch.isEnabled = enabled && pendingRestoreTitle == null
        list.isEnabled = enabled
        for (i in 0 until list.childCount) updateRowActions(list.getChildAt(i))
    }

    private fun updateRowActions(row: View) {
        row.findViewById<Button>(R.id.sketchbook_open).isEnabled = ready
        row.findViewById<Button>(R.id.sketchbook_rename).isEnabled = ready && pendingRestoreTitle == null
        row.findViewById<View>(R.id.sketchbook_row_more).isEnabled = ready && pendingRestoreTitle == null
    }

    private inner class SketchRows(entries: List<Sketchbook.Row>) :
        ArrayAdapter<Sketchbook.Row>(this@SketchbookActivity, R.layout.sketchbook_item, entries) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: layoutInflater.inflate(R.layout.sketchbook_item, parent, false)
            val item = checkNotNull(getItem(position))
            val entry = item.entry
            row.findViewById<Button>(R.id.sketchbook_open).apply {
                text = if (item.pinned) getString(R.string.sketchbook_pinned_title, entry.title) else entry.title
                contentDescription = getString(
                    if (item.pinned) R.string.sketchbook_open_pinned_action else R.string.sketchbook_open_action, entry.title)

                setOnClickListener { if (ready && naming == null) open(entry) }
            }
            row.findViewById<Button>(R.id.sketchbook_rename).apply {
                contentDescription = getString(R.string.sketchbook_rename_action, entry.title)
                setOnClickListener {
                    if (ready && naming == null && pendingRestoreTitle == null) {
                        nameSketch(R.string.sketchbook_rename_title, R.string.sketchbook_rename, entry.title) {
                            rename(entry, it)
                        }
                    }
                }
            }
            row.findViewById<View>(R.id.sketchbook_row_more).apply {
                contentDescription = getString(R.string.sketchbook_row_actions, entry.title)
                tooltipText = contentDescription
                setOnClickListener {
                    if (ready && naming == null && pendingRestoreTitle == null) showRowActions(this, item)
                }
            }
            updateRowActions(row)
            return row
        }
    }

    private fun showRowActions(anchor: View, item: Sketchbook.Row) {
        PopupMenu(this, anchor).apply {
            menu.add(R.string.sketchbook_duplicate).setOnMenuItemClickListener {
                val title = getString(R.string.sketchbook_copy_name, item.entry.title)
                    .take(Sketchbook.TITLE_LIMIT).trimEnd { it.isHighSurrogate() || it.isWhitespace() }
                nameSketch(R.string.sketchbook_duplicate_title, R.string.sketchbook_make_copy, title) { name ->
                    changeRow(R.string.sketchbook_duplicating, R.string.sketchbook_duplicate_failed,
                        start = { book.duplicate(item.entry, name, it) }, complete = ::open)
                }
                true
            }
            menu.add(if (item.pinned) R.string.sketchbook_unpin else R.string.sketchbook_pin).setOnMenuItemClickListener {
                changeRow(R.string.sketchbook_updating_pin, R.string.sketchbook_pin_failed,
                    start = { book.setPinned(item.entry, !item.pinned, it) }) { reload() }
                true
            }
            show()
        }
    }

    private fun <T> changeRow(progress: Int, failure: Int, start: ((Result<T>) -> Unit) -> Boolean,
        complete: (T) -> Unit) {
        if (!ready || pendingRestoreTitle != null) return
        val current = visit
        if (!start { result ->
            if (current == visit && !isFinishing) result.onSuccess(complete).onFailure {
                showStatus(failure)
                allowActions(true)
            }
        }) {
            showStatus(R.string.sketchbook_row_busy)
            return
        }
        allowActions(false)
        showStatus(progress)
    }

    private fun open(entry: Sketchbook.Entry) {
        allowActions(false)
        startActivity(NamedEditorActivity.intent(this, entry))
    }

    private fun rename(entry: Sketchbook.Entry, title: String) {
        if (!ready || pendingRestoreTitle != null) return
        val current = visit
        if (!book.rename(entry, title) { result ->
            if (current != visit || isFinishing) return@rename
            if (result.isSuccess) reload()
            else {
                showStatus(R.string.sketchbook_rename_failed)
                allowActions(true)
            }
        }) {
            showStatus(R.string.sketchbook_rename_busy)
            return
        }
        allowActions(false)
        showStatus(R.string.sketchbook_renaming)
    }

    private fun nameSketch(heading: Int, action: Int, initial: String = "", done: (String) -> Unit) {
        val target = (48 * resources.displayMetrics.density).roundToInt()
        val input = EditText(this).apply {
            hint = getText(R.string.sketchbook_name)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine()
            minHeight = target
            filters = arrayOf(InputFilter.LengthFilter(Sketchbook.TITLE_LIMIT))
            if (initial.isNotEmpty()) {
                setText(initial)
                setSelection(length())
            }
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(heading)
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(action, null)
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
                        done(title)
                    }
                }
            }
        }
        naming = dialog
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
    }

    @Suppress("DEPRECATION") // Use the framework picker and its temporary grant.
    private fun pickBackup(title: String) {
        if (backups.busy) {
            backups.report(getString(R.string.backup_busy))
            return
        }
        pendingRestoreTitle = title
        try {
            startActivityForResult(DocumentBackups.openPicker(), RESTORE)
        } catch (_: ActivityNotFoundException) {
            pendingRestoreTitle = null
            backups.report(getString(R.string.picker_failed))
        }
    }

    @Deprecated("Framework picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RESTORE) return
        val title = pendingRestoreTitle ?: return
        pendingRestoreTitle = null
        val uri = data?.data
        when {
            resultCode == RESULT_CANCELED -> backups.report(getString(R.string.picker_canceled))
            resultCode != RESULT_OK || uri == null -> backups.report(getString(R.string.picker_failed))
            else -> backups.restoreNamed(title, uri)
        }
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

    private companion object { const val RESTORE = 12 }
}

/** Not exported. An editor instance (including recreation) keeps its entry, never a current path. */
class NamedEditorActivity : EditorActivity() {
    internal override val namedSketch by lazy(LazyThreadSafetyMode.NONE) {
        val id = intent.getStringExtra(ID)?.let(Sketchbook::parseId)
        val title = intent.getStringExtra(TITLE)?.let(Sketchbook::validTitle)
        // Older tasks did not have a storage extra. The worker still verifies publication.
        val storageName = intent.getStringExtra(STORAGE) ?: Sketchbook.Storage.CHECKPOINT.titleFile
        val storage = Sketchbook.Storage.entries.firstOrNull { it.titleFile == storageName }
        if (id != null && title != null && storage != null) Sketchbook.Entry(id, title, storage) else null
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
        private const val STORAGE = "sketchStorage"

        fun intent(context: Context, entry: Sketchbook.Entry) = Intent(context, NamedEditorActivity::class.java)
            .putExtra(ID, entry.id.toString())
            .putExtra(TITLE, entry.title)
            .putExtra(STORAGE, entry.storage.titleFile)
    }
}
