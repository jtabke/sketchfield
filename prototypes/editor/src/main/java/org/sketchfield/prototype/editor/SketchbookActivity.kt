package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import java.util.UUID
import kotlin.math.roundToInt

/** Generic launcher and the task's root. The named and test editors open above it. */
class SketchbookActivity : Activity() {
    private val app get() = application as EditorApplication
    private val book get() = app.sketchbook
    private val backups get() = app.backups
    private lateinit var newSketch: View
    private lateinit var shelf: ListView
    private lateinit var showFolders: View
    private lateinit var sort: View
    private lateinit var indexMode: View
    private lateinit var previewsMode: View
    private lateinit var list: ListView
    private lateinit var status: TextView
    private lateinit var location: TextView
    private lateinit var up: View
    private val viewPrefs by lazy { getSharedPreferences("sketchbook-view", MODE_PRIVATE) }
    private val previews by lazy { SketchPreviews(book) }
    private var previewMode = false
    private var shelfVisible = false
    private val wide get() = resources.configuration.screenWidthDp >= 600
    private val regular by lazy { Typeface.create(resources.getFont(R.font.geist), 400, false) }
    private val semibold by lazy { Typeface.create(resources.getFont(R.font.geist), 600, false) }
    private var folder: UUID? = null
    private var allDrawings = false
    private var order = Sketchbook.Order.NAME_ASC
    private var groupByProject = false
    private var listing: Sketchbook.Listing? = null
    private var moving: AlertDialog? = null
    private var naming: AlertDialog? = null
    private var pendingRestoreTitle: String? = null
    private var pendingRestoreFolder: UUID? = null
    private var visit = 0
    private var ready = false
    private val onRestoreFinished: () -> Unit = { if (!isFinishing) reload() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.sketchbook)
        title = getText(R.string.sketchbook)
        newSketch = findViewById(R.id.sketchbook_new)
        shelf = findViewById<ListView>(R.id.sketchbook_folders).apply { itemsCanFocus = true }
        showFolders = findViewById<View>(R.id.sketchbook_show_folders).apply {
            setOnClickListener { if (wide) setShelfVisible(true) else showFolderMenu(it) }
        }
        findViewById<View>(R.id.sketchbook_hide_folders).setOnClickListener { setShelfVisible(false) }
        sort = findViewById<View>(R.id.sketchbook_sort).apply { setOnClickListener(::showSort) }
        indexMode = findViewById<View>(R.id.sketchbook_index).apply { setOnClickListener { setPreviews(false) } }
        previewsMode = findViewById<View>(R.id.sketchbook_previews).apply { setOnClickListener { setPreviews(true) } }
        list = findViewById(R.id.sketchbook_list)
        status = findViewById(R.id.sketchbook_status)
        location = findViewById(R.id.sketchbook_location)
        up = findViewById<View>(R.id.sketchbook_up).apply { setOnClickListener { goUp() } }
        folder = savedInstanceState?.getString("folder")?.let(Sketchbook::parseId)
        allDrawings = savedInstanceState?.getBoolean("allDrawings") ?: false
        val savedOrder = viewPrefs.getString("order", null)
        order = Sketchbook.Order.entries.firstOrNull { it.name == savedOrder } ?: Sketchbook.Order.NAME_ASC
        groupByProject = viewPrefs.getBoolean("groupByProject", false)
        updateSortDescription()
        previewMode = viewPrefs.getBoolean("previews", false)
        shelfVisible = wide && viewPrefs.getBoolean("folders", true)
        updateShelfVisibility()
        updateModes()
        pendingRestoreTitle = savedInstanceState?.getString("restoreTitle")?.let(Sketchbook::validTitle)
        pendingRestoreFolder = savedInstanceState?.getString("restoreFolder")?.let(Sketchbook::parseId)
        newSketch.setOnClickListener {
            if (ready && naming == null) {
                nameSketch(R.string.sketchbook_new_title, R.string.sketchbook_create, done = ::create)
            }
        }
        findViewById<View>(R.id.more).setOnClickListener(::showMenu)
        list.itemsCanFocus = true
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(R.string.sketchbook_new_folder).apply {
                isEnabled = ready && pendingRestoreTitle == null
                setOnMenuItemClickListener {
                    newFolder(folder)
                    true
                }
            }
            menu.add(R.string.sketchbook_restore).apply {
                isEnabled = ready && pendingRestoreTitle == null
                setOnMenuItemClickListener {
                    if (backups.busy) backups.report(getString(R.string.backup_busy))
                    else nameSketch(R.string.sketchbook_restore_title, R.string.sketchbook_choose_file,
                        explanation = R.string.sketchbook_import_note, done = ::pickBackup)
                    true
                }
            }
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

