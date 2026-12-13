package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.view.Gravity
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.PopupWindow
import android.widget.Toast
import java.io.FileDescriptor
import java.io.PrintWriter
import java.lang.ref.WeakReference
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.ViewBookmark
import org.sketchfield.core.canvas.ViewBookmarks
import org.sketchfield.core.document.ImageAsset
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.InkColor
import org.sketchfield.prototype.checkpoint.EditorSession.Attachment
import org.sketchfield.prototype.checkpoint.EditorSession.EditResult
import org.sketchfield.prototype.checkpoint.EditorSession.Status

open class EditorActivity : Activity() {
    internal open val slot = Sheet.ORIGINAL
    internal open val namedSketch: Sketchbook.Entry? get() = null
    private val app get() = application as EditorApplication
    private val toolPreferences by lazy { getSharedPreferences("editor-tools", MODE_PRIVATE) }
    private val trial get() = if (slot == Sheet.ORIGINAL && namedSketch == null) app.editDispatchTrial else null
    private data class SavedExport(val revision: Long, val sketchId: String?, val region: ViewPng.Region?)

    private var picker = 0
    private var selectedExport: SavedExport? = null
    private var imageLayer = 0L // Retain the requested destination across the picker, never pick another layer.
    private var loadingImage = false
    private var pendingImage: ImageAsset? = null
    private lateinit var sheet: EditorPane
    private lateinit var toolbar: EditorToolbar
    private lateinit var overview: View
    private lateinit var undo: View
    private lateinit var redo: View
    private lateinit var drawingTool: View
    private lateinit var inkWidth: ImageButton
    private lateinit var inkColor: ImageButton
    private lateinit var inkEraser: ImageButton
    private lateinit var inkPopover: InkPopover
    private lateinit var brushes: Map<InkStyle, ImageButton>
    private lateinit var layers: View
    private var attachment: Attachment? = null
    private var namedViewPending = true
    private var layerPanel: LayerPanel? = null
    private var layerPopup: PopupWindow? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.editor)
        if (Build.VERSION.SDK_INT >= 30) {
            val darkIcons = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            window.insetsController?.setSystemBarsAppearance(darkIcons, darkIcons)
        }
        val sheetView = findViewById<View>(R.id.sheet)
        sheet = sheetView as EditorPane
        toolbar = findViewById(R.id.toolbar)
        overview = findViewById(R.id.overview)
        overview.setOnClickListener { sheet.overview() }
        undo = findViewById(R.id.undo)
        redo = findViewById(R.id.redo)
        redo.setOnClickListener { history(StrokeDocument::redo) }
        drawingTool = findViewById(R.id.drawing_tool)
        drawingTool.setOnClickListener { if (sheet.page.imageSelection.enabled) setImageMode(false) else showToolMenu(it) }
        sheetView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> finishImageImport() }
        layers = findViewById(R.id.layers)
        if (trial != null) layers.visibility = View.GONE
        layers.setOnClickListener { showLayers() }
        if (slot == Sheet.RECOVERED) toolbar.showRecoveredTitle()
        namedSketch?.let {
            sheet.page.eraseWithNib = savedInstanceState?.getBoolean(NIB_ERASER) == true
            sheet.page.lineTool = savedInstanceState?.getBoolean(LINE_TOOL) == true
            sheet.page.partialErase = savedInstanceState?.getBoolean(PARTIAL_ERASE) == true
            val size = toolPreferences.getInt(PEN_SIZE, PenSize.MEDIUM.wire)
            val style = toolPreferences.getInt(PEN_STYLE, InkStyle.PEN.wire)
            val color = toolPreferences.getInt(INK_COLOR, InkColor.BLACK.wire)
            sheet.page.penSize = PenSize.entries.firstOrNull { it.wire == size } ?: PenSize.MEDIUM
            sheet.page.penStyle = InkStyle.entries.firstOrNull { it.wire == style } ?: InkStyle.PEN
            sheet.page.inkColor = InkColor.entries.firstOrNull { it.wire == color } ?: InkColor.BLACK
            sheet.page.recognizeShapes = savedInstanceState?.getBoolean(SHAPE_HOLD) == true
            sheet.page.undoGesture = { history(StrokeDocument::undo) }
            toolbar.showNamedTitle(it.title, sheet.page.eraseWithNib)
            redo.visibility = View.VISIBLE
            overview.visibility = View.GONE
            setupInkStrip()
            // Recovery can finish before the first layout. If so, finish opening at the
            // first usable sheet size, before its drawing or input is enabled.
            sheetView.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (sheetView.width > 0 && sheetView.height > 0) {
                        sheetView.viewTreeObserver.removeOnPreDrawListener(this)
                        if (namedViewPending) attachment?.let(::render)
                    }
                    return true
                }
            })
        }
        savedInstanceState?.let { state ->
            picker = state.getInt("picker")
            imageLayer = state.getLong("imageLayer")
            if (state.getBoolean("imageInterrupted")) message(R.string.image_import_interrupted)
            val revision = state.getLong("exportRevision", -1L)
            if (revision >= 0) {
                val region = state.getBundle("exportRegion")?.let {
                    ViewPng.Region(it.getInt("width"), it.getInt("height"),
                        it.getDouble("left", Double.NaN), it.getDouble("top", Double.NaN),
                        it.getDouble("scale", Double.NaN), it.getDouble("angle"))
                }
                selectedExport = SavedExport(revision, state.getString("exportEntryId"), region)
            }
        }
        findViewById<View>(R.id.more).setOnClickListener(::showMenu)
        if (namedSketch != null) (sheet as? EditorSheet)?.enableNamedInk()
        sheet.page.commitEdit = ::edit
        sheet.page.onLayerBlocked = { Toast.makeText(this, R.string.layer_not_editable, Toast.LENGTH_SHORT).show() }
        toolbar.onRetry = { attachment?.retry() }
        undo.setOnClickListener { history(StrokeDocument::undo) }
    }

    private fun showMenu(anchor: View) {
        val editor = attachment ?: return
        val popup = PopupMenu(this, anchor)
        with(popup.menu) {
            val sketch = namedSketch
            if (sketch == null) {
                add(R.string.redo).apply {
                    isEnabled = editor.document?.canRedo == true
                    setOnMenuItemClickListener { history(StrokeDocument::redo); true }
                }
            } else {
                add(R.string.overview).apply {
                    isEnabled = overview.isEnabled
                    setOnMenuItemClickListener { sheet.overview(); true }
                }
                addSubMenu(R.string.saved_views).apply {
                    val saved = app.sketchbook.bookmarks(sketch)
                    add(R.string.save_current_view).setOnMenuItemClickListener {
                        promptSaveBookmark(sketch)
                        true
                    }
                    for (bm in saved) {
                        add(bm.name).setOnMenuItemClickListener {
                            sheet.cancelGesture()
                            if (sheet.page.restoreCenter(bm.center)) sheet.page.redraw()
                            true
                        }
                    }
                    if (saved.isNotEmpty()) {
                        add(R.string.delete_saved_view).setOnMenuItemClickListener {
                            promptDeleteBookmark(sketch)
                            true
                        }
                    }
                }
                addSubMenu(R.string.paper_grid).apply {
                    for ((grid, label) in listOf(
                        PaperGrid.NONE to R.string.grid_none,
                        PaperGrid.DOTS to R.string.grid_dots,
                        PaperGrid.SQUARE to R.string.grid_square,
                        PaperGrid.LINED to R.string.grid_lined,
                        PaperGrid.ISOMETRIC to R.string.grid_isometric,
                    )) {
                        add(GRID_OPTIONS, Menu.NONE, Menu.NONE, label).apply {
                            isChecked = sheet.page.paperGrid == grid
                            setOnMenuItemClickListener {
                                sheet.page.paperGrid = grid
                                app.sketchbook.setPaperGrid(sketch, grid)
                                true
                            }
                        }
                    }
                    setGroupCheckable(GRID_OPTIONS, true, true)
                }
                add(R.string.sketchbook_return).setOnMenuItemClickListener { returnToSketchbook(); true }
            }
            if (trial == null) {
                val doc = editor.document
                if (doc != null) {
                    val ready = picker == 0 && !loadingImage
                    add(R.string.image_paste).apply {
                        isEnabled = ready
                        setOnMenuItemClickListener { pasteImage(); true }
                    }
                    add(R.string.image_insert).apply {
                        isEnabled = ready
                        setOnMenuItemClickListener { pick(INSERT_IMAGE); true }
                    }
                    val editing = sheet.page.imageSelection.enabled
                    if (doc.hasImages || editing) {
                        add(if (editing) R.string.image_done else R.string.image_edit).setOnMenuItemClickListener {
                            setImageMode(!editing)
                            if (!editing) message(R.string.image_edit_help)
                            true
                        }
                    }
                    val selected = sheet.page.imageSelection.selected(doc)
                    if (selected != null) add(R.string.image_delete).setOnMenuItemClickListener {
                        history { it.deleteImage(selected.id) }; true
                    }
                    if (sheet.page.strokeSelection.enabled && sheet.page.strokeSelection.hasSelection) {
                        val ids = sheet.page.strokeSelection.selected.toSet()
                        add(R.string.selection_duplicate).setOnMenuItemClickListener {
                            var copied: List<Long> = emptyList()
                            history { copied = it.duplicateStrokes(ids, 24.0, 24.0).map { s -> s.id } }
                            if (copied.isNotEmpty()) sheet.page.strokeSelection.setSelection(copied)
                            true
                        }
                        add(R.string.selection_restyle).setOnMenuItemClickListener {
                            history { it.restyleStrokes(ids, color = sheet.page.inkColor, size = sheet.page.penSize) }
                            true
                        }
                        val layerTargets = doc.layers.filter { it.id != doc.activeLayerId && it.visible && !it.locked }
                        if (layerTargets.isNotEmpty()) {
                            add(R.string.selection_move_layer).setOnMenuItemClickListener {
                                promptMoveSelectionToLayer(ids, layerTargets)
                                true
                            }
                        }
                        add(R.string.selection_delete).setOnMenuItemClickListener {
                            history { it.deleteStrokes(ids) }
                            sheet.page.strokeSelection.clearSelection()
                            true
                        }
                        add(R.string.selection_clear).setOnMenuItemClickListener {
                            sheet.page.strokeSelection.clearSelection()
                            true
                        }
                    }
                }
                val transfers = app.backups
                val revision = editor.document?.revision?.takeIf { editor.status == Status.SAVED }
                val ready = !transfers.busy && picker == 0
                if (sketch == null) add(R.string.backup_heading).isEnabled = false
                add(revision?.let { getString(R.string.export_saved, it) } ?: getString(R.string.export_disabled)).apply {
                    isEnabled = ready && revision != null
                    setOnMenuItemClickListener { pick(EXPORT, revision); true }
                }
                if (sketch != null) {
                    add(R.string.export_view_png).apply {
                        isEnabled = ready && revision != null
                        setOnMenuItemClickListener { pick(EXPORT_PNG, revision); true }
                    }
                    add(R.string.export_svg).apply {
                        isEnabled = ready && revision != null
                        setOnMenuItemClickListener { pick(EXPORT_SVG, revision); true }
                    }
                    add(R.string.export_view_pdf).apply {
                        isEnabled = ready && revision != null
                        setOnMenuItemClickListener { pick(EXPORT_PDF, revision); true }
                    }
                } else {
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
                }
                transfers.notice?.let { add(it).isEnabled = false }
            }
        }
        showSheetPopup(popup)
    }

    private fun promptSaveBookmark(sketch: Sketchbook.Entry) {
        val current = app.sketchbook.bookmarks(sketch)
        if (current.size >= ViewBookmarks.MAX_COUNT) {
            message(R.string.saved_view_limit)
            return
        }
        val center = sheet.page.captureCenter() ?: return
        val input = EditText(this).apply {
            hint = getString(R.string.save_view_hint)
            setSingleLine(true)
            setText(getString(R.string.save_view_default, current.size + 1))
            selectAll()
        }
        sheet.menuVisible(true)
        AlertDialog.Builder(this)
            .setTitle(R.string.save_view_title)
            .setView(input)
            .setPositiveButton(R.string.save_view_action) { _, _ ->
                val name = ViewBookmarks.validName(input.text.toString()) ?: return@setPositiveButton
                val updated = current.filterNot { it.name == name } + ViewBookmark(name, center)
                app.sketchbook.setBookmarks(sketch, updated)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { sheet.menuVisible(false) }
            .show()
    }

    private fun promptMoveSelectionToLayer(ids: Set<Long>, targets: List<org.sketchfield.core.document.DocumentLayer>) {
        val names = targets.map { it.name }.toTypedArray()
        sheet.menuVisible(true)
        AlertDialog.Builder(this)
            .setTitle(R.string.selection_move_layer)
            .setItems(names) { _, which ->
                val destination = targets[which]
                history { it.restyleStrokes(ids, targetLayerId = destination.id) }
                sheet.page.strokeSelection.clearSelection()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { sheet.menuVisible(false) }
            .show()
    }

    private fun promptDeleteBookmark(sketch: Sketchbook.Entry) {
        val current = app.sketchbook.bookmarks(sketch)
        if (current.isEmpty()) return
        val names = current.map { it.name }.toTypedArray()
        sheet.menuVisible(true)
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_saved_view)
            .setItems(names) { _, which ->
                app.sketchbook.setBookmarks(sketch, current.filterIndexed { i, _ -> i != which })
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { sheet.menuVisible(false) }
            .show()
    }

    private fun showLayers() {
        val document = sheet.page.document ?: return
        if (isFinishing || isDestroyed || layerPopup != null) return
        val gap = resources.getDimensionPixelSize(R.dimen.layer_popover_gap)
        val width = minOf(resources.getDimensionPixelSize(R.dimen.layer_popover_width), layers.rootView.width - 2 * gap)
        if (width <= 0) return
        val panel = LayerPanel(this, document, ::history, ::closeLayers)
        val popup = PopupWindow(panel, width, resources.getDimensionPixelSize(R.dimen.layer_popover_height), true).apply {
            setBackgroundDrawable(getDrawable(R.drawable.layer_popover_background))
            isOutsideTouchable = true
            animationStyle = 0
            height = minOf(height, getMaxAvailableHeight(layers, gap, false))
            setOnDismissListener {
                layerPopup = null
                layerPanel = null
                panel.dismissMenus()
                layers.isActivated = false
                sheet.menuVisible(false)
            }
        }
        if (popup.height <= 0) return
        layerPanel = panel
        layerPopup = popup
        layers.isActivated = true
        sheet.menuVisible(true)
        popup.showAsDropDown(layers, 0, gap, Gravity.START)
    }

    private fun closeLayers() { layerPopup?.dismiss() }

    private fun showToolMenu(anchor: View) {
        if (!drawingTool.isEnabled || namedSketch == null || attachment?.document == null) return
        val popup = PopupMenu(this, anchor)
        addNibTools(popup.menu)
        showSheetPopup(popup)
    }

    private fun showSheetPopup(popup: PopupMenu) {
        popup.setOnDismissListener { sheet.menuVisible(false) }
        sheet.menuVisible(true)
        popup.show()
    }

    private fun addNibTools(menu: Menu) {
        val page = sheet.page
        for (label in listOf(R.string.sketchbook_pen, R.string.sketchbook_line,
            R.string.sketchbook_lasso, R.string.sketchbook_eraser, R.string.sketchbook_partial_erase)) {
            menu.add(NIB_TOOLS, Menu.NONE, Menu.NONE, label).apply {
                isChecked = when (label) {
                    R.string.sketchbook_lasso -> page.strokeSelection.enabled
                    R.string.sketchbook_eraser -> page.eraseWithNib
                    R.string.sketchbook_line -> page.lineTool
                    R.string.sketchbook_partial_erase -> page.partialErase
                    else -> !page.strokeSelection.enabled && !page.eraseWithNib && !page.lineTool && !page.partialErase
                }
                setOnMenuItemClickListener {
                    val lasso = label == R.string.sketchbook_lasso
                    page.strokeSelection.setEnabled(lasso)
                    page.eraseWithNib = label == R.string.sketchbook_eraser
                    page.lineTool = label == R.string.sketchbook_line
                    page.partialErase = label == R.string.sketchbook_partial_erase
                    updateInkStrip()
                    true
                }
            }
        }
        menu.setGroupCheckable(NIB_TOOLS, true, true)
        menu.add(R.string.sketchbook_shape_hold).apply {
            isCheckable = true
            isChecked = page.recognizeShapes
            setOnMenuItemClickListener {
                page.recognizeShapes = !page.recognizeShapes
                true
            }
        }
    }

    private fun setupInkStrip() {
        val page = sheet.page
        inkPopover = InkPopover(findViewById<FrameLayout>(android.R.id.content), sheet::menuVisible)
        inkWidth = findViewById(R.id.ink_width)
        inkColor = findViewById(R.id.ink_color)
        inkEraser = findViewById(R.id.ink_eraser)
        brushes = mapOf(
            InkStyle.PEN to findViewById(R.id.brush_pen),
            InkStyle.FINELINER to findViewById(R.id.brush_fineliner),
            InkStyle.HIGHLIGHTER to findViewById(R.id.brush_highlighter),
            InkStyle.PENCIL to findViewById(R.id.brush_pencil),
        )
        findViewById<View>(R.id.ink_strip).visibility = View.VISIBLE
        inkEraser.visibility = View.VISIBLE
        inkColor.imageTintList = null // The outline stays dark; the swatch retains its own color.
        brushes.forEach { (style, button) ->
            button.tooltipText = button.contentDescription
            button.setOnClickListener {
                if (page.imageSelection.enabled) setImageMode(false)
                val wasLasso = page.strokeSelection.enabled
                if (wasLasso) page.strokeSelection.setEnabled(false)
                if (wasLasso || page.penStyle != style || page.eraseWithNib || page.partialErase || page.lineTool) {
                    sheet.cancelGesture()
                    page.eraseWithNib = false
                    page.partialErase = false
                    page.lineTool = false
                    page.penStyle = style
                    toolPreferences.edit().putInt(PEN_STYLE, style.wire).apply()
                    updateInkStrip()
                    sheet.inkSettingsChanged()
                }
            }
        }
        inkEraser.tooltipText = inkEraser.contentDescription
        inkEraser.setOnClickListener {
            if (page.imageSelection.enabled) setImageMode(false)
            if (page.strokeSelection.enabled) page.strokeSelection.setEnabled(false)
            sheet.cancelGesture()
            page.eraseWithNib = !page.eraseWithNib
            page.partialErase = false
            page.lineTool = false
            updateInkStrip()
        }
        val showInkSettings = View.OnClickListener { anchor ->
            inkPopover.show(anchor, widths, page.penSize, colors, page.inkColor, page.penStyle,
                changeWidth = { size ->
                    if (page.penSize != size) {
                        page.penSize = size
                        toolPreferences.edit().putInt(PEN_SIZE, size.wire).apply()
                        updateInkStrip()
                    }
                },
                changeColor = { color ->
                    if (page.inkColor != color) {
                        page.inkColor = color
                        toolPreferences.edit().putInt(INK_COLOR, color.wire).apply()
                        updateInkStrip()
                    }
                })
        }
        inkWidth.setOnClickListener(showInkSettings)
        inkColor.setOnClickListener(showInkSettings)
        updateInkStrip()
    }

    private fun updateInkStrip() {
        val page = sheet.page
        val freehand = !page.strokeSelection.enabled && !page.eraseWithNib && !page.partialErase && !page.lineTool
        fun View.markActive(active: Boolean) {
            isActivated = active // The monochrome toolbar background draws a selection outline.
            isSelected = active
        }
        syncImageTool()
        brushes.forEach { (style, button) -> button.markActive(freehand && page.penStyle == style) }
        inkEraser.markActive(page.eraseWithNib)
        inkWidth.setImageDrawable(widthSample(page.penSize))
        inkWidth.contentDescription = getString(R.string.editor_width_value, getText(widths.getValue(page.penSize)))
        inkWidth.tooltipText = inkWidth.contentDescription
        inkColor.setImageDrawable(inkSwatch(page.inkColor))
        inkColor.contentDescription = getString(R.string.editor_color_value, getText(colors.getValue(page.inkColor)))
        inkColor.tooltipText = inkColor.contentDescription
    }

    private fun message(label: Int) = Toast.makeText(this, label, Toast.LENGTH_LONG).show()

    private fun checkImageDestination(doc: StrokeDocument?, layerId: Long): Boolean {
        val layer = doc?.layer(layerId)
        val reason = when {
            layer == null -> R.string.image_layer_unavailable
            !layer.visible -> R.string.image_layer_hidden
            layer.locked -> R.string.image_layer_locked
            !doc.canAddImage -> R.string.image_limit
            else -> return true
        }
        message(reason)
        return false
    }

    private fun pasteImage() {
        val doc = sheet.page.document ?: return
        val layerId = doc.activeLayerId
        if (!checkImageDestination(doc, layerId)) return
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
        val uri = clip?.let { data ->
            (0 until data.itemCount).firstNotNullOfOrNull { index ->
                data.getItemAt(index).uri?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT }
            }
        }
        if (uri == null) message(R.string.image_clipboard_empty)
        else loadImage(uri, layerId, R.string.image_clipboard_failed)
    }

    private fun loadImage(uri: Uri, layerId: Long, error: Int) {
        imageLayer = layerId
        loadingImage = true
        val activity = WeakReference(this)
        ImageImports.load(contentResolver, uri) { result -> activity.get()?.receiveImage(result, error) }
    }

    private fun receiveImage(result: Result<ImageAsset>, error: Int) {
        if (isDestroyed || isFinishing) return
        pendingImage = result.getOrNull()
        if (pendingImage == null) {
            loadingImage = false
            message(error)
        } else finishImageImport()
    }

    private fun finishImageImport() {
        if (isFinishing || isDestroyed) return
        val asset = pendingImage ?: return
        val editor = attachment ?: return
        val doc = sheet.page.document
        if (doc == null && editor.status != Status.OPEN_FAILED) return
        if (sheet.page.hasPenContact) return // Let the current stroke lift before selecting the image.
        pendingImage = null
        loadingImage = false
        if (!checkImageDestination(doc, imageLayer)) return
        val bounds = sheet.page.imageSelection.placement(asset) ?: run { message(R.string.image_view_unavailable); return }
        sheet.cancelGesture()
        var id: Long? = null
        edit { id = it.addImage(imageLayer, asset, bounds).id }
        if (id != null) {
            setImageMode(true, id)
            message(if (namedSketch != null) R.string.image_placed_pen else R.string.image_placed)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(event)
        if (pendingImage != null && (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_POINTER_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)) {
            finishImageImport()
        }
        return handled
    }

    private fun setImageMode(enabled: Boolean, select: Long? = null) {
        sheet.cancelGesture()
        if (enabled && sheet.page.strokeSelection.enabled) sheet.page.strokeSelection.setEnabled(false)
        sheet.page.imageSelection.setEnabled(enabled, select)
        syncImageTool()
    }

    private fun syncImageTool() {
        if (namedSketch == null) return
        val page = sheet.page
        drawingTool.isActivated = page.imageSelection.enabled || page.strokeSelection.enabled
        if (page.imageSelection.enabled) {
            drawingTool.contentDescription = getText(R.string.image_done)
            drawingTool.tooltipText = drawingTool.contentDescription
        } else toolbar.showNibTool(page.eraseWithNib, page.lineTool, page.partialErase, page.strokeSelection.enabled)
    }

    @Suppress("DEPRECATION") // Framework-only Activity, no Activity Result library in this APK.
    private fun pick(request: Int, revision: Long? = null) {
        val editor = attachment ?: return
        if (picker != 0 || app.backups.busy) return
        val sketch = namedSketch
        val intent = when (request) {
            EXPORT, EXPORT_PNG, EXPORT_SVG, EXPORT_PDF -> {
                if (revision == null || editor.status != Status.SAVED || editor.document?.revision != revision) {
                    app.backups.report(getString(R.string.export_changed)); return
                }
                val region = if (request == EXPORT_PNG || request == EXPORT_PDF) {
                    if (sketch == null) return
                    sheet.page.captureView() ?: run {
                        app.backups.report(getString(R.string.png_region_unavailable)); return
                    }
                } else null
                selectedExport = SavedExport(revision, sketch?.id?.toString(), region)
                when (request) {
                    EXPORT_PNG -> DocumentBackups.createPngPicker(revision)
                    EXPORT_SVG -> DocumentBackups.createSvgPicker(revision)
                    EXPORT_PDF -> DocumentBackups.createPdfPicker(revision)
                    else -> DocumentBackups.createPicker(revision)
                }
            }
            INSERT_IMAGE -> {
                val doc = sheet.page.document ?: return
                if (loadingImage || !checkImageDestination(doc, doc.activeLayerId)) return
                imageLayer = doc.activeLayerId
                Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
            }
            RESTORE -> {
                if (slot != Sheet.ORIGINAL || sketch != null) return
                DocumentBackups.openPicker()
            }
            else -> return
        }
        picker = request
        try {
            startActivityForResult(intent, request)
        } catch (_: ActivityNotFoundException) {
            picker = 0
            selectedExport = null
            app.backups.report(getString(R.string.picker_failed))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (namedSketch != null) {
            outState.putBoolean(NIB_ERASER, sheet.page.eraseWithNib)
            outState.putBoolean(LINE_TOOL, sheet.page.lineTool)
            outState.putBoolean(PARTIAL_ERASE, sheet.page.partialErase)
            outState.putBoolean(SHAPE_HOLD, sheet.page.recognizeShapes)
        }
        outState.putInt("picker", picker)
        outState.putLong("imageLayer", imageLayer)
        outState.putBoolean("imageInterrupted", loadingImage)
        selectedExport?.let { selection ->
            outState.putLong("exportRevision", selection.revision)
            outState.putString("exportEntryId", selection.sketchId)
            selection.region?.let { region ->
                outState.putBundle("exportRegion", Bundle().apply {
                    putInt("width", region.width)
                    putInt("height", region.height)
                    putDouble("left", region.left)
                    putDouble("top", region.top)
                    putDouble("scale", region.scale)
                    putDouble("angle", region.angle)
                })
            }
        }
    }

    @Deprecated("Framework picker result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != picker || picker == 0) return
        val selection = selectedExport
        picker = 0 // Consume once, even on cancellation. The Activity need not be resumed yet.
        selectedExport = null
        val uri = data?.data
        if (requestCode == INSERT_IMAGE) {
            if (resultCode == RESULT_OK && uri != null) loadImage(uri, imageLayer, R.string.image_load_failed)
            else if (resultCode != RESULT_CANCELED) message(R.string.picker_failed)
            return
        }
        val sketch = namedSketch
        when {
            resultCode == RESULT_CANCELED -> app.backups.report(getString(R.string.picker_canceled))
            resultCode != RESULT_OK || uri == null -> app.backups.report(getString(R.string.picker_failed))
            requestCode == EXPORT_PNG && selection?.region != null && sketch != null &&
                selection.sketchId == sketch.id.toString() ->
                app.backups.exportView(sketch, selection.revision, selection.region, uri)
            requestCode == EXPORT_SVG && selection != null && sketch != null &&
                selection.sketchId == sketch.id.toString() ->
                app.backups.exportSvg(sketch, selection.revision, uri)
            requestCode == EXPORT_PDF && selection?.region != null && sketch != null &&
                selection.sketchId == sketch.id.toString() ->
                app.backups.exportViewPdf(sketch, selection.revision, selection.region, uri)
            requestCode == EXPORT && selection != null && selection.sketchId == sketch?.id?.toString() -> {
                // A named export must still belong to this Activity's immutable entry after recreation.
                if (sketch == null) app.backups.export(slot, selection.revision, uri)
                else app.backups.export(sketch, selection.revision, uri)
            }
            requestCode == RESTORE && sketch == null && slot == Sheet.ORIGINAL -> app.backups.restore(uri)
            else -> app.backups.report(getString(R.string.picker_failed))
        }
    }

    private fun edit(change: (StrokeDocument) -> Unit) {
        if (attachment?.edit(change) == EditResult.REFUSED) {
            Toast.makeText(this, R.string.dispatch_edit_refused, Toast.LENGTH_SHORT).show()
        }
    }

    private fun history(change: (StrokeDocument) -> Unit) {
        sheet.cancelGesture()
        val before = sheet.page.document?.revision
        edit(change)
        sheet.page.redrawEdit(before)
        layerPanel?.refresh()
    }

    private fun applyNamedView(): Boolean {
        val sketch = namedSketch ?: return true
        if (!namedViewPending) return true
        val view = app.sketchbook.lastView(sketch)
        if (view != null && !sheet.page.restoreCenter(view)) return false
        sheet.page.paperGrid = app.sketchbook.paperGrid(sketch)
        namedViewPending = false
        return true
    }

    private fun render(editor: Attachment) {
        val document = editor.document
        val doc = document?.takeIf { applyNamedView() }
        if (layerPanel?.let { it.document !== doc } == true) closeLayers()
        val wasEditingImages = sheet.page.imageSelection.enabled
        sheet.display(doc)
        if (wasEditingImages != sheet.page.imageSelection.enabled) syncImageTool()
        layerPanel?.refresh()
        fun View.setEnabledIfChanged(enabled: Boolean) { if (isEnabled != enabled) isEnabled = enabled }
        overview.setEnabledIfChanged(doc != null)
        undo.setEnabledIfChanged(doc?.canUndo == true)
        redo.setEnabledIfChanged(doc?.canRedo == true)
        drawingTool.setEnabledIfChanged(doc != null && namedSketch != null)
        layers.setEnabledIfChanged(doc != null && layers.visibility == View.VISIBLE)
        if (::inkPopover.isInitialized) {
            if (doc == null) inkPopover.dismiss()
            brushes.values.forEach { it.setEnabledIfChanged(doc != null) }
            inkWidth.setEnabledIfChanged(doc != null)
            inkColor.setEnabledIfChanged(doc != null)
            inkEraser.setEnabledIfChanged(doc != null)
        }
        toolbar.display(if (document != null && doc == null) Status.OPENING else editor.status)
        if (pendingImage != null && (doc != null || editor.status == Status.OPEN_FAILED)) {
            // Session refresh can run inside attach or edit. Finish on the next owner turn.
            findViewById<View>(R.id.sheet).post { finishImageImport() }
        }
    }

    internal fun returnToSketchbook() {
        if (::inkPopover.isInitialized && inkPopover.dismiss()) return
        val sketch = namedSketch
        if (sketch != null && picker != 0) {
            Toast.makeText(this, R.string.sketchbook_wait_picker, Toast.LENGTH_SHORT).show()
            return
        }
        val editor = attachment
        if (sketch == null || editor == null || editor.status == Status.INACTIVE) {
            finish()
        } else if (editor.canLeave) {
            sheet.cancelGesture()
            val view = if (sheet.page.document != null) sheet.page.captureCenter() else null
            editor.detach()
            attachment = null
            app.sketchbook.release(sketch, view)
            finish()
        } else {
            val message = when (editor.status) {
                Status.OPENING -> R.string.sketchbook_wait_open
                Status.SAVE_FAILED, Status.STROKE_LIMIT -> R.string.sketchbook_wait_retry
                else -> R.string.sketchbook_wait_saved
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        (sheet as? EditorSheet)?.setEditorResumed(true)
        val sketch = namedSketch
        val session = when {
            sketch != null -> app.sketchbook.open(sketch)
            slot == Sheet.RECOVERED -> app.recoveredSession
            else -> trial ?: app.session
        }
        if (session == null) {
            Toast.makeText(this, R.string.sketchbook_busy, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        attachment = session.attach(::render)
        // A prior visit may have found the slot empty, before the user restored a copy.
        if (slot == Sheet.RECOVERED && attachment?.status == Status.OPEN_FAILED) attachment?.retry()
    }

    override fun onPause() {
        closeLayers()
        if (::inkPopover.isInitialized) inkPopover.dismiss()
        (sheet as? EditorSheet)?.setEditorResumed(false)
        sheet.cancelGesture()
        attachment?.detach()
        attachment = null
        super.onPause()
    }

    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        if (args?.firstOrNull() == "sf-ink-timing" && ::sheet.isInitialized) {
            sheet.inkTimingDiagnostics()?.let { writer.print(it); return }
        }
        if (args?.firstOrNull() == "sf-pen" && ::sheet.isInitialized) {
            sheet.penDiagnostics()?.let { writer.println(it); return }
        }
        super.dump(prefix, fd, writer, args)
    }

    private companion object {
        const val NIB_ERASER = "eraseWithNib"
        const val NIB_TOOLS = 1
        const val GRID_OPTIONS = 2
        const val LINE_TOOL = "lineTool"
        const val PARTIAL_ERASE = "partialErase"
        const val PEN_SIZE = "penSize"
        const val PEN_STYLE = "penStyle"
        const val INK_COLOR = "inkColor"
        val widths = linkedMapOf(PenSize.THIN to R.string.pen_thin,
            PenSize.MEDIUM to R.string.pen_medium, PenSize.THICK to R.string.pen_thick)
        val colors = linkedMapOf(InkColor.BLACK to R.string.ink_black, InkColor.GRAY to R.string.ink_gray,
            InkColor.BLUE to R.string.ink_blue, InkColor.RED to R.string.ink_red,
            InkColor.GREEN to R.string.ink_green, InkColor.YELLOW to R.string.ink_yellow)
        const val SHAPE_HOLD = "recognizeShapes"
        const val EXPORT = 10
        const val RESTORE = 11
        const val EXPORT_PNG = 13
        const val INSERT_IMAGE = 14
        const val EXPORT_SVG = 15
        const val EXPORT_PDF = 16
    }
}

/** Not exported. Back returns to the original; no callback or intent data selects a file. */
class RecoveredActivity : EditorActivity() {
    override val slot = Sheet.RECOVERED
}
