package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.PaperGrid

/** Generic launcher and the task's root. The named and test editors open above it. */
class SketchbookActivity : Activity() {
    private val app get() = application as EditorApplication
    private val book get() = app.sketchbook
    private val backups get() = app.backups
    private lateinit var newSketch: View
    private lateinit var shelf: ListView
    private lateinit var showFolders: View
    private lateinit var sort: View
    private lateinit var search: View
    private lateinit var searchBar: View
    private lateinit var closeSearchButton: View
    private lateinit var searchInput: EditText
    private lateinit var indexMode: View
    private lateinit var previewsMode: View
    private lateinit var list: ListView
    private lateinit var grid: GridView
    private val activeList: AbsListView get() = if (previewMode) grid else list
    private lateinit var status: TextView
    private lateinit var emptyPanel: View
    private lateinit var emptyCreate: View
    private lateinit var location: TextView
    private lateinit var up: View
    private val viewPrefs by lazy { getSharedPreferences("sketchbook-view", MODE_PRIVATE) }
    private val previews by lazy { SketchPreviews(book) }
    private var previewMode = true
    private var shelfVisible = false
    private val wide get() = resources.configuration.screenWidthDp >= 600
    private val regular get() = EInkTheme.regular(this)
    private val semibold get() = EInkTheme.semibold(this)
    private var folder: UUID? = null
    private var allDrawings = false
    private var searching = false
    private var listAnchor: ListAnchor? = null
    private var beforeSearch: ListAnchor? = null
    private val applySearch = Runnable { reload(announceLoading = false) }
    private var order = Sketchbook.Order.NAME_ASC
    private var groupByProject = false
    private var listing: Sketchbook.Listing? = null
    private var moving: Dialog? = null
    private var naming: Dialog? = null
    private var activeMenu: EInkMenu? = null
    private var pendingRestoreTitle: String? = null
    private var pendingRestoreFolder: UUID? = null
    private var pendingShareUri: Uri? = null
    private var pendingShareMime: String? = null
    private var bulkSelecting = false
    private val bulkSelected = linkedMapOf<UUID, Sketchbook.Entry>()
    private lateinit var bulkBar: View
    private lateinit var bulkCount: TextView
    private lateinit var bulkMove: View
    private lateinit var bulkDelete: View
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
        search = findViewById<View>(R.id.sketchbook_search).apply { setOnClickListener { openSearch() } }
        searchBar = findViewById(R.id.sketchbook_search_bar)
        searchInput = findViewById(R.id.sketchbook_query)
        closeSearchButton = findViewById<View>(R.id.sketchbook_close_search).apply { setOnClickListener { closeSearch() } }
        bulkBar = findViewById(R.id.sketchbook_bulk_bar)
        bulkCount = findViewById(R.id.sketchbook_bulk_count)
        bulkMove = findViewById<View>(R.id.sketchbook_bulk_move).apply { setOnClickListener { bulkMoveSelected() } }
        bulkDelete = findViewById<View>(R.id.sketchbook_bulk_delete).apply { setOnClickListener { confirmBulkDelete() } }
        findViewById<View>(R.id.sketchbook_bulk_cancel).setOnClickListener { exitBulkSelect() }
        captureIncomingShare(intent)
        indexMode = findViewById<View>(R.id.sketchbook_index).apply { setOnClickListener { setPreviews(false) } }
        previewsMode = findViewById<View>(R.id.sketchbook_previews).apply { setOnClickListener { setPreviews(true) } }
        list = findViewById(R.id.sketchbook_list)
        grid = findViewById(R.id.sketchbook_grid)
        status = findViewById(R.id.sketchbook_status)
        emptyPanel = findViewById(R.id.sketchbook_empty_panel)
        emptyCreate = findViewById<View>(R.id.sketchbook_empty_create).apply {
            setOnClickListener { newSketch.performClick() }
        }
        location = findViewById(R.id.sketchbook_location)
        up = findViewById<View>(R.id.sketchbook_up).apply { setOnClickListener { goUp() } }
        folder = savedInstanceState?.getString("folder")?.let(Sketchbook::parseId)
        allDrawings = savedInstanceState?.getBoolean("allDrawings") ?: false
        searching = allDrawings && savedInstanceState?.getBoolean("searching") == true
        listAnchor = ListAnchor.restore(savedInstanceState?.getBundle("listAnchor"))
        beforeSearch = ListAnchor.restore(savedInstanceState?.getBundle("beforeSearch"))
        if (searching) searchInput.setText(savedInstanceState?.getString("query").orEmpty())
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!searching || !searchInput.isEnabled) return
                ++visit // An older result must not replace results for the new text.
                listAnchor = null
                allowActions(false, allowTyping = true)
                searchInput.removeCallbacks(applySearch)
                searchInput.postDelayed(applySearch, 180L)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        searchInput.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) false else {
                searchInput.removeCallbacks(applySearch)
                dismissKeyboard()
                reload(announceLoading = false)
                true
            }
        }
        updateSearchUi()
        val savedOrder = viewPrefs.getString("order", null)
        order = Sketchbook.Order.entries.firstOrNull { it.name == savedOrder } ?: Sketchbook.Order.NAME_ASC
        groupByProject = viewPrefs.getBoolean("groupByProject", false)
        updateSortDescription()
        previewMode = viewPrefs.getBoolean("previews", true)
        shelfVisible = wide && viewPrefs.getBoolean("folders", true)
        updateShelfVisibility()
        updateModes()
        pendingRestoreTitle = savedInstanceState?.getString("restoreTitle")?.let(Sketchbook::validTitle)
        pendingRestoreFolder = savedInstanceState?.getString("restoreFolder")?.let(Sketchbook::parseId)
        newSketch.setOnClickListener {
            if (ready && naming == null) {
                val destination = folder
                val path = destination?.let { listing?.path(it) } ?: getString(R.string.sketchbook_root)
                var selectedGrid = lastPaperTemplate()
                val picker = buildPaperTemplatePicker(selectedGrid) { selectedGrid = it }
                nameSketch(
                    R.string.sketchbook_new_title,
                    R.string.sketchbook_create,
                    explanation = getString(R.string.sketchbook_create_destination, path),
                    extraContent = picker,
                ) { name ->
                    viewPrefs.edit().putString("paperTemplate", selectedGrid.name).apply()
                    create(name, destination, selectedGrid)
                }
            }
        }
        findViewById<View>(R.id.more).setOnClickListener(::showMenu)
        list.itemsCanFocus = true
    }

    private fun openMenu(anchor: View, build: EInkMenu.Builder.() -> Unit) {
        activeMenu?.dismiss()
        var handle: EInkMenu? = null
        handle = EInkMenu.show(this, anchor, onDismiss = {
            if (activeMenu === handle) activeMenu = null
        }, build = build)
        activeMenu = handle
    }

    private fun showMenu(anchor: View) {
        val archive = app.archive
        val hasSyncFolder = archive.savedSyncTreeUri() != null
        val menuReady = ready && pendingRestoreTitle == null && !archive.busy
        openMenu(anchor) {
            item(R.string.sketchbook_new_folder, iconRes = R.drawable.ic_folder, enabled = menuReady) {
                newFolder(folder)
            }
            val hasSketches = listing?.rows?.any { it is Sketchbook.Row } == true
            item(R.string.sketchbook_select_multi, iconRes = R.drawable.ic_lasso, enabled = menuReady && hasSketches && !bulkSelecting) {
                bulkSelecting = true
                bulkSelected.clear()
                updateBulkBar()
                refreshCurrentList()
            }
            subMenu(R.string.sketchbook_backup_sync, iconRes = R.drawable.ic_export) {
                item(R.string.sketchbook_export_archive, iconRes = R.drawable.ic_export, enabled = menuReady) {
                    launchPicker(SketchbookArchive.createArchivePicker(), EXPORT_ARCHIVE)
                }
                item(R.string.sketchbook_import_archive, iconRes = R.drawable.ic_export, enabled = menuReady) {
                    launchPicker(SketchbookArchive.openArchivePicker(), IMPORT_ARCHIVE)
                }
                item(R.string.sketchbook_restore, iconRes = R.drawable.ic_export, enabled = menuReady) {
                    if (backups.busy) backups.report(getString(R.string.backup_busy))
                    else nameSketch(R.string.sketchbook_restore_title, R.string.sketchbook_choose_file,
                        explanation = getText(R.string.sketchbook_import_note), done = ::pickBackup)
                }
                divider()
                if (hasSyncFolder) {
                    item(R.string.sketchbook_sync_now, iconRes = R.drawable.ic_refresh, enabled = menuReady) {
                        archive.savedSyncTreeUri()?.let { runSyncToFolder(it, quiet = false) }
                    }
                    item(R.string.sketchbook_sync_auto, checked = archive.autoSyncOnClose, enabled = menuReady) {
                        archive.autoSyncOnClose = !archive.autoSyncOnClose
                    }
                }
                item(
                    labelRes = if (hasSyncFolder) R.string.sketchbook_sync_change_folder else R.string.sketchbook_sync_choose_folder,
                    iconRes = R.drawable.ic_folder,
                    enabled = menuReady,
                ) {
                    launchPicker(SketchbookArchive.openSyncFolderPicker(), CHOOSE_SYNC_FOLDER)
                }
            }
            divider()
            item(R.string.sketchbook_open_original, iconRes = R.drawable.ic_edit) {
                // Ignore an in-flight New callback as soon as we leave the list.
                ++visit
                allowActions(false)
                startActivity(Intent(this@SketchbookActivity, EditorActivity::class.java))
            }
        }
    }

    private fun launchPicker(intent: Intent, requestCode: Int) {
        try {
            startActivityForResult(intent, requestCode)
        } catch (_: ActivityNotFoundException) {
            backups.report(getString(R.string.picker_failed))
        }
    }

    private fun runSyncToFolder(treeUri: Uri, quiet: Boolean = false) {
        if (!quiet) showStatus(R.string.sketchbook_syncing_folder)
        app.archive.syncToTree(treeUri) { result ->
            if (isFinishing || isDestroyed) return@syncToTree
            result.onSuccess { s ->
                if (s.pulled > 0 || s.conflicts > 0) reload()
                if (!quiet || s.pushed > 0 || s.pulled > 0 || s.conflicts > 0 || s.failed > 0) {
                    val text = when {
                        s.failed > 0 -> getString(R.string.sketchbook_sync_partial, s.pushed, s.pulled, s.failed)
                        s.conflicts > 0 -> getString(R.string.sketchbook_sync_conflicts, s.pushed, s.pulled, s.conflicts)
                        else -> getString(R.string.sketchbook_sync_ok, s.pushed, s.pulled, s.unchanged)
                    }
                    backups.report(text)
                }
            }.onFailure {
                if (!quiet) backups.report(getString(R.string.sketchbook_archive_failed))
            }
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
        openMenu(anchor) {
            val options = listOf(Sketchbook.Order.RECENT, Sketchbook.Order.NAME_ASC, Sketchbook.Order.NAME_DESC)
            for (choice in options) {
                item(orderLabel(choice), checked = choice == order) {
                    if (choice != order) {
                        order = choice
                        viewPrefs.edit().putString("order", order.name).apply()
                        updateSortDescription()
                        reload()
                    }
                }
            }
            if (allDrawings) {
                divider()
                item(R.string.sketchbook_group_project, checked = groupByProject) {
                    groupByProject = !groupByProject
                    viewPrefs.edit().putBoolean("groupByProject", groupByProject).apply()
                    reload()
                }
            }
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
        openMenu(anchor) {
            for (destination in destinations(data)) {
                item(destination.title) {
                    chooseDestination(destination)
                }
            }
        }
    }

    private fun updateSearchUi() {
        search.visibility = if (!searching) View.VISIBLE else View.GONE
        searchBar.visibility = if (searching) View.VISIBLE else View.GONE
    }

    private fun openSearch() {
        if (!ready || searching) return
        beforeSearch = captureList()
        searching = true
        updateSearchUi()
        searchInput.requestFocus()
        searchInput.post {
            if (searching && searchInput.hasFocus()) {
                getSystemService(InputMethodManager::class.java).showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun dismissKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(searchInput.windowToken, 0)
        searchInput.clearFocus()
    }

    private fun resetSearch() {
        if (!searching) return
        searching = false
        searchInput.removeCallbacks(applySearch)
        dismissKeyboard()
        searchInput.text.clear()
        beforeSearch = null
        updateSearchUi()
    }

    private fun closeSearch() {
        if (!searching || !searchInput.isEnabled) return
        listAnchor = beforeSearch
        resetSearch()
        reload(announceLoading = false)
    }

    private fun updateModes() {
        indexMode.isSelected = !previewMode
        previewsMode.isSelected = previewMode
        grid.visibility = if (previewMode) View.VISIBLE else View.GONE
        list.visibility = if (previewMode) View.GONE else View.VISIBLE
        if (!previewMode) {
            list.divider = ColorDrawable(getColor(R.color.editor_divider))
            list.dividerHeight = dp(1).coerceAtLeast(1)
            list.setPadding(0, 0, 0, dp(8))
        }
    }

    private fun setPreviews(enabled: Boolean) {
        if (!ready || previewMode == enabled) return
        val anchor = captureList()
        previewMode = enabled
        viewPrefs.edit().putBoolean("previews", enabled).apply()
        updateModes()
        previews.dropWaiting()
        listing?.let { bindList(it.rows, anchor) }
    }

    private var openedSketchForSync = false

    override fun onResume() {
        super.onResume()
        backups.namedRestoreFinished += onRestoreFinished
        reload()
        if (openedSketchForSync) {
            openedSketchForSync = false
            if (app.archive.autoSyncOnClose && !app.archive.busy) {
                app.archive.savedSyncTreeUri()?.let { runSyncToFolder(it, quiet = true) }
            }
        }
    }

    private fun reload(announceLoading: Boolean = true) {
        searchInput.removeCallbacks(applySearch)
        val current = ++visit
        previews.dropWaiting()
        allowActions(false, allowTyping = true)
        if (backups.restoringNamed) {
            showStatus(R.string.sketchbook_restoring)
            return
        }
        if (announceLoading && !searching) showStatus(R.string.sketchbook_loading)
        val query = if (searching) searchInput.text.toString() else ""
        book.list(folder, allDrawings, order, groupByProject, query) { result ->
            if (current != visit || isFinishing) return@list
            result.onSuccess { showListing(it, query.isNotBlank()) }
                .onFailure { showStatus(R.string.sketchbook_home_list_failed) }
        }
    }

    private fun showListing(value: Sketchbook.Listing, filtered: Boolean) {
        listing = value
        folder = value.folder
        allDrawings = value.allDrawings
        updateSearchUi()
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
        showStatus(if (value.rows.isNotEmpty()) null else when {
            filtered -> R.string.sketchbook_home_no_matches
            folder == null -> R.string.sketchbook_empty
            else -> R.string.sketchbook_home_folder_empty
        })
        emptyPanel.visibility = if (value.rows.isEmpty() && !filtered) View.VISIBLE else View.GONE
        bindList(value.rows, listAnchor)
        listAnchor = null
        allowActions(true)
        if (bulkSelecting) {
            val presentIds = value.rows.filterIsInstance<Sketchbook.Row>().mapTo(HashSet()) { it.entry.id }
            bulkSelected.keys.retainAll(presentIds)
            updateBulkBar()
        }
        maybeConsumePendingShare()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureIncomingShare(intent)
        if (ready) maybeConsumePendingShare()
    }

    @Suppress("DEPRECATION")
    private fun captureIncomingShare(source: Intent?) {
        if (source?.action != Intent.ACTION_SEND) return
        val uri = source.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: return
        val mime = source.type ?: contentResolver.getType(uri) ?: return
        if (mime.startsWith("image/") || mime == "application/pdf") {
            pendingShareUri = uri
            pendingShareMime = mime
        }
    }

    private fun maybeConsumePendingShare() {
        val uri = pendingShareUri ?: return
        val mime = pendingShareMime ?: return
        if (!ready || naming != null || isFinishing) return
        pendingShareUri = null
        pendingShareMime = null
        val stamp = SimpleDateFormat("MMM d", Locale.getDefault()).format(Date())
        val suggested = getString(R.string.sketchbook_share_default_name, stamp)
            .take(Sketchbook.TITLE_LIMIT).trimEnd { it.isHighSurrogate() || it.isWhitespace() }
        nameSketch(
            heading = R.string.sketchbook_share_title,
            action = R.string.sketchbook_create,
            initial = suggested,
            explanation = getText(R.string.sketchbook_share_note),
        ) { title ->
            allowActions(false)
            showStatus(R.string.sketchbook_creating)
            val current = visit
            book.create(title, folder, lastPaperTemplate()) { result ->
                if (current != visit || isFinishing) return@create
                result.onSuccess { entry ->
                    listAnchor = captureList(entry.id)
                    previews.invalidate(entry)
                    previews.dropWaiting()
                    openedSketchForSync = true
                    val launch = NamedEditorActivity.intent(this, entry)
                        .putExtra(NamedEditorActivity.EXTRA_SHARED_URI, uri.toString())
                        .putExtra(NamedEditorActivity.EXTRA_SHARED_MIME, mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        .apply { clipData = ClipData.newRawUri("shared", uri) }
                    startActivity(launch)
                }.onFailure {
                    showStatus(R.string.sketchbook_home_create_failed)
                    allowActions(true)
                }
            }
        }
    }

    private fun exitBulkSelect() {
        if (!bulkSelecting) return
        bulkSelecting = false
        bulkSelected.clear()
        updateBulkBar()
        refreshCurrentList()
    }

    private fun updateBulkBar() {
        if (!::bulkBar.isInitialized) return
        if (!bulkSelecting) {
            bulkBar.visibility = View.GONE
            return
        }
        val count = bulkSelected.size
        bulkBar.visibility = View.VISIBLE
        bulkCount.text = getString(R.string.sketchbook_bulk_count, count)
        bulkMove.isEnabled = count > 0
        bulkMove.alpha = if (count > 0) 1f else 0.35f
        bulkDelete.isEnabled = count > 0
        bulkDelete.alpha = if (count > 0) 1f else 0.35f
    }

    private fun refreshCurrentList() {
        (activeList.adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()
    }

    private fun bulkMoveSelected() {
        val entries = bulkSelected.values.toList()
        if (entries.isEmpty()) return
        val current = listing ?: return
        val paths = current.folders.keys.map { it to current.path(it) }.sortedBy { it.second }
        val targets = listOf(null to getString(R.string.sketchbook_root)) + paths
        val dialog = EInkDialogs.showChoices(
            context = this,
            title = getString(R.string.sketchbook_move),
            items = targets.map { it.second },
            onSelected = { which ->
                val dest = targets[which].first
                exitBulkSelect()
                changeRow(R.string.sketchbook_moving, R.string.sketchbook_move_failed,
                    start = { book.moveMany(entries, dest, it) }) { reload() }
            },
        )
        moving = dialog
        dialog.setOnDismissListener { if (moving === dialog) moving = null }
    }

    private fun confirmBulkDelete() {
        val entries = bulkSelected.values.toList()
        if (entries.isEmpty()) return
        val dialog = EInkDialogs.show(
            context = this,
            title = getString(R.string.sketchbook_bulk_delete_title),
            message = getString(R.string.sketchbook_bulk_delete_message, entries.size),
            positiveText = getString(R.string.sketchbook_delete_confirm),
            onPositive = {
                exitBulkSelect()
                changeRow(R.string.sketchbook_deleting, R.string.sketchbook_delete_failed,
                    start = { book.deleteMany(entries, it) }) {
                    entries.forEach(previews::invalidate)
                    reload()
                }
            },
            negativeText = getString(android.R.string.cancel),
        )
        moving = dialog
        dialog.setOnDismissListener { if (moving === dialog) moving = null }
    }

    private data class ListAnchor(val key: String?, val position: Int, val offset: Int) {
        fun save() = Bundle().apply {
            putString("key", key)
            putInt("position", position)
            putInt("offset", offset)
        }

        companion object {
            fun restore(bundle: Bundle?) = bundle?.let { ListAnchor(it.getString("key"), it.getInt("position"), it.getInt("offset")) }
        }
    }

    private fun Sketchbook.Item.anchorKey(): String = when (this) {
        is Sketchbook.Row -> "drawing:${entry.id}"
        is SketchFolders.Folder -> "folder:$id"
        is Sketchbook.ProjectHeading -> "project:$folder"
    }

    private fun captureList(opened: UUID? = null): ListAnchor? {
        val rows = listing?.rows ?: return null
        val container = activeList
        val first = container.firstVisiblePosition
        val key = opened?.let { "drawing:$it" }
        if (key == null && container.childCount == 0) return null
        val openedIndex = if (key == null) -1 else rows.indexOfFirst { it.anchorKey() == key }
        val child = container.getChildAt(openedIndex - first)
        val offset = (child ?: if (opened == null) container.getChildAt(0) else null)?.top?.minus(container.paddingTop) ?: 0
        return ListAnchor(key ?: rows.getOrNull(first)?.anchorKey(),
            if (child == null) first else openedIndex, offset)
    }

    private fun bindList(rows: List<Sketchbook.Item>, anchor: ListAnchor?) {
        if (previewMode) {
            list.adapter = null
            grid.adapter = SketchRows(rows, gridMode = true)
        } else {
            grid.adapter = null
            list.adapter = SketchRows(rows, gridMode = false)
        }
        if (anchor == null || rows.isEmpty()) return
        val match = anchor.key?.let { key -> rows.indexOfFirst { it.anchorKey() == key } } ?: -1
        val position = if (match >= 0) match else anchor.position.coerceIn(0, rows.lastIndex)
        if (previewMode) {
            grid.setSelection(position)
        } else {
            list.setSelectionFromTop(position, anchor.offset)
        }
    }

    private fun goUp() {
        val here = folder ?: return
        listAnchor = null
        folder = listing?.folders?.get(here)?.parent
        reload()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION") // Sketchbook opts out of predictive back.
    override fun onBackPressed() {
        when {
            pendingRestoreTitle != null || (!allDrawings && folder == null) -> super.onBackPressed()
            searching && searchInput.isEnabled -> closeSearch()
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
        if (ready && listAnchor == null) listAnchor = captureList()
        ++visit
        searchInput.removeCallbacks(applySearch)
        backups.namedRestoreFinished -= onRestoreFinished
        previews.dropWaiting()
        activeMenu?.dismiss()
        activeMenu = null
        moving?.dismiss()
        moving = null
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
        outState.putBoolean("searching", searching)
        if (searching) outState.putString("query", searchInput.text.toString())
        outState.putBundle("listAnchor", (listAnchor ?: if (ready) captureList() else null)?.save())
        outState.putBundle("beforeSearch", beforeSearch?.save())
    }

    private fun showStatus(label: Int?) {
        status.text = label?.let(::getText)
        status.visibility = if (label == null) View.GONE else View.VISIBLE
        if (::emptyPanel.isInitialized) emptyPanel.visibility = View.GONE
    }

    private fun allowActions(enabled: Boolean, allowTyping: Boolean = false) {
        ready = enabled
        if (::emptyCreate.isInitialized) emptyCreate.isEnabled = enabled
        searchInput.isEnabled = enabled || allowTyping
        closeSearchButton.isEnabled = searchInput.isEnabled
        if (!searchInput.isEnabled) searchInput.removeCallbacks(applySearch)
        newSketch.isEnabled = enabled
        indexMode.isEnabled = enabled
        previewsMode.isEnabled = enabled
        sort.isEnabled = enabled
        search.isEnabled = enabled
        showFolders.isEnabled = enabled && pendingRestoreTitle == null
        shelf.isEnabled = enabled
        for (i in 0 until shelf.childCount) shelf.getChildAt(i).isEnabled = enabled && pendingRestoreTitle == null
        up.isEnabled = enabled && pendingRestoreTitle == null
        list.isEnabled = enabled
        grid.isEnabled = enabled
        val container = activeList
        for (i in 0 until container.childCount) updateRowActions(container.getChildAt(i))
    }

    private fun updateRowActions(row: View) {
        val open = row.findViewById<Button>(R.id.sketchbook_open) ?: return
        open.isEnabled = ready
        row.findViewById<View>(R.id.sketchbook_row_card)?.let { card ->
            if (card.isClickable) card.isEnabled = ready
        }
        row.findViewById<View>(R.id.sketchbook_row_more)?.isEnabled = ready && pendingRestoreTitle == null
        row.findViewById<View>(R.id.sketchbook_preview)?.isEnabled = ready
        row.findViewById<View>(R.id.sketchbook_folder_frame)?.isEnabled = ready
        row.findViewById<View>(R.id.sketchbook_row_path)?.isEnabled = ready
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
            listAnchor = null
            resetSearch()
            folder = item.id
            allDrawings = item.allDrawings
            updateSearchUi()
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

    private inner class SketchRows(entries: List<Sketchbook.Item>, private val gridMode: Boolean) :
        ArrayAdapter<Sketchbook.Item>(
            this@SketchbookActivity,
            if (gridMode) R.layout.sketchbook_grid_card else R.layout.sketchbook_item,
            entries,
        ) {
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
            val layoutId = if (gridMode) R.layout.sketchbook_grid_card else R.layout.sketchbook_item
            val row = convertView ?: layoutInflater.inflate(layoutId, parent, false)
            val card = row.findViewById<View>(R.id.sketchbook_row_card)
            card.setOnClickListener(null)
            card.setOnLongClickListener(null)
            card.isClickable = false
            card.isLongClickable = false
            card.isEnabled = true
            if (!gridMode) {
                card.background = null
                card.setPadding(0, dp(2), 0, dp(2))
                row.setPadding(0, 0, 0, 0)
            }
            val image = row.findViewById<ImageView>(R.id.sketchbook_preview)
            image.tag = null
            image.setImageDrawable(null)
            image.setOnClickListener(null)
            image.setOnLongClickListener(null)
            image.isClickable = false
            image.isLongClickable = false
            image.visibility = View.GONE
            row.findViewById<View>(R.id.sketchbook_folder_frame)?.apply {
                setOnClickListener(null)
                setOnLongClickListener(null)
                isClickable = false
                isLongClickable = false
                visibility = View.GONE
            }
            row.findViewById<TextView>(R.id.sketchbook_row_path).apply {
                setOnClickListener(null)
                setOnLongClickListener(null)
                isClickable = false
                isLongClickable = false
                visibility = View.GONE
            }
            when (item) {
                is SketchFolders.Folder -> bindFolder(row, card, item)
                is Sketchbook.Row -> bindSketch(row, card, image, item)
                is Sketchbook.ProjectHeading -> error("Project heading already bound")
            }
            updateRowActions(row)
            return row
        }

        private fun bindFolder(row: View, card: View, item: SketchFolders.Folder) {
            fun openFolderIfReady() {
                if (ready && naming == null && pendingRestoreTitle == null) {
                    listAnchor = null
                    folder = item.id
                    reload()
                }
            }
            val more = row.findViewById<View>(R.id.sketchbook_row_more)
            fun openFolderMenu(): Boolean {
                if (!ready || naming != null || pendingRestoreTitle != null) return false
                showFolderActions(more, item)
                return true
            }
            if (gridMode) {
                card.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                card.setOnClickListener { openFolderIfReady() }
                card.setOnLongClickListener { openFolderMenu() }
                row.findViewById<View>(R.id.sketchbook_folder_frame)?.visibility = View.VISIBLE
                row.findViewById<View>(R.id.sketchbook_card_badges)?.visibility = View.GONE
            }
            row.findViewById<Button>(R.id.sketchbook_open).apply {
                text = item.title
                typeface = if (gridMode) semibold else regular
                setCompoundDrawablesRelativeWithIntrinsicBounds(
                    if (gridMode) 0 else R.drawable.ic_folder, 0, 0, 0)
                contentDescription = getString(R.string.sketchbook_open_folder, item.title)
                setOnClickListener { openFolderIfReady() }
                setOnLongClickListener { openFolderMenu() }
            }
            bindActions(row, getString(R.string.sketchbook_folder_actions, item.title)) {
                showFolderActions(it, item)
            }
        }

        private fun bindSketch(row: View, card: View, image: ImageView, item: Sketchbook.Row) {
            val entry = item.entry
            val checked = bulkSelecting && entry.id in bulkSelected
            fun openIfReady() {
                if (bulkSelecting) {
                    if (entry.id in bulkSelected) bulkSelected.remove(entry.id) else bulkSelected[entry.id] = entry
                    updateBulkBar()
                    notifyDataSetChanged()
                    return
                }
                if (ready && naming == null && moving == null) open(entry)
            }
            val more = row.findViewById<View>(R.id.sketchbook_row_more)
            fun openSketchMenu(): Boolean {
                if (bulkSelecting) {
                    openIfReady()
                    return true
                }
                if (!ready || naming != null || pendingRestoreTitle != null) return false
                showRowActions(more, item)
                return true
            }
            if (gridMode) {
                card.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                card.setOnClickListener { openIfReady() }
                card.setOnLongClickListener { openSketchMenu() }
                image.tag = entry
                image.visibility = View.VISIBLE
                previews.request(entry) { bitmap ->
                    if (image.tag == entry && previewMode) image.setImageBitmap(bitmap)
                }
                val showGrid = item.paperGrid != PaperGrid.NONE
                val showPin = item.pinned
                row.findViewById<View>(R.id.sketchbook_card_badges)?.visibility =
                    if (showGrid || showPin) View.VISIBLE else View.GONE
                row.findViewById<ImageView>(R.id.sketchbook_card_grid)?.apply {
                    visibility = if (showGrid) View.VISIBLE else View.GONE
                    if (showGrid) setImageResource(PaperTemplatePicker.iconRes(item.paperGrid))
                }
                row.findViewById<View>(R.id.sketchbook_card_pin)?.visibility =
                    if (showPin) View.VISIBLE else View.GONE
            }
            val place = if (allDrawings) item.folder?.let { listing?.path(it) }
                ?: getString(R.string.sketchbook_root) else null
            val pathText = if (allDrawings && groupByProject) listing?.let {
                it.path(item.folder, excluding = it.project(item.folder)).takeIf(String::isNotEmpty)
            } else place
            val timeText = formatRelativeTime(item.inkModifiedAt)
            val subtitle = listOfNotNull(pathText, timeText).joinToString(" \u00B7 ").takeIf(String::isNotEmpty)
            row.findViewById<TextView>(R.id.sketchbook_row_path).apply {
                if (subtitle != null) {
                    text = subtitle
                    visibility = View.VISIBLE
                    if (!gridMode) setOnClickListener { openIfReady() }
                } else {
                    visibility = View.GONE
                }
            }
            row.findViewById<Button>(R.id.sketchbook_open).apply {
                val baseTitle = if (item.pinned) getString(R.string.sketchbook_pinned_title, entry.title) else entry.title
                text = if (bulkSelecting) (if (checked) "☑ $baseTitle" else "☐ $baseTitle") else baseTitle
                typeface = if (gridMode) semibold else regular
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
                val openLabel = getString(
                    if (item.pinned) R.string.sketchbook_open_pinned_action else R.string.sketchbook_open_action, entry.title)
                contentDescription = if (place == null) openLabel else getString(R.string.sketchbook_open_in, openLabel, place)
                setOnClickListener { openIfReady() }
                setOnLongClickListener { openSketchMenu() }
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
        openMenu(anchor) {
            item(R.string.sketchbook_rename, iconRes = R.drawable.ic_edit) {
                nameSketch(R.string.sketchbook_rename_folder, R.string.sketchbook_rename, item.title,
                    validate = SketchFolders::validTitle) { title ->
                    changeRow(R.string.sketchbook_renaming, R.string.sketchbook_folder_failed,
                        start = { book.renameFolder(item, title, it) }) { reload() }
                }
            }
            item(R.string.sketchbook_move_folder, iconRes = R.drawable.ic_folder, enabled = folderMoveTargets(item).isNotEmpty()) {
                chooseFolderParent(item)
            }
            divider()
            item(R.string.sketchbook_delete_folder, iconRes = R.drawable.ic_trash, destructive = true) {
                confirmDeleteFolder(item)
            }
        }
    }

    private fun folderMoveTargets(item: SketchFolders.Folder): List<Pair<UUID?, String>> {
        val current = listing ?: return emptyList()
        fun isSelfOrDescendant(candidate: UUID): Boolean {
            var cur: UUID? = candidate
            val seen = HashSet<UUID>()
            while (cur != null && seen.add(cur)) {
                if (cur == item.id) return true
                cur = current.folders[cur]?.parent
            }
            return false
        }
        val paths = current.folders.keys.filterNot(::isSelfOrDescendant)
            .map { it to current.path(it) }.sortedBy { it.second }
        return (listOf(null to getString(R.string.sketchbook_root)) + paths).filter { it.first != item.parent }
    }

    private fun chooseFolderParent(item: SketchFolders.Folder) {
        val targets = folderMoveTargets(item)
        if (targets.isEmpty()) return
        val dialog = EInkDialogs.showChoices(
            context = this,
            title = getString(R.string.sketchbook_move_folder),
            items = targets.map { it.second },
            onSelected = { which ->
                changeRow(R.string.sketchbook_moving_folder, R.string.sketchbook_folder_failed,
                    start = { book.moveFolder(item, targets[which].first, it) }) { reload() }
            },
        )
        moving = dialog
        dialog.setOnDismissListener { if (moving === dialog) moving = null }
    }

    private fun confirmDeleteFolder(item: SketchFolders.Folder) {
        val dialog = EInkDialogs.show(
            context = this,
            title = getString(R.string.sketchbook_delete_folder_title),
            message = getString(R.string.sketchbook_delete_folder_message, item.title),
            positiveText = getString(R.string.sketchbook_delete_confirm),
            onPositive = {
                changeRow(R.string.sketchbook_deleting_folder, R.string.sketchbook_delete_folder_failed,
                    start = { book.deleteFolder(item, it) }) { reload() }
            },
            negativeText = getString(android.R.string.cancel),
        )
        moving = dialog
        dialog.setOnDismissListener { if (moving === dialog) moving = null }
    }

    private fun confirmDeleteSketch(item: Sketchbook.Row) {
        val dialog = EInkDialogs.show(
            context = this,
            title = getString(R.string.sketchbook_delete_title),
            message = getString(R.string.sketchbook_delete_message, item.entry.title),
            positiveText = getString(R.string.sketchbook_delete_confirm),
            onPositive = {
                changeRow(R.string.sketchbook_deleting, R.string.sketchbook_delete_failed,
                    start = { book.delete(item.entry, it) }) {
                    previews.invalidate(item.entry)
                    reload()
                }
            },
            negativeText = getString(android.R.string.cancel),
        )
        moving = dialog
        dialog.setOnDismissListener { if (moving === dialog) moving = null }
    }

    private fun showRowActions(anchor: View, item: Sketchbook.Row) {
        openMenu(anchor) {
            item(R.string.sketchbook_rename, iconRes = R.drawable.ic_edit) {
                nameSketch(R.string.sketchbook_rename_title, R.string.sketchbook_rename, item.entry.title) {
                    rename(item.entry, it)
                }
            }
            item(R.string.sketchbook_duplicate, iconRes = R.drawable.ic_add) {
                val title = getString(R.string.sketchbook_copy_name, item.entry.title)
                    .take(Sketchbook.TITLE_LIMIT).trimEnd { it.isHighSurrogate() || it.isWhitespace() }
                nameSketch(R.string.sketchbook_duplicate_title, R.string.sketchbook_make_copy, title) { name ->
                    changeRow(R.string.sketchbook_duplicating, R.string.sketchbook_duplicate_failed,
                        start = { book.duplicate(item.entry, name, it) }, complete = ::open)
                }
            }
            item(R.string.sketchbook_use_as_template, iconRes = R.drawable.ic_template_square) {
                val stamp = SimpleDateFormat("MMM d", Locale.getDefault()).format(Date())
                val suffix = " · $stamp"
                val maxBase = (Sketchbook.TITLE_LIMIT - suffix.length).coerceAtLeast(1)
                val base = item.entry.title.take(maxBase).trimEnd { it.isHighSurrogate() || it.isWhitespace() }
                val suggested = "$base$suffix".take(Sketchbook.TITLE_LIMIT).trimEnd { it.isHighSurrogate() || it.isWhitespace() }
                var lockedOnly = false
                val toggle = CheckBox(this@SketchbookActivity).apply {
                    setText(R.string.sketchbook_template_locked_only)
                    textSize = 13.5f
                    setTextColor(getColor(R.color.editor_ink))
                    buttonTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.editor_ink))
                    isChecked = false
                    setOnCheckedChangeListener { _, checked -> lockedOnly = checked }
                }
                nameSketch(
                    heading = R.string.sketchbook_template_title,
                    action = R.string.sketchbook_create,
                    initial = suggested,
                    explanation = getString(R.string.sketchbook_template_note, item.entry.title),
                    extraContent = toggle,
                ) { name ->
                    changeRow(
                        R.string.sketchbook_creating_template,
                        R.string.sketchbook_duplicate_failed,
                        start = { book.createFromTemplate(item.entry, name, folder ?: item.folder, lockedOnly, it) },
                        complete = ::open,
                    )
                }
            }
            item(R.string.sketchbook_move, iconRes = R.drawable.ic_folder, enabled = listing?.folders?.isNotEmpty() == true || item.folder != null) {
                chooseFolder(item)
            }
            item(if (item.pinned) R.string.sketchbook_unpin else R.string.sketchbook_pin, iconRes = R.drawable.ic_bookmark) {
                changeRow(R.string.sketchbook_updating_pin, R.string.sketchbook_pin_failed,
                    start = { book.setPinned(item.entry, !item.pinned, it) }) { reload() }
            }
            divider()
            item(R.string.sketchbook_delete, iconRes = R.drawable.ic_trash, destructive = true) {
                confirmDeleteSketch(item)
            }
        }
    }

    private fun chooseFolder(item: Sketchbook.Row) {
        val current = listing ?: return
        val paths = current.folders.keys.map { it to current.path(it) }.sortedBy { it.second }
        val targets = (listOf(null to getString(R.string.sketchbook_root)) + paths).filter { it.first != item.folder }
        if (targets.isEmpty()) return
        val dialog = EInkDialogs.showChoices(
            context = this,
            title = getString(R.string.sketchbook_move),
            items = targets.map { it.second },
            onSelected = { which ->
                changeRow(R.string.sketchbook_moving, R.string.sketchbook_move_failed,
                    start = { book.move(item.entry, targets[which].first, it) }) { reload() }
            },
        )
        moving = dialog
        dialog.setOnDismissListener { if (moving === dialog) moving = null }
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
        listAnchor = captureList(entry.id)
        allowActions(false)
        if (searching) dismissKeyboard()
        previews.invalidate(entry) // Its saved ink can change before we return to this list.
        previews.dropWaiting()
        openedSketchForSync = true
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

    private fun lastPaperTemplate(): PaperGrid {
        val saved = viewPrefs.getString("paperTemplate", null)
        return PaperGrid.entries.firstOrNull { it.name == saved } ?: PaperGrid.NONE
    }

    private fun buildPaperTemplatePicker(initial: PaperGrid, onSelect: (PaperGrid) -> Unit): View {
        val muted = getColor(R.color.editor_disabled)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val heading = TextView(this).apply {
            setText(R.string.sketchbook_paper_template)
            textSize = 13f
            typeface = semibold
            setTextColor(muted)
            includeFontPadding = false
        }
        container.addView(heading, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) })
        container.addView(
            PaperTemplatePicker.buildTileRow(this, initial, compact = false, onSelect = onSelect),
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        return container
    }

    private fun nameSketch(heading: Int, action: Int, initial: String = "",
        validate: (String) -> String? = Sketchbook::validTitle, explanation: CharSequence? = null,
        extraContent: View? = null, done: (String) -> Unit) {
        val input = EInkDialogs.styleInput(this, EditText(this)).apply {
            hint = getText(R.string.sketchbook_name)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setSingleLine()
            filters = arrayOf(InputFilter.LengthFilter(Sketchbook.TITLE_LIMIT))
            if (initial.isNotEmpty()) {
                setText(initial)
                setSelection(length())
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(input, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            if (extraContent != null) {
                addView(extraContent, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(20) })
            }
        }
        var submitted = false
        var dialogRef: Dialog? = null
        val dialog = EInkDialogs.show(
            context = this,
            title = getString(heading),
            message = explanation,
            contentView = content,
            positiveText = getString(action),
            dismissOnPositive = false,
            onPositive = {
                if (!submitted) {
                    val title = validate(input.text.toString())
                    if (title == null) {
                        input.error = getString(R.string.sketchbook_name_required)
                        showStatus(R.string.sketchbook_name_required)
                    } else {
                        submitted = true
                        dialogRef?.dismiss()
                        done(title)
                    }
                }
            },
            negativeText = getString(android.R.string.cancel),
        )
        dialogRef = dialog
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_DONE) false else {
                val title = validate(input.text.toString())
                if (title == null) {
                    input.error = getString(R.string.sketchbook_name_required)
                } else if (!submitted) {
                    submitted = true
                    dialog.dismiss()
                    done(title)
                }
                true
            }
        }
        dialog.setOnDismissListener { if (naming === dialog) naming = null }
        naming = dialog
        @Suppress("DEPRECATION") // Keep input modal clear of soft keyboard across API 29-32.
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
        )
        input.requestFocus()
        input.post {
            if (naming === dialog && input.hasFocus()) {
                getSystemService(InputMethodManager::class.java)
                    .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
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
        val uri = data?.data
        when (requestCode) {
            RESTORE -> {
                val title = pendingRestoreTitle ?: return
                val destination = pendingRestoreFolder
                pendingRestoreTitle = null
                pendingRestoreFolder = null
                when {
                    resultCode == RESULT_CANCELED -> backups.report(getString(R.string.picker_canceled))
                    resultCode != RESULT_OK || uri == null -> backups.report(getString(R.string.picker_failed))
                    else -> backups.restoreNamed(title, uri, destination)
                }
            }
            EXPORT_ARCHIVE -> {
                when {
                    resultCode == RESULT_CANCELED -> backups.report(getString(R.string.picker_canceled))
                    resultCode != RESULT_OK || uri == null -> backups.report(getString(R.string.picker_failed))
                    else -> {
                        showStatus(R.string.sketchbook_exporting_archive)
                        app.archive.exportZip(uri) { result ->
                            if (isFinishing || isDestroyed) return@exportZip
                            result.onSuccess { s ->
                                backups.report(getString(R.string.sketchbook_export_archive_ok, s.sketches, s.folders))
                            }.onFailure {
                                backups.report(getString(R.string.sketchbook_archive_failed))
                            }
                        }
                    }
                }
            }
            IMPORT_ARCHIVE -> {
                when {
                    resultCode == RESULT_CANCELED -> backups.report(getString(R.string.picker_canceled))
                    resultCode != RESULT_OK || uri == null -> backups.report(getString(R.string.picker_failed))
                    else -> {
                        showStatus(R.string.sketchbook_importing_archive)
                        app.archive.importZip(uri) { result ->
                            if (isFinishing || isDestroyed) return@importZip
                            result.onSuccess { s ->
                                backups.report(getString(R.string.sketchbook_import_archive_ok, s.sketches, s.folders))
                                reload()
                            }.onFailure {
                                backups.report(getString(R.string.sketchbook_archive_failed))
                            }
                        }
                    }
                }
            }
            CHOOSE_SYNC_FOLDER -> {
                when {
                    resultCode == RESULT_CANCELED -> backups.report(getString(R.string.picker_canceled))
                    resultCode != RESULT_OK || uri == null -> backups.report(getString(R.string.picker_failed))
                    else -> {
                        app.archive.rememberSyncTree(uri)
                        runSyncToFolder(uri)
                    }
                }
            }
        }
    }

    private fun create(title: String, destination: UUID?, grid: PaperGrid = PaperGrid.NONE) {
        allowActions(false)
        showStatus(R.string.sketchbook_creating)
        val current = visit
        book.create(title, destination, grid) { result ->
            if (current != visit || isFinishing) return@create
            result.onSuccess(::open).onFailure {
                showStatus(R.string.sketchbook_home_create_failed)
                allowActions(true)
            }
        }
    }

    private fun formatRelativeTime(epochMs: Long): String? {
        if (epochMs <= 0L) return null
        val diff = System.currentTimeMillis() - epochMs
        return when {
            diff < 60_000L -> getString(R.string.sketchbook_time_just_now)
            diff < 3_600_000L -> getString(R.string.sketchbook_time_minutes, (diff / 60_000L).coerceAtLeast(1L))
            diff < 86_400_000L -> getString(R.string.sketchbook_time_hours, (diff / 3_600_000L).coerceAtLeast(1L))
            diff < 172_800_000L -> getString(R.string.sketchbook_time_yesterday)
            else -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(epochMs))
        }
    }

    private companion object {
        const val RESTORE = 12
        const val EXPORT_ARCHIVE = 20
        const val IMPORT_ARCHIVE = 21
        const val CHOOSE_SYNC_FOLDER = 22
    }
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
        const val EXTRA_SHARED_URI = "sharedUri"
        const val EXTRA_SHARED_MIME = "sharedMime"

        fun intent(context: Context, entry: Sketchbook.Entry) = Intent(context, NamedEditorActivity::class.java)
            .putExtra(ID, entry.id.toString())
            .putExtra(TITLE, entry.title)
            .putExtra(STORAGE, entry.storage.titleFile)
    }
}