    private fun orderLabel(order: Sketchbook.Order): Int = when (order) {
        Sketchbook.Order.NAME_ASC -> R.string.sketchbook_sort_name_asc
        Sketchbook.Order.NAME_DESC -> R.string.sketchbook_sort_name_desc
        Sketchbook.Order.RECENT -> R.string.sketchbook_sort_recent
    }

    private fun updateSortDescription() {
        sort.contentDescription = getString(R.string.sketchbook_current_sort, getString(orderLabel(order)))
    }

    private fun showSort(anchor: View) {
        if (!ready) return
        PopupMenu(this, anchor).apply {
            val options = listOf(Sketchbook.Order.RECENT, Sketchbook.Order.NAME_ASC, Sketchbook.Order.NAME_DESC)
            for ((index, choice) in options.withIndex()) {
                menu.add(1, index + 1, index, orderLabel(choice)).setOnMenuItemClickListener {
                    if (choice != order) {
                        order = choice
                        viewPrefs.edit().putString("order", order.name).apply()
                        updateSortDescription()
                        reload()
                    }
                    true
                }
            }
            menu.setGroupCheckable(1, true, true)
            menu.findItem(options.indexOf(order) + 1).isChecked = true
            if (allDrawings) menu.add(2, 4, 3, R.string.sketchbook_group_project).apply {
                isCheckable = true
                isChecked = groupByProject
                setOnMenuItemClickListener {
                    groupByProject = !groupByProject
                    viewPrefs.edit().putBoolean("groupByProject", groupByProject).apply()
                    reload()
                    true
                }
            }
            show()
        }
    }

    private fun newFolder(parent: UUID?) {
        if (!ready || naming != null || pendingRestoreTitle != null) return
        nameSketch(R.string.sketchbook_folder_name, R.string.sketchbook_create,
            validate = SketchFolders::validTitle) { title ->
            changeRow(R.string.sketchbook_creating_folder, R.string.sketchbook_folder_failed,
                start = { book.createFolder(title, parent, it) }) { reload() }
        }
    }

    private fun setShelfVisible(visible: Boolean) {
        shelfVisible = visible
        viewPrefs.edit().putBoolean("folders", visible).apply()
        updateShelfVisibility()
    }

    private fun updateShelfVisibility() {
        val visibility = if (shelfVisible) View.VISIBLE else View.GONE
        findViewById<View>(R.id.sketchbook_folder_panel).visibility = visibility
        findViewById<View>(R.id.sketchbook_folder_rule).visibility = visibility
        showFolders.visibility = if (shelfVisible) View.GONE else View.VISIBLE
        val pixels = if (shelfVisible) (12 * resources.displayMetrics.density).roundToInt() else 0
        findViewById<View>(R.id.sketchbook_content).setPaddingRelative(pixels, 0, 0, 0)
    }

    private fun showFolderMenu(anchor: View) {
        val data = listing ?: return
        if (!ready || pendingRestoreTitle != null) return
        PopupMenu(this, anchor).apply {
            for (destination in destinations(data)) {
                menu.add(destination.title).setOnMenuItemClickListener {
                    chooseDestination(destination)
                    true
                }
            }
            show()
        }
    }

    private fun updateModes() {
        indexMode.isSelected = !previewMode
        previewsMode.isSelected = previewMode
    }

    private fun setPreviews(enabled: Boolean) {
        if (!ready || previewMode == enabled) return
        previewMode = enabled
        viewPrefs.edit().putBoolean("previews", enabled).apply()
        updateModes()
        previews.dropWaiting()
        val first = list.firstVisiblePosition
        val top = list.getChildAt(0)?.top ?: 0
        listing?.let { list.adapter = SketchRows(it.rows) }
        list.setSelectionFromTop(first, top)
    }

    override fun onResume() {
        super.onResume()
        backups.namedRestoreFinished += onRestoreFinished
        reload()
    }

    private fun reload() {
        val current = ++visit
        previews.dropWaiting()
        allowActions(false)
        if (backups.restoringNamed) {
            showStatus(R.string.sketchbook_restoring)
            return
        }
        showStatus(R.string.sketchbook_loading)
        book.list(folder, allDrawings, order, groupByProject) { result ->
            if (current != visit || isFinishing) return@list
            result.onSuccess(::showListing).onFailure { showStatus(R.string.sketchbook_list_failed) }
        }
    }

    private fun showListing(value: Sketchbook.Listing) {
        listing = value
        folder = value.folder
        allDrawings = value.allDrawings
        up.visibility = if (folder == null) View.GONE else View.VISIBLE
        location.text = when {
            allDrawings -> getText(R.string.sketchbook_all_drawings)
            folder == null -> getText(R.string.sketchbook_root)
            else -> value.path(folder)
        }
        val railRows = destinations(value)
        val shelfFirst = shelf.firstVisiblePosition
        val shelfTop = shelf.getChildAt(0)?.top ?: 0
        shelf.adapter = ShelfRows(railRows)
        shelf.setSelectionFromTop(shelfFirst.coerceIn(0, railRows.lastIndex), shelfTop)
        list.adapter = SketchRows(value.rows)
        showStatus(if (value.rows.isEmpty()) {
            if (folder == null) R.string.sketchbook_empty else R.string.sketchbook_folder_empty
        } else null)
        allowActions(true)
    }

    private fun goUp() {
        val here = folder ?: return
        folder = listing?.folders?.get(here)?.parent
        reload()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // Sketchbook opts out of predictive back.
    override fun onBackPressed() {
        when {
            pendingRestoreTitle != null || (!allDrawings && folder == null) -> super.onBackPressed()
            !ready -> Unit
            allDrawings -> {
                allDrawings = false
                reload()
            }
            else -> goUp()
        }
    }

    override fun onPause() {
        // A completed New or Restore still appears on the next visit. Never launch an
        // editor in the background or from a destroyed Activity.
        ++visit
        backups.namedRestoreFinished -= onRestoreFinished
        previews.dropWaiting()
        moving?.dismiss()
        naming?.dismiss()
        naming = null
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("restoreTitle", pendingRestoreTitle)
        outState.putString("restoreFolder", pendingRestoreFolder?.toString())
        outState.putString("folder", folder?.toString())
        outState.putBoolean("allDrawings", allDrawings)
    }

    private fun showStatus(label: Int?) {
        status.text = label?.let(::getText)
        status.visibility = if (label == null) View.GONE else View.VISIBLE
    }

    private fun allowActions(enabled: Boolean) {
        ready = enabled
        newSketch.isEnabled = enabled
        indexMode.isEnabled = enabled
        previewsMode.isEnabled = enabled
        sort.isEnabled = enabled
        showFolders.isEnabled = enabled && pendingRestoreTitle == null
        shelf.isEnabled = enabled
        for (i in 0 until shelf.childCount) shelf.getChildAt(i).isEnabled = enabled && pendingRestoreTitle == null
        up.isEnabled = enabled && pendingRestoreTitle == null
        list.isEnabled = enabled
        for (i in 0 until list.childCount) updateRowActions(list.getChildAt(i))
    }

    private fun updateRowActions(row: View) {
        val open = row.findViewById<Button>(R.id.sketchbook_open) ?: return
        open.isEnabled = ready
        row.findViewById<View>(R.id.sketchbook_row_more).isEnabled = ready && pendingRestoreTitle == null
        row.findViewById<View>(R.id.sketchbook_preview).isEnabled = ready
        row.findViewById<View>(R.id.sketchbook_row_path).isEnabled = ready
    }

    private data class Destination(val id: UUID?, val title: String, val selected: Boolean = false,
        val addFolder: Boolean = false, val allDrawings: Boolean = false)

    private fun destinations(value: Sketchbook.Listing): List<Destination> {
        val topLevel = value.folders.values.filter { it.parent == null }.sortedBy { it.title }
        val selected = value.project(value.folder)
        return listOf(
            Destination(null, getString(R.string.sketchbook_all_drawings), value.allDrawings, allDrawings = true),
            Destination(null, getString(R.string.sketchbook_root), !value.allDrawings && selected == null),
        ) +
            topLevel.map { Destination(it.id, it.title, selected == it.id) } +
            Destination(null, getString(R.string.sketchbook_add_folder), addFolder = true)
    }

    private fun chooseDestination(item: Destination) {
        if (!ready || pendingRestoreTitle != null || naming != null) return
        if (item.addFolder) newFolder(null)
        else if (item.id != folder || item.allDrawings != allDrawings) {
            folder = item.id
            allDrawings = item.allDrawings
            reload()
        }
    }

    private inner class ShelfRows(destinations: List<Destination>) :
        ArrayAdapter<Destination>(this@SketchbookActivity, R.layout.sketchbook_folder, destinations) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = checkNotNull(getItem(position))
            val button = (convertView ?: layoutInflater.inflate(R.layout.sketchbook_folder, parent, false)) as Button
            button.text = item.title
            button.typeface = if (item.selected || item.addFolder) semibold else regular
            button.isActivated = item.selected
            button.contentDescription = if (item.selected) getString(R.string.sketchbook_active_folder, item.title) else null
            button.isEnabled = ready && pendingRestoreTitle == null
            button.setOnClickListener { chooseDestination(item) }
            return button
        }
    }

    private inner class SketchRows(entries: List<Sketchbook.Item>) :
        ArrayAdapter<Sketchbook.Item>(this@SketchbookActivity, R.layout.sketchbook_item, entries) {
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (getItem(position) is Sketchbook.ProjectHeading) 1 else 0
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = getItem(position) !is Sketchbook.ProjectHeading

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = checkNotNull(getItem(position))
            if (item is Sketchbook.ProjectHeading) {
                val heading = (convertView ?: layoutInflater.inflate(R.layout.sketchbook_project, parent, false)) as TextView
                heading.text = listing?.folders?.get(item.folder)?.title ?: getText(R.string.sketchbook_root)
                return heading
            }
            val row = convertView ?: layoutInflater.inflate(R.layout.sketchbook_item, parent, false)
            val image = row.findViewById<ImageView>(R.id.sketchbook_preview)
            image.tag = null
            image.setImageDrawable(null)
            image.setOnClickListener(null)
            image.visibility = View.GONE
            row.findViewById<TextView>(R.id.sketchbook_row_path).apply {
                setOnClickListener(null)
                visibility = View.GONE
            }
            when (item) {
                is SketchFolders.Folder -> bindFolder(row, item)
                is Sketchbook.Row -> bindSketch(row, image, item)
                is Sketchbook.ProjectHeading -> error("Project heading already bound")
            }
            updateRowActions(row)
            return row
        }

        private fun bindFolder(row: View, item: SketchFolders.Folder) {
            row.findViewById<Button>(R.id.sketchbook_open).apply {
                text = item.title
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_folder, 0, 0, 0)
                contentDescription = getString(R.string.sketchbook_open_folder, item.title)
                setOnClickListener {
                    if (ready && naming == null && pendingRestoreTitle == null) {
                        folder = item.id
                        reload()
                    }
                }
            }
            bindActions(row, getString(R.string.sketchbook_folder_actions, item.title)) {
                showFolderActions(it, item)
            }
        }

        private fun bindSketch(row: View, image: ImageView, item: Sketchbook.Row) {
            val entry = item.entry
            fun openIfReady() { if (ready && naming == null && moving == null) open(entry) }
            if (previewMode) {
                image.tag = entry
                image.visibility = View.VISIBLE
                image.setOnClickListener { openIfReady() }
                previews.request(entry) { bitmap ->
                    if (image.tag == entry && previewMode) image.setImageBitmap(bitmap)
                }
            }
            val place = if (allDrawings) item.folder?.let { listing?.path(it) }
                ?: getString(R.string.sketchbook_root) else null
            if (place != null) row.findViewById<TextView>(R.id.sketchbook_row_path).apply {
                text = place
                visibility = View.VISIBLE
                setOnClickListener { openIfReady() }
            }
            row.findViewById<Button>(R.id.sketchbook_open).apply {
                text = if (item.pinned) getString(R.string.sketchbook_pinned_title, entry.title) else entry.title
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
                val openLabel = getString(
                    if (item.pinned) R.string.sketchbook_open_pinned_action else R.string.sketchbook_open_action, entry.title)
                contentDescription = if (place == null) openLabel else getString(R.string.sketchbook_open_in, openLabel, place)
                setOnClickListener { openIfReady() }
            }
            bindActions(row, getString(R.string.sketchbook_row_actions, entry.title)) {
                showRowActions(it, item)
            }
        }

        private fun bindActions(row: View, label: String, show: (View) -> Unit) {
            row.findViewById<View>(R.id.sketchbook_row_more).apply {
                contentDescription = label
                tooltipText = label
                setOnClickListener {
                    if (ready && naming == null && pendingRestoreTitle == null) show(it)
                }
            }
        }
    }

    private fun showFolderActions(anchor: View, item: SketchFolders.Folder) {
        PopupMenu(this, anchor).apply {
            menu.add(R.string.sketchbook_rename).setOnMenuItemClickListener {
                nameSketch(R.string.sketchbook_rename_folder, R.string.sketchbook_rename, item.title,
                    validate = SketchFolders::validTitle) { title ->
                    changeRow(R.string.sketchbook_renaming, R.string.sketchbook_folder_failed,
                        start = { book.renameFolder(item, title, it) }) { reload() }
                }
                true
            }
            show()
        }
    }

    private fun showRowActions(anchor: View, item: Sketchbook.Row) {
        PopupMenu(this, anchor).apply {
            menu.add(R.string.sketchbook_rename).setOnMenuItemClickListener {
                nameSketch(R.string.sketchbook_rename_title, R.string.sketchbook_rename, item.entry.title) {
                    rename(item.entry, it)
                }
                true
            }
            menu.add(R.string.sketchbook_duplicate).setOnMenuItemClickListener {
                val title = getString(R.string.sketchbook_copy_name, item.entry.title)
                    .take(Sketchbook.TITLE_LIMIT).trimEnd { it.isHighSurrogate() || it.isWhitespace() }
                nameSketch(R.string.sketchbook_duplicate_title, R.string.sketchbook_make_copy, title) { name ->
                    changeRow(R.string.sketchbook_duplicating, R.string.sketchbook_duplicate_failed,
                        start = { book.duplicate(item.entry, name, it) }, complete = ::open)
                }
                true
            }
            menu.add(R.string.sketchbook_move).apply {
                isEnabled = listing?.folders?.isNotEmpty() == true || item.folder != null
                setOnMenuItemClickListener { chooseFolder(item); true }
            }
            menu.add(if (item.pinned) R.string.sketchbook_unpin else R.string.sketchbook_pin).setOnMenuItemClickListener {
                changeRow(R.string.sketchbook_updating_pin, R.string.sketchbook_pin_failed,
                    start = { book.setPinned(item.entry, !item.pinned, it) }) { reload() }
                true
            }
            show()
        }
    }

    private fun chooseFolder(item: Sketchbook.Row) {
        val current = listing ?: return
        val paths = current.folders.keys.map { it to current.path(it) }.sortedBy { it.second }
        val targets = (listOf(null to getString(R.string.sketchbook_root)) + paths).filter { it.first != item.folder }
        if (targets.isEmpty()) return
        val dialog = AlertDialog.Builder(this).setTitle(R.string.sketchbook_move)
            .setItems(targets.map { it.second }.toTypedArray()) { _, which ->
                changeRow(R.string.sketchbook_moving, R.string.sketchbook_move_failed,
                    start = { book.move(item.entry, targets[which].first, it) }) { reload() }
            }.setNegativeButton(android.R.string.cancel, null).create()
        moving = dialog
        dialog.setOnDismissListener { if (moving === dialog) moving = null }
        dialog.show()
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
        previews.invalidate(entry) // Its saved ink can change before we return to this list.
        previews.dropWaiting()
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

    private fun nameSketch(heading: Int, action: Int, initial: String = "",
        validate: (String) -> String? = Sketchbook::validTitle, explanation: Int? = null,
        done: (String) -> Unit) {
        val target = (48 * resources.displayMetrics.density).roundToInt()
        val input = EditText(this).apply {
            hint = getText(R.string.sketchbook_name)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine()
            typeface = regular
            minHeight = target
            filters = arrayOf(InputFilter.LengthFilter(Sketchbook.TITLE_LIMIT))
            if (initial.isNotEmpty()) {
                setText(initial)
                setSelection(length())
            }
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(heading)
            .apply { if (explanation != null) setMessage(explanation) }
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(action, null)
            .create()
        dialog.setOnDismissListener { if (naming === dialog) naming = null }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
                minimumHeight = target
                typeface = regular
                isAllCaps = false
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                minimumHeight = target
                typeface = semibold
                isAllCaps = false
                setOnClickListener {
                    val title = validate(input.text.toString())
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
        pendingRestoreFolder = folder
        try {
            startActivityForResult(DocumentBackups.openPicker(), RESTORE)
        } catch (_: ActivityNotFoundException) {
            pendingRestoreTitle = null
            pendingRestoreFolder = null
            backups.report(getString(R.string.picker_failed))
        }
    }

    @Deprecated("Framework picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RESTORE) return
        val title = pendingRestoreTitle ?: return
        val destination = pendingRestoreFolder
        pendingRestoreTitle = null
        pendingRestoreFolder = null
        val uri = data?.data
        when {
            resultCode == RESULT_CANCELED -> backups.report(getString(R.string.picker_canceled))
            resultCode != RESULT_OK || uri == null -> backups.report(getString(R.string.picker_failed))
            else -> backups.restoreNamed(title, uri, destination)
        }
    }

    private fun create(title: String) {
        allowActions(false)
        showStatus(R.string.sketchbook_creating)
        val current = visit
        book.create(title, folder) { result ->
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
