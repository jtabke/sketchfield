package org.sketchfield.prototype.editor

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt
import java.io.FileDescriptor
import java.io.PrintWriter
import java.lang.ref.WeakReference
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.ViewBookmark
import org.sketchfield.core.canvas.ViewBookmarks
import org.sketchfield.core.document.DocumentText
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
    private lateinit var toolbarBottomDivider: View
    private lateinit var workspace: LinearLayout
    private lateinit var toolRail: LinearLayout
    private lateinit var toolRailDivider: View
    private lateinit var backToBook: View
    private lateinit var zoomBadge: TextView
    private lateinit var einkRefresh: View
    private lateinit var focusToggle: View
    private lateinit var focusRestore: View
    private lateinit var selectionBar: View
    private lateinit var selectionCount: TextView
    private lateinit var selectionCopy: View
    private lateinit var selectionPaste: View
    private lateinit var selectionDuplicate: View
    private lateinit var selectionGroup: TextView
    private lateinit var selectionFlipH: View
    private lateinit var selectionFlipV: View
    private lateinit var selectionRestyle: View
    private lateinit var selectionLayer: View
    private lateinit var selectionDelete: View
    private lateinit var selectionDone: View
    private lateinit var sheetHost: FrameLayout
    private lateinit var hoverCursor: HoverCursorView
    private lateinit var modeHintChip: TextView
    private lateinit var offscreenReturnPill: TextView
    private lateinit var toastPill: LinearLayout
    private lateinit var toastText: TextView
    private lateinit var toastDivider: View
    private lateinit var toastAction: TextView
    private val hideToastPill = Runnable {
        if (::toastPill.isInitialized) {
            toastPill.visibility = View.GONE
            toastDivider.visibility = View.GONE
            toastAction.visibility = View.GONE
            toastAction.setOnClickListener(null)
        }
    }
    private var currentTitle: String? = null
    private var lastOffscreenArrow: String? = null
    private lateinit var floatingSelectionPill: LinearLayout
    private lateinit var floatingEdit: TextView
    private lateinit var floatingDup: TextView
    private lateinit var floatingGroup: TextView
    private lateinit var floatingFlip: TextView
    private lateinit var floatingDelete: TextView
    private lateinit var overview: View
    private lateinit var undo: View
    private lateinit var redo: View
    private lateinit var drawingTool: View
    private lateinit var inkWidth: ImageButton
    private lateinit var inkColor: ImageButton
    private lateinit var inkEraser: ImageButton
    private lateinit var toolLasso: ImageButton
    private lateinit var toolLine: ImageButton
    private lateinit var toolText: ImageButton
    private lateinit var inkPopover: InkPopover
    private lateinit var viewPopover: ViewPopover
    private lateinit var brushes: Map<InkStyle, ImageButton>
    private lateinit var quickColorButtons: List<ImageButton>
    private val quickColorSlots = mutableListOf(InkColor.BLACK, InkColor.BLUE, InkColor.RED, InkColor.YELLOW)
    private lateinit var layers: View
    private lateinit var layersBadge: TextView
    private var focusMode = false
    private var railOnRight = false
    private var lastZoomPercent = -1
    private var attachment: Attachment? = null
    private var namedViewPending = true
    private var layerPanel: LayerPanel? = null
    private var layerPopup: PopupWindow? = null
    private var activeMenu: EInkMenu? = null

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
        toolbarBottomDivider = findViewById(R.id.toolbar_bottom_divider)
        workspace = findViewById(R.id.editor_workspace)
        toolRail = findViewById(R.id.tool_rail)
        toolRailDivider = findViewById(R.id.tool_rail_divider)
        backToBook = findViewById(R.id.back_to_book)
        zoomBadge = findViewById(R.id.zoom_badge)
        einkRefresh = findViewById(R.id.eink_refresh)
        focusToggle = findViewById(R.id.focus_toggle)
        focusRestore = findViewById(R.id.focus_restore)
        selectionBar = findViewById(R.id.selection_bar)
        selectionCount = findViewById(R.id.selection_count)
        selectionCopy = findViewById(R.id.selection_copy)
        selectionPaste = findViewById(R.id.selection_paste)
        selectionDuplicate = findViewById(R.id.selection_duplicate)
        selectionGroup = findViewById(R.id.selection_group)
        selectionFlipH = findViewById(R.id.selection_flip_h)
        selectionFlipV = findViewById(R.id.selection_flip_v)
        selectionRestyle = findViewById(R.id.selection_restyle)
        selectionLayer = findViewById(R.id.selection_layer)
        selectionDelete = findViewById(R.id.selection_delete)
        selectionDone = findViewById(R.id.selection_done)
        sheetHost = findViewById(R.id.sheet_host)
        hoverCursor = findViewById(R.id.hover_cursor)
        modeHintChip = findViewById(R.id.mode_hint_chip)
        offscreenReturnPill = findViewById(R.id.offscreen_return_pill)
        offscreenReturnPill.setOnClickListener { sheet.overview() }
        toastPill = findViewById(R.id.editor_toast_pill)
        toastText = findViewById(R.id.editor_toast_text)
        toastDivider = findViewById(R.id.editor_toast_divider)
        toastAction = findViewById(R.id.editor_toast_action)
        floatingSelectionPill = findViewById(R.id.floating_selection_pill)
        floatingEdit = findViewById(R.id.floating_edit)
        floatingDup = findViewById(R.id.floating_dup)
        floatingGroup = findViewById(R.id.floating_group)
        floatingFlip = findViewById(R.id.floating_flip)
        floatingDelete = findViewById(R.id.floating_delete)
        overview = findViewById(R.id.overview)
        overview.setOnClickListener { sheet.overview() }
        undo = findViewById(R.id.undo)
        redo = findViewById(R.id.redo)
        redo.setOnClickListener { history(StrokeDocument::redo) }
        drawingTool = findViewById(R.id.drawing_tool)
        drawingTool.setOnClickListener { if (sheet.page.imageSelection.enabled) setImageMode(false) else showToolMenu(it) }
        sheetView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> finishImageImport() }
        layers = findViewById(R.id.layers)
        layersBadge = findViewById(R.id.layers_badge)
        if (trial != null) layers.visibility = View.GONE
        layers.setOnClickListener { showLayers() }
        if (slot == Sheet.RECOVERED) toolbar.showRecoveredTitle()
        namedSketch?.let {
            sheet.page.eraseWithNib = savedInstanceState?.getBoolean(NIB_ERASER) == true
            sheet.page.lineTool = savedInstanceState?.getBoolean(LINE_TOOL) == true
            sheet.page.partialErase = savedInstanceState?.getBoolean(PARTIAL_ERASE) == true
            val styleWire = toolPreferences.getInt(PEN_STYLE, InkStyle.PEN.wire)
            val style = InkStyle.entries.firstOrNull { it.wire == styleWire } ?: InkStyle.PEN
            sheet.page.penStyle = style
            loadBrushPreset(style)
            sheet.page.zoomRelativeSize = toolPreferences.getBoolean(ZOOM_RELATIVE_SIZE, false)
            sheet.page.rotationLocked = toolPreferences.getBoolean(ROTATION_LOCKED, false)
            sheet.page.angleSnap = toolPreferences.getBoolean(ANGLE_SNAP, true)
            sheet.page.stylusButtonAction = EditorPage.StylusButtonAction.fromWire(
                toolPreferences.getInt(STYLUS_BUTTON, EditorPage.StylusButtonAction.ERASER.wire),
            )
            sheet.page.recognizeShapes = savedInstanceState?.getBoolean(SHAPE_HOLD) == true
            sheet.page.undoGesture = {
                if (attachment?.document?.canUndo == true) {
                    history(StrokeDocument::undo)
                    showNotice(R.string.gesture_undone, 1100L)
                }
            }
            sheet.page.redoGesture = {
                if (attachment?.document?.canRedo == true) {
                    history(StrokeDocument::redo)
                    showNotice(R.string.gesture_redone, 1100L)
                }
            }
            sheet.page.onShapeCommitted = { rev ->
                showActionNotice(
                    text = getString(R.string.shape_snapped_notice),
                    actionLabel = getString(R.string.shape_keep_raw),
                    durationMs = 4000L,
                ) {
                    if (attachment?.document?.revision == rev) {
                        history(StrokeDocument::undo)
                    }
                }
            }
            sheet.page.onToolModeChanged = ::updateInkStrip
            sheet.page.onTextTapped = ::showTextLabelDialog
            currentTitle = savedInstanceState?.getString(CURRENT_TITLE) ?: it.title
            toolbar.showNamedTitle(currentTitle ?: it.title, sheet.page.eraseWithNib)
            val activeEntry = it
            findViewById<TextView>(R.id.sheet_title).apply {
                setBackgroundResource(R.drawable.editor_action_background)
                tooltipText = getText(R.string.editor_rename_hint)
                setOnClickListener { promptRenameActive(activeEntry) }
            }
            (sheet as? EditorSheet)?.let { editorSheet ->
                editorSheet.onStylusTouchStart = { hoverCursor.clear() }
                editorSheet.onStylusHover = { event, androidOnly ->
                    val p = sheet.page
                    val nonRawTool = p.eraseWithNib || p.partialErase || p.lineTool || p.textTool || p.strokeSelection.enabled
                    val allowHover = androidOnly || nonRawTool
                    if (!allowHover || p.hasPenContact || p.isNavigating) {
                        hoverCursor.clear()
                    } else {
                        val toolType = event.getToolType(0)
                        val isEraser = p.eraseWithNib || toolType == MotionEvent.TOOL_TYPE_ERASER
                        val isPartial = p.partialErase
                        val style = when {
                            isPartial -> HoverCursorView.Style.PARTIAL_ERASER
                            isEraser -> HoverCursorView.Style.ERASER
                            else -> HoverCursorView.Style.PRECISION
                        }
                        val radiusPx = when (style) {
                            HoverCursorView.Style.ERASER, HoverCursorView.Style.PARTIAL_ERASER -> 11f * resources.displayMetrics.density
                            else -> 6f * resources.displayMetrics.density
                        }
                        hoverCursor.update(event, style, radiusPx)
                    }
                }
            }
            backToBook.visibility = View.VISIBLE
            backToBook.setOnClickListener { returnToSketchbook() }
            viewPopover = ViewPopover(findViewById<FrameLayout>(android.R.id.content), sheet::menuVisible)
            zoomBadge.visibility = View.VISIBLE
            zoomBadge.setOnClickListener { anchor -> showViewPopover(anchor, it) }
            zoomBadge.setOnLongClickListener {
                sheet.overview()
                true
            }
            einkRefresh.visibility = View.VISIBLE
            einkRefresh.setOnClickListener { sheet.fullRefresh() }
            focusToggle.visibility = View.VISIBLE
            focusToggle.setOnClickListener { setFocusMode(true) }
            focusRestore.setOnClickListener { setFocusMode(false) }
            redo.visibility = View.VISIBLE
            overview.visibility = View.GONE
            railOnRight = toolPreferences.getBoolean(RAIL_ON_RIGHT, false)
            applyRailSide()
            setupInkStrip()
            setupSelectionBar()
            sheet.page.onViewportChanged = {
                updateZoomBadge()
                updateFloatingSelectionPill()
                updateOffscreenReturnPill()
            }
            sheet.page.strokeSelection.onSelectionChanged = ::updateSelectionBar
            updateZoomBadge()
            updateOffscreenReturnPill()
            if (savedInstanceState?.getBoolean(FOCUS_MODE) == true) setFocusMode(true)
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
        sheet.page.onLayerBlocked = { showNotice(R.string.layer_not_editable) }
        toolbar.onRetry = { attachment?.retry() }
        undo.setOnClickListener { history(StrokeDocument::undo) }
    }

    private fun showMenu(anchor: View) {
        val editor = attachment ?: return
        showSheetMenu(anchor) {
            val sketch = namedSketch
            if (sketch == null) {
                item(R.string.redo, iconRes = R.drawable.ic_redo, enabled = editor.document?.canRedo == true) {
                    history(StrokeDocument::redo)
                }
            } else {
                section(R.string.menu_section_canvas)
                item(R.string.overview, iconRes = R.drawable.ic_overview, enabled = overview.isEnabled) { sheet.overview() }
                val saved = app.sketchbook.bookmarks(sketch)
                subMenu(
                    labelRes = R.string.saved_views,
                    iconRes = R.drawable.ic_bookmark,
                    detail = if (saved.isNotEmpty()) saved.size.toString() else null,
                ) {
                    item(R.string.save_current_view, iconRes = R.drawable.ic_add) { promptSaveBookmark(sketch) }
                    if (saved.isNotEmpty()) divider()
                    for (bm in saved) {
                        item(bm.name, iconRes = R.drawable.ic_bookmark) {
                            sheet.cancelGesture()
                            if (sheet.page.restoreCenter(bm.center)) sheet.page.redraw()
                        }
                    }
                    if (saved.isNotEmpty()) {
                        divider()
                        item(R.string.delete_saved_view, iconRes = R.drawable.ic_trash, destructive = true) {
                            promptDeleteBookmark(sketch)
                        }
                    }
                }
                val gridOptions = listOf(
                    Triple(PaperGrid.NONE, R.string.grid_none, R.drawable.ic_template_blank),
                    Triple(PaperGrid.DOTS, R.string.grid_dots, R.drawable.ic_template_dot),
                    Triple(PaperGrid.SQUARE, R.string.grid_square, R.drawable.ic_template_square),
                    Triple(PaperGrid.LINED, R.string.grid_lined, R.drawable.ic_template_lined),
                    Triple(PaperGrid.ISOMETRIC, R.string.grid_isometric, R.drawable.ic_template_isometric),
                )
                val activeGrid = gridOptions.firstOrNull { it.first == sheet.page.paperGrid } ?: gridOptions.first()
                subMenu(
                    labelRes = R.string.paper_grid,
                    iconRes = activeGrid.third,
                    detail = getText(activeGrid.second),
                ) {
                    for ((grid, label, icon) in gridOptions) {
                        item(label, iconRes = icon, checked = sheet.page.paperGrid == grid) {
                            sheet.page.paperGrid = grid
                            app.sketchbook.setPaperGrid(sketch, grid)
                        }
                    }
                }
                item(
                    labelRes = if (railOnRight) R.string.editor_rail_to_left else R.string.editor_rail_to_right,
                    iconRes = R.drawable.ic_swap_rail,
                ) {
                    railOnRight = !railOnRight
                    toolPreferences.edit().putBoolean(RAIL_ON_RIGHT, railOnRight).apply()
                    applyRailSide()
                }
            }
            if (trial == null) {
                val doc = editor.document
                if (doc != null) {
                    section(R.string.menu_section_insert)
                    val ready = picker == 0 && !loadingImage
                    actionRow {
                        tile(R.string.image_paste, iconRes = R.drawable.ic_clipboard, enabled = ready) { pasteImage() }
                        tile(R.string.image_insert, iconRes = R.drawable.ic_image, enabled = ready) { pick(INSERT_IMAGE) }
                    }
                    val editing = sheet.page.imageSelection.enabled
                    if (doc.hasImages || editing) {
                        item(if (editing) R.string.image_done else R.string.image_edit, iconRes = R.drawable.ic_image) {
                            setImageMode(!editing)
                            if (!editing) message(R.string.image_edit_help)
                        }
                    }
                    val selected = sheet.page.imageSelection.selected(doc)
                    if (selected != null) {
                        item(R.string.image_delete, iconRes = R.drawable.ic_trash, destructive = true) {
                            history { it.deleteImage(selected.id) }
                        }
                    }
                    if (SketchClipboard.hasContent && doc.canEditActive) {
                        item(R.string.selection_paste_menu, iconRes = R.drawable.ic_clipboard) { pasteFromClipboard() }
                    }
                    if (sheet.page.strokeSelection.enabled && sheet.page.strokeSelection.hasSelection) {
                        section(R.string.menu_section_selection)
                        val ids = sheet.page.strokeSelection.selected.toSet()
                        item(R.string.selection_duplicate, iconRes = R.drawable.ic_add) {
                            var copied: List<Long> = emptyList()
                            history { copied = it.duplicateStrokes(ids, 24.0, 24.0).map { s -> s.id } }
                            if (copied.isNotEmpty()) sheet.page.strokeSelection.setSelection(copied)
                        }
                        item(R.string.selection_restyle, iconRes = R.drawable.ic_edit) {
                            history { it.restyleStrokes(ids, color = sheet.page.inkColor, size = sheet.page.penSize) }
                        }
                        val layerTargets = doc.layers.filter { it.id != doc.activeLayerId && it.visible && !it.locked }
                        if (layerTargets.isNotEmpty()) {
                            item(R.string.selection_move_layer, iconRes = R.drawable.ic_layers) {
                                promptMoveSelectionToLayer(ids, layerTargets)
                            }
                        }
                        item(R.string.selection_delete, iconRes = R.drawable.ic_trash, destructive = true) {
                            history { it.deleteStrokes(ids) }
                            sheet.page.strokeSelection.clearSelection()
                        }
                        item(R.string.selection_clear, iconRes = R.drawable.ic_close) {
                            sheet.page.strokeSelection.clearSelection()
                        }
                    }
                }
                val transfers = app.backups
                val revision = editor.document?.revision?.takeIf { editor.status == Status.SAVED }
                val ready = !transfers.busy && picker == 0
                if (sketch == null) note(R.string.backup_heading) else section(R.string.menu_section_export)
                item(
                    label = revision?.let { getString(R.string.export_saved, it) } ?: getString(R.string.export_disabled),
                    iconRes = R.drawable.ic_export,
                    enabled = ready && revision != null,
                ) { pick(EXPORT, revision) }
                if (sketch != null) {
                    item(R.string.export_view_png, iconRes = R.drawable.ic_image, enabled = ready && revision != null) {
                        pick(EXPORT_PNG, revision)
                    }
                    actionRow {
                        tile(
                            labelRes = R.string.export_svg_short,
                            iconRes = R.drawable.ic_export,
                            enabled = ready && revision != null,
                            contentDescriptionRes = R.string.export_svg,
                        ) { pick(EXPORT_SVG, revision) }
                        tile(
                            labelRes = R.string.export_pdf_short,
                            iconRes = R.drawable.ic_export,
                            enabled = ready && revision != null,
                            contentDescriptionRes = R.string.export_view_pdf,
                        ) { pick(EXPORT_PDF, revision) }
                    }
                } else {
                    if (slot == Sheet.ORIGINAL) {
                        item(R.string.restore_copy, iconRes = R.drawable.ic_export, enabled = ready) { pick(RESTORE) }
                        item(R.string.open_copy, iconRes = R.drawable.ic_folder, enabled = ready) {
                            startActivity(Intent(this@EditorActivity, RecoveredActivity::class.java))
                        }
                    } else {
                        item(R.string.back_to_original, iconRes = R.drawable.ic_back) { finish() }
                    }
                }
                transfers.notice?.let {
                    divider()
                    note(it)
                }
            }
            if (sketch != null) {
                divider()
                item(R.string.sketchbook_return, iconRes = R.drawable.ic_back) { returnToSketchbook() }
            }
        }
    }

    private fun promptSaveBookmark(sketch: Sketchbook.Entry) {
        val current = app.sketchbook.bookmarks(sketch)
        if (current.size >= ViewBookmarks.MAX_COUNT) {
            message(R.string.saved_view_limit)
            return
        }
        val center = sheet.page.captureCenter() ?: return
        val input = EInkDialogs.styleInput(this, EditText(this)).apply {
            hint = getString(R.string.save_view_hint)
            setSingleLine(true)
            setText(getString(R.string.save_view_default, current.size + 1))
            selectAll()
        }
        sheet.menuVisible(true)
        val dialog = EInkDialogs.show(
            context = this,
            title = getString(R.string.save_view_title),
            contentView = input,
            positiveText = getString(R.string.save_view_action),
            onPositive = {
                val name = ViewBookmarks.validName(input.text.toString()) ?: return@show
                val updated = current.filterNot { it.name == name } + ViewBookmark(name, center)
                app.sketchbook.setBookmarks(sketch, updated)
            },
            negativeText = getString(android.R.string.cancel),
        )
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.setOnDismissListener { sheet.menuVisible(false) }
    }

    private fun promptMoveSelectionToLayer(ids: Set<Long>, targets: List<org.sketchfield.core.document.DocumentLayer>) {
        sheet.menuVisible(true)
        val dialog = EInkDialogs.showChoices(
            context = this,
            title = getString(R.string.selection_move_layer),
            items = targets.map { it.name },
            onSelected = { which ->
                val destination = targets[which]
                history { it.restyleStrokes(ids, targetLayerId = destination.id) }
                sheet.page.strokeSelection.clearSelection()
            },
        )
        dialog.setOnDismissListener { sheet.menuVisible(false) }
    }

    private fun promptDeleteBookmark(sketch: Sketchbook.Entry) {
        val current = app.sketchbook.bookmarks(sketch)
        if (current.isEmpty()) return
        sheet.menuVisible(true)
        val dialog = EInkDialogs.showChoices(
            context = this,
            title = getString(R.string.delete_saved_view),
            items = current.map { it.name },
            onSelected = { which ->
                app.sketchbook.setBookmarks(sketch, current.filterIndexed { i, _ -> i != which })
            },
        )
        dialog.setOnDismissListener { sheet.menuVisible(false) }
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
                updateLayersBadge()
                sheet.menuVisible(false)
            }
        }
        if (popup.height <= 0) return
        layerPanel = panel
        layerPopup = popup
        layers.isActivated = true
        sheet.menuVisible(true)
        val anchorLoc = IntArray(2)
        layers.getLocationInWindow(anchorLoc)
        val screenW = resources.displayMetrics.widthPixels
        val edge = dp(12)
        val x = (anchorLoc[0] + layers.width - width).coerceIn(edge, (screenW - edge - width).coerceAtLeast(edge))
        val y = anchorLoc[1] + layers.height + gap
        popup.showAtLocation(layers, Gravity.NO_GRAVITY, x, y)
    }

    private fun closeLayers() { layerPopup?.dismiss() }

    private fun showToolMenu(anchor: View) {
        if (!drawingTool.isEnabled || namedSketch == null || attachment?.document == null) return
        showSheetMenu(anchor) { addNibTools(this) }
    }

    private fun showSheetMenu(anchor: View, build: EInkMenu.Builder.() -> Unit) {
        activeMenu?.dismiss()
        sheet.menuVisible(true)
        var handle: EInkMenu? = null
        handle = EInkMenu.show(this, anchor, onDismiss = {
            if (activeMenu === handle) {
                activeMenu = null
                sheet.menuVisible(false)
            }
        }, build = build)
        activeMenu = handle
    }

    private fun addNibTools(menu: EInkMenu.Builder) {
        val page = sheet.page
        for (label in listOf(R.string.sketchbook_pen, R.string.sketchbook_line, R.string.tool_text,
            R.string.sketchbook_lasso, R.string.sketchbook_eraser, R.string.sketchbook_partial_erase)) {
            val isChecked = when (label) {
                R.string.sketchbook_lasso -> page.strokeSelection.enabled
                R.string.sketchbook_eraser -> page.eraseWithNib
                R.string.sketchbook_line -> page.lineTool
                R.string.tool_text -> page.textTool
                R.string.sketchbook_partial_erase -> page.partialErase
                else -> !page.strokeSelection.enabled && !page.eraseWithNib && !page.lineTool && !page.textTool && !page.partialErase
            }
            menu.item(label, checked = isChecked) {
                val lasso = label == R.string.sketchbook_lasso
                page.strokeSelection.setEnabled(lasso)
                page.eraseWithNib = label == R.string.sketchbook_eraser
                page.lineTool = label == R.string.sketchbook_line
                page.textTool = label == R.string.tool_text
                page.partialErase = label == R.string.sketchbook_partial_erase
                updateInkStrip()
                sheet.inkSettingsChanged()
            }
        }
        menu.divider()
        menu.item(R.string.sketchbook_shape_hold, checked = page.recognizeShapes) {
            page.recognizeShapes = !page.recognizeShapes
            updateInkStrip()
        }
        val stylusOptions = listOf(
            EditorPage.StylusButtonAction.ERASER to R.string.editor_stylus_button_eraser,
            EditorPage.StylusButtonAction.PARTIAL_ERASER to R.string.editor_stylus_button_partial,
            EditorPage.StylusButtonAction.LASSO to R.string.editor_stylus_button_lasso,
        )
        val activeStylusLabel = stylusOptions.firstOrNull { it.first == page.stylusButtonAction }?.second
        menu.subMenu(R.string.editor_stylus_button, detail = activeStylusLabel?.let(::getText)) {
            for ((action, label) in stylusOptions) {
                item(label, checked = page.stylusButtonAction == action) {
                    page.stylusButtonAction = action
                    toolPreferences.edit().putInt(STYLUS_BUTTON, action.wire).apply()
                }
            }
        }
    }

    private fun defaultPreset(style: InkStyle): Pair<PenSize, InkColor> = when (style) {
        InkStyle.PEN -> PenSize.MEDIUM to InkColor.BLACK
        InkStyle.FINELINER -> PenSize.THIN to InkColor.BLACK
        InkStyle.HIGHLIGHTER -> PenSize.THICK to InkColor.YELLOW
        InkStyle.PENCIL -> PenSize.MEDIUM to InkColor.GRAY
        InkStyle.BRUSH -> PenSize.MEDIUM to InkColor.BLACK
    }

    private fun loadBrushPreset(style: InkStyle) {
        val (defSize, defColor) = defaultPreset(style)
        val sizeKey = "${PEN_SIZE}_${style.wire}"
        val colorKey = "${INK_COLOR}_${style.wire}"
        val multKey = "${PEN_WIDTH_MULT}_${style.wire}"
        val sizeWire = if (toolPreferences.contains(sizeKey)) toolPreferences.getInt(sizeKey, defSize.wire)
        else if (style == InkStyle.PEN) toolPreferences.getInt(PEN_SIZE, defSize.wire) else defSize.wire
        val colorWire = if (toolPreferences.contains(colorKey)) toolPreferences.getInt(colorKey, defColor.wire)
        else if (style == InkStyle.PEN) toolPreferences.getInt(INK_COLOR, defColor.wire) else defColor.wire
        sheet.page.penSize = PenSize.entries.firstOrNull { it.wire == sizeWire } ?: defSize
        sheet.page.inkColor = InkColor.entries.firstOrNull { it.wire == colorWire } ?: defColor
        sheet.page.customWidthMultiplier = toolPreferences.getFloat(multKey, 1f).coerceIn(0.4f, 3.0f)
    }

    private fun saveBrushPreset(style: InkStyle, size: PenSize, color: InkColor, widthMult: Float = sheet.page.customWidthMultiplier) {
        toolPreferences.edit()
            .putInt(PEN_SIZE, size.wire)
            .putInt(INK_COLOR, color.wire)
            .putInt("${PEN_SIZE}_${style.wire}", size.wire)
            .putInt("${INK_COLOR}_${style.wire}", color.wire)
            .putFloat("${PEN_WIDTH_MULT}_${style.wire}", widthMult)
            .apply()
    }

    private fun promptRenameActive(sketch: Sketchbook.Entry) {
        val current = currentTitle ?: sketch.title
        val input = EInkDialogs.styleInput(this, EditText(this)).apply {
            hint = getText(R.string.sketchbook_name)
            setSingleLine(true)
            setText(current)
            setSelection(length())
            filters = arrayOf(android.text.InputFilter.LengthFilter(Sketchbook.TITLE_LIMIT))
        }
        sheet.menuVisible(true)
        var dialogRef: android.app.Dialog? = null
        val dialog = EInkDialogs.show(
            context = this,
            title = getString(R.string.sketchbook_rename_title),
            contentView = input,
            positiveText = getString(R.string.sketchbook_rename),
            dismissOnPositive = false,
            onPositive = {
                val valid = Sketchbook.validTitle(input.text.toString())
                if (valid == null) {
                    input.error = getString(R.string.sketchbook_name_required)
                } else if (valid == current) {
                    dialogRef?.dismiss()
                } else {
                    val started = app.sketchbook.renameActive(sketch, valid) { result ->
                        if (isFinishing || isDestroyed) return@renameActive
                        result.onSuccess { updated ->
                            currentTitle = updated
                            toolbar.showNamedTitle(updated, sheet.page.eraseWithNib)
                            showNotice(updated, 1500L)
                        }.onFailure {
                            showNotice(R.string.sketchbook_rename_failed)
                        }
                    }
                    if (started) dialogRef?.dismiss() else showNotice(R.string.sketchbook_busy)
                }
            },
            negativeText = getString(android.R.string.cancel),
        )
        dialogRef = dialog
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.setOnDismissListener { sheet.menuVisible(false) }
        input.requestFocus()
        input.selectAll()
    }

    private fun showViewPopover(anchor: View, sketch: Sketchbook.Entry) {
        if (!::viewPopover.isInitialized) return
        val page = sheet.page
        val pct = (page.camera.scale * 100.0).roundToInt().coerceAtLeast(1)
        val bookmarks = app.sketchbook.bookmarks(sketch)
        val sheetView = findViewById<View>(R.id.sheet)
        viewPopover.show(
            from = anchor,
            zoomPercent = pct,
            rotationLocked = page.rotationLocked,
            angleSnap = page.angleSnap,
            currentGrid = page.paperGrid,
            bookmarks = bookmarks,
            canAddBookmark = bookmarks.size < ViewBookmarks.MAX_COUNT,
            document = page.document,
            visibleWorldBounds = {
                if (sheetView.width > 0 && sheetView.height > 0) {
                    page.camera.worldBounds(0.0, 0.0, sheetView.width.toDouble(), sheetView.height.toDouble())
                } else null
            },
            onPanToWorld = { wx, wy ->
                sheet.cancelGesture()
                page.panToWorld(wx, wy)
            },
            onResetZoom = {
                sheet.cancelGesture()
                page.resetZoomTo100()
            },
            onFitAll = { sheet.overview() },
            onToggleRotationLock = { locked ->
                page.rotationLocked = locked
                toolPreferences.edit().putBoolean(ROTATION_LOCKED, locked).apply()
            },
            onToggleAngleSnap = { snap ->
                page.angleSnap = snap
                toolPreferences.edit().putBoolean(ANGLE_SNAP, snap).apply()
            },
            onSelectGrid = { grid ->
                page.paperGrid = grid
                app.sketchbook.setPaperGrid(sketch, grid)
            },
            onJumpBookmark = { bm ->
                sheet.cancelGesture()
                if (page.restoreCenter(bm.center)) page.redraw()
            },
            onSaveBookmark = { promptSaveBookmark(sketch) },
            onDeleteBookmark = { bm ->
                val remaining = app.sketchbook.bookmarks(sketch).filterNot { it.name == bm.name }
                app.sketchbook.setBookmarks(sketch, remaining)
            },
        )
    }

    private fun updateLayersBadge() {
        val doc = sheet.page.document
        if (doc == null || doc.layers.size <= 1 || layers.visibility != View.VISIBLE) {
            layersBadge.visibility = View.GONE
            return
        }
        val activeIdx = doc.layers.indexOfFirst { it.id == doc.activeLayerId }
        layersBadge.text = ((if (activeIdx >= 0) activeIdx else 0) + 1).toString()
        layersBadge.visibility = View.VISIBLE
    }

    private fun applyRailSide() {
        if (toolRail.parent !== workspace) return
        val desiredIndex = if (railOnRight) 1 else 0
        if (workspace.indexOfChild(toolRail) != desiredIndex) {
            workspace.removeView(toolRail)
            workspace.addView(toolRail, desiredIndex)
        }
        val dividerIndex = if (railOnRight) 0 else 1
        if (toolRail.indexOfChild(toolRailDivider) != dividerIndex) {
            toolRail.removeView(toolRailDivider)
            toolRail.addView(toolRailDivider, dividerIndex)
        }
    }

    private fun setFocusMode(enabled: Boolean) {
        if (focusMode == enabled) return
        focusMode = enabled
        if (enabled) {
            closeLayers()
            if (::inkPopover.isInitialized) inkPopover.dismiss()
            if (::viewPopover.isInitialized) viewPopover.dismiss()
        }
        val chromeVisibility = if (enabled) View.GONE else View.VISIBLE
        toolbar.visibility = chromeVisibility
        toolbarBottomDivider.visibility = chromeVisibility
        if (namedSketch != null) toolRail.visibility = chromeVisibility
        focusRestore.visibility = if (enabled) View.VISIBLE else View.GONE
        updateSelectionBar()
    }

    private fun updateZoomBadge() {
        if (namedSketch == null) return
        val pct = (sheet.page.camera.scale * 100.0).roundToInt().coerceAtLeast(1)
        if (pct == lastZoomPercent) return
        lastZoomPercent = pct
        zoomBadge.text = getString(R.string.editor_zoom_percent, pct)
        zoomBadge.contentDescription = getString(R.string.editor_zoom_reset_hint, pct)
        zoomBadge.tooltipText = zoomBadge.contentDescription
    }

    private fun updateOffscreenReturnPill() {
        if (!::offscreenReturnPill.isInitialized || namedSketch == null) return
        val arrow = if (sheet.page.isNavigating || sheet.page.hasPenContact) null else sheet.page.offscreenArrow()
        if (arrow == lastOffscreenArrow && (arrow != null) == (offscreenReturnPill.visibility == View.VISIBLE)) return
        lastOffscreenArrow = arrow
        if (arrow == null) {
            offscreenReturnPill.visibility = View.GONE
        } else {
            offscreenReturnPill.text = getString(R.string.offscreen_back_to_drawing, arrow)
            offscreenReturnPill.visibility = View.VISIBLE
        }
    }

    private fun pasteFromClipboard() {
        val clip = SketchClipboard.get() ?: return
        val center = sheet.page.captureCenter()
        val dx = if (center != null) center.x - clip.centerX else 24.0
        val dy = if (center != null) center.y - clip.centerY else 24.0
        var pasted: List<Long> = emptyList()
        history { pasted = it.pasteStrokes(clip.blueprints, dx, dy) }
        if (pasted.isNotEmpty()) {
            val page = sheet.page
            page.eraseWithNib = false
            page.partialErase = false
            page.lineTool = false
            page.textTool = false
            page.strokeSelection.setEnabled(true)
            page.strokeSelection.setSelection(pasted)
            updateInkStrip()
            sheet.inkSettingsChanged()
            showNotice(getString(R.string.selection_pasted, pasted.size))
        }
    }

    private fun showTextLabelDialog(existing: DocumentText?, wx: Double, wy: Double) {
        val doc = sheet.page.document ?: return
        if (!doc.canEditActive) {
            message(R.string.layer_not_editable)
            return
        }
        if (existing == null && !doc.canAddText) {
            message(R.string.text_limit_reached)
            return
        }
        val input = EInkDialogs.styleInput(this, EditText(this), multiline = true).apply {
            setHint(R.string.text_dialog_hint)
            setText(existing?.text ?: "")
            setSelection(text.length)
            minLines = 2
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
        }
        val sizes = listOf(
            14f to R.string.text_size_small,
            20f to R.string.text_size_medium,
            30f to R.string.text_size_large,
            44f to R.string.text_size_title,
        )
        var chosenSize = existing?.fontSize ?: toolPreferences.getFloat(TEXT_FONT_SIZE, 20f)
        val pills = ArrayList<TextView>(sizes.size)
        val sizeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        fun refreshPills() {
            for (i in sizes.indices) {
                val active = kotlin.math.abs(chosenSize - sizes[i].first) < 3f
                pills[i].isSelected = active
                pills[i].isActivated = active
            }
        }
        for ((sizeVal, labelRes) in sizes) {
            val pill = TextView(this).apply {
                setText(labelRes)
                setBackgroundResource(R.drawable.editor_pill_background)
                setTextColor(getColor(R.color.editor_ink))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    chosenSize = sizeVal
                    refreshPills()
                }
            }
            pills.add(pill)
            sizeRow.addView(pill, LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                if (pills.size < sizes.size) marginEnd = dp(8)
            })
        }
        refreshPills()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(sizeRow, LinearLayout.LayoutParams(-1, -2))
        }
        sheet.menuVisible(true)
        val dialog = EInkDialogs.show(
            context = this,
            title = getString(if (existing == null) R.string.text_dialog_add else R.string.text_dialog_edit),
            contentView = container,
            positiveText = getString(if (existing == null) R.string.text_dialog_add_action else R.string.text_dialog_save),
            onPositive = {
                val text = input.text.toString().trim()
                if (text.isEmpty()) return@show
                toolPreferences.edit().putFloat(TEXT_FONT_SIZE, chosenSize).apply()
                if (existing == null) {
                    history { it.addText(wx, wy, text, chosenSize, sheet.page.inkColor) }
                } else {
                    history { it.updateText(existing.id, text = text, fontSize = chosenSize, color = sheet.page.inkColor) }
                }
            },
            negativeText = getString(android.R.string.cancel),
            neutralText = if (existing != null) getString(R.string.text_dialog_delete) else null,
            onNeutral = if (existing != null) {
                {
                    history { it.removeText(existing.id) }
                    sheet.page.clearTextSelection()
                }
            } else null,
        )
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.setOnDismissListener { sheet.menuVisible(false) }
        input.requestFocus()
    }

    private fun setupSelectionBar() {
        selectionCopy.setOnClickListener {
            val doc = sheet.page.document ?: return@setOnClickListener
            val strokes = sheet.page.strokeSelection.activeStrokes(doc)
            if (SketchClipboard.copy(strokes)) {
                showNotice(getString(R.string.selection_copied, strokes.size))
                updateSelectionBar()
            }
        }
        selectionPaste.setOnClickListener { pasteFromClipboard() }
        selectionDuplicate.setOnClickListener {
            val ids = sheet.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            var copied: List<Long> = emptyList()
            history { copied = it.duplicateStrokes(ids, 24.0, 24.0).map { s -> s.id } }
            if (copied.isNotEmpty()) sheet.page.strokeSelection.setSelection(copied)
        }
        selectionGroup.setOnClickListener {
            val doc = sheet.page.document ?: return@setOnClickListener
            val sel = sheet.page.strokeSelection
            val ids = sel.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            val strokes = sel.activeStrokes(doc)
            val anyGrouped = strokes.any { it.groupId != 0L }
            val allSameGroup = anyGrouped && strokes.all { it.groupId == strokes.first().groupId }
            if (allSameGroup) {
                history { it.ungroupStrokes(ids) }
            } else if (strokes.size >= 2) {
                history { it.groupStrokes(ids) }
            }
            updateSelectionBar()
        }
        selectionFlipH.setOnClickListener {
            val ids = sheet.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            history { it.flipStrokes(ids, horizontal = true) }
        }
        selectionFlipV.setOnClickListener {
            val ids = sheet.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            history { it.flipStrokes(ids, horizontal = false) }
        }
        selectionRestyle.setOnClickListener {
            val ids = sheet.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            history { it.restyleStrokes(ids, color = sheet.page.inkColor, size = sheet.page.penSize) }
        }
        selectionLayer.setOnClickListener {
            val doc = sheet.page.document ?: return@setOnClickListener
            val ids = sheet.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            val targets = doc.layers.filter { it.id != doc.activeLayerId && it.visible && !it.locked }
            if (targets.isNotEmpty()) promptMoveSelectionToLayer(ids, targets)
        }
        selectionDelete.setOnClickListener {
            val ids = sheet.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            history { it.deleteStrokes(ids) }
            sheet.page.strokeSelection.clearSelection()
        }
        selectionDone.setOnClickListener {
            sheet.page.strokeSelection.clearSelection()
        }
        floatingEdit.setOnClickListener {
            val doc = sheet.page.document ?: return@setOnClickListener
            val id = sheet.page.selectedTextId ?: return@setOnClickListener
            val item = doc.editableText(id) ?: return@setOnClickListener
            showTextLabelDialog(item, item.x, item.y)
        }
        floatingDup.setOnClickListener { selectionDuplicate.performClick() }
        floatingGroup.setOnClickListener { selectionGroup.performClick() }
        floatingFlip.setOnClickListener { selectionFlipH.performClick() }
        floatingDelete.setOnClickListener {
            val textId = sheet.page.selectedTextId
            if (textId != null) {
                history { it.removeText(textId) }
                sheet.page.clearTextSelection()
            } else {
                selectionDelete.performClick()
            }
        }
    }

    private fun updateSelectionBar() {
        if (namedSketch == null || focusMode) {
            selectionBar.visibility = View.GONE
            floatingSelectionPill.visibility = View.GONE
            return
        }
        val sel = sheet.page.strokeSelection
        val doc = sheet.page.document
        val hasSel = sel.enabled && sel.hasSelection && doc != null
        val showPasteOnly = sel.enabled && !sel.hasSelection && doc != null && SketchClipboard.hasContent && doc.canEditActive
        val show = hasSel || showPasteOnly
        selectionBar.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            val selVis = if (hasSel) View.VISIBLE else View.GONE
            selectionCopy.visibility = selVis
            selectionDuplicate.visibility = selVis
            selectionFlipH.visibility = selVis
            selectionFlipV.visibility = selVis
            selectionRestyle.visibility = selVis
            selectionDelete.visibility = selVis
            selectionDone.visibility = selVis
            selectionPaste.visibility = if (SketchClipboard.hasContent && doc!!.canEditActive) View.VISIBLE else View.GONE
            if (!hasSel) {
                selectionCount.setText(R.string.selection_clipboard_ready)
                selectionGroup.visibility = View.GONE
                selectionLayer.visibility = View.GONE
            } else {
                selectionCount.text = getString(R.string.selection_count, sel.selected.size)
                val active = sel.activeStrokes(doc!!)
                val allSameGroup = active.isNotEmpty() && active.first().groupId != 0L &&
                    active.all { it.groupId == active.first().groupId }
                if (allSameGroup) {
                    selectionGroup.visibility = View.VISIBLE
                    selectionGroup.setText(R.string.selection_action_ungroup)
                } else if (active.size >= 2) {
                    selectionGroup.visibility = View.VISIBLE
                    selectionGroup.setText(R.string.selection_action_group)
                } else {
                    selectionGroup.visibility = View.GONE
                }
                val hasLayerTargets = doc.layers.any { it.id != doc.activeLayerId && it.visible && !it.locked }
                selectionLayer.visibility = if (hasLayerTargets) View.VISIBLE else View.GONE
            }
        }
        updateFloatingSelectionPill()
        updateModeHintChip()
    }

    private fun updateFloatingSelectionPill() {
        if (namedSketch == null || focusMode || !::sheetHost.isInitialized || sheetHost.width <= 0 || sheetHost.height <= 0) {
            if (::floatingSelectionPill.isInitialized) floatingSelectionPill.visibility = View.GONE
            return
        }
        val doc = sheet.page.document ?: run {
            floatingSelectionPill.visibility = View.GONE
            return
        }
        val strokeBox = sheet.page.strokeSelection.selectionScreenBounds(doc)
        val textBox = if (strokeBox == null) sheet.page.selectedTextScreenBounds(doc) else null
        val box = strokeBox ?: textBox ?: run {
            floatingSelectionPill.visibility = View.GONE
            return
        }
        if (strokeBox != null) {
            floatingEdit.visibility = View.GONE
            floatingDup.visibility = View.VISIBLE
            floatingFlip.visibility = View.VISIBLE
            floatingDelete.visibility = View.VISIBLE
            val active = sheet.page.strokeSelection.activeStrokes(doc)
            val allSameGroup = active.isNotEmpty() && active.first().groupId != 0L &&
                active.all { it.groupId == active.first().groupId }
            if (allSameGroup) {
                floatingGroup.visibility = View.VISIBLE
                floatingGroup.setText(R.string.selection_action_ungroup)
            } else if (active.size >= 2) {
                floatingGroup.visibility = View.VISIBLE
                floatingGroup.setText(R.string.selection_action_group)
            } else {
                floatingGroup.visibility = View.GONE
            }
        } else {
            floatingEdit.visibility = View.VISIBLE
            floatingDup.visibility = View.GONE
            floatingGroup.visibility = View.GONE
            floatingFlip.visibility = View.GONE
            floatingDelete.visibility = View.VISIBLE
        }
        floatingSelectionPill.measure(
            View.MeasureSpec.makeMeasureSpec(sheetHost.width, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(dp(44), View.MeasureSpec.AT_MOST),
        )
        val pw = floatingSelectionPill.measuredWidth
        val ph = floatingSelectionPill.measuredHeight
        val pad = dp(10)
        val minTop = if (selectionBar.visibility == View.VISIBLE) dp(54) else pad
        val gap = dp(14)
        val cx = ((box.left + box.right) * 0.5f - pw * 0.5f).roundToInt()
            .coerceIn(pad, (sheetHost.width - pw - pad).coerceAtLeast(pad))
        val belowY = (box.bottom + gap).roundToInt()
        val aboveY = (box.top - ph - dp(38)).roundToInt() // Clear top rotation handle stem.
        val topY = when {
            belowY + ph + pad <= sheetHost.height -> maxOf(minTop, belowY)
            aboveY >= minTop -> aboveY
            else -> (sheetHost.height - ph - pad).coerceAtLeast(minTop)
        }
        val lp = floatingSelectionPill.layoutParams as FrameLayout.LayoutParams
        if (lp.leftMargin != cx || lp.topMargin != topY) {
            lp.leftMargin = cx
            lp.topMargin = topY
            floatingSelectionPill.layoutParams = lp
        }
        floatingSelectionPill.visibility = View.VISIBLE
    }

    private fun updateModeHintChip() {
        if (!::modeHintChip.isInitialized) return
        if (namedSketch == null || focusMode) {
            modeHintChip.visibility = View.GONE
            return
        }
        val page = sheet.page
        val hintRes = when {
            page.imageSelection.enabled -> R.string.hint_image_edit
            page.partialErase -> R.string.hint_partial_eraser
            page.lineTool -> R.string.hint_line_tool
            page.textTool -> R.string.hint_text_tool
            page.strokeSelection.enabled && !page.strokeSelection.quickSelect && !page.strokeSelection.hasSelection ->
                R.string.hint_lasso_tool
            else -> 0
        }
        if (hintRes == 0) {
            modeHintChip.visibility = View.GONE
        } else {
            modeHintChip.setText(hintRes)
            modeHintChip.visibility = View.VISIBLE
        }
    }

    private fun rememberedColorFor(style: InkStyle): InkColor {
        if (sheet.page.penStyle == style) return sheet.page.inkColor
        val (_, defColor) = defaultPreset(style)
        val colorKey = "${INK_COLOR}_${style.wire}"
        val colorWire = if (toolPreferences.contains(colorKey)) toolPreferences.getInt(colorKey, defColor.wire)
        else if (style == InkStyle.PEN) toolPreferences.getInt(INK_COLOR, defColor.wire) else defColor.wire
        return InkColor.entries.firstOrNull { it.wire == colorWire } ?: defColor
    }

    private fun brushIconWithColorBadge(style: InkStyle, iconRes: Int, enabled: Boolean): Drawable {
        val base = getDrawable(iconRes)!!.mutate()
        base.setTint(getColor(if (enabled) R.color.editor_ink else R.color.editor_disabled))
        val dotSize = dp(7)
        val dot = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(dotSize, dotSize)
            setColor(Color.BLACK or rememberedColorFor(style).rgb)
            setStroke(dp(1), Color.WHITE)
        }
        return LayerDrawable(arrayOf(base, dot)).apply {
            val iconSize = dp(24)
            setLayerSize(0, iconSize, iconSize)
            setLayerGravity(0, Gravity.CENTER)
            setLayerSize(1, dotSize, dotSize)
            setLayerGravity(1, Gravity.BOTTOM or Gravity.END)
            setLayerInsetBottom(1, dp(1))
            setLayerInsetEnd(1, dp(1))
        }
    }

    private fun openInkPopover(anchor: View) {
        val page = sheet.page
        inkPopover.show(anchor, widths, page.penSize, page.customWidthMultiplier, colors, page.inkColor, page.penStyle,
            page.zoomRelativeSize,
            changeWidth = { size ->
                if (page.penSize != size) {
                    page.penSize = size
                    saveBrushPreset(page.penStyle, size, page.inkColor)
                    updateInkStrip()
                    sheet.inkSettingsChanged()
                }
            },
            changeWidthMultiplier = { mult ->
                if (page.customWidthMultiplier != mult) {
                    page.customWidthMultiplier = mult
                    saveBrushPreset(page.penStyle, page.penSize, page.inkColor, mult)
                    sheet.inkSettingsChanged()
                }
            },
            changeColor = { color ->
                if (page.inkColor != color) {
                    page.inkColor = color
                    saveBrushPreset(page.penStyle, page.penSize, color)
                    updateInkStrip()
                    sheet.inkSettingsChanged()
                }
            },
            changeZoomRelative = { relative ->
                if (page.zoomRelativeSize != relative) {
                    page.zoomRelativeSize = relative
                    toolPreferences.edit().putBoolean(ZOOM_RELATIVE_SIZE, relative).apply()
                    sheet.inkSettingsChanged()
                }
            })
    }

    private fun setupInkStrip() {
        val page = sheet.page
        inkPopover = InkPopover(findViewById<FrameLayout>(android.R.id.content), sheet::menuVisible)
        inkWidth = findViewById(R.id.ink_width)
        inkColor = findViewById(R.id.ink_color)
        inkEraser = findViewById(R.id.ink_eraser)
        toolLasso = findViewById(R.id.tool_lasso)
        toolLine = findViewById(R.id.tool_line)
        toolText = findViewById(R.id.tool_text)
        brushes = mapOf(
            InkStyle.FINELINER to findViewById(R.id.brush_fineliner),
            InkStyle.PEN to findViewById(R.id.brush_pen),
            InkStyle.PENCIL to findViewById(R.id.brush_pencil),
            InkStyle.BRUSH to findViewById(R.id.brush_brush),
            InkStyle.HIGHLIGHTER to findViewById(R.id.brush_highlighter),
        )
        quickColorButtons = listOf(
            findViewById(R.id.quick_color_black),
            findViewById(R.id.quick_color_blue),
            findViewById(R.id.quick_color_red),
            findViewById(R.id.quick_color_yellow),
        )
        for (i in quickColorSlots.indices) {
            val savedWire = toolPreferences.getInt("${QUICK_COLOR_PREFIX}$i", quickColorSlots[i].wire)
            quickColorSlots[i] = InkColor.entries.firstOrNull { it.wire == savedWire } ?: quickColorSlots[i]
        }
        toolRail.visibility = View.VISIBLE
        findViewById<View>(R.id.ink_strip).visibility = View.VISIBLE
        inkEraser.visibility = View.VISIBLE
        inkColor.imageTintList = null // The outline stays dark; the swatch retains its own color.
        brushes.forEach { (style, button) ->
            button.imageTintList = null
            button.tooltipText = button.contentDescription
            button.setOnClickListener {
                if (page.imageSelection.enabled) setImageMode(false)
                val wasLasso = page.strokeSelection.enabled
                val alreadyActiveFreehand = !wasLasso && page.penStyle == style && !page.eraseWithNib &&
                    !page.partialErase && !page.lineTool && !page.textTool && page.selectedTextId == null
                if (alreadyActiveFreehand) {
                    // Tapping the already-active brush opens its Width + Color popover right beside it.
                    openInkPopover(button)
                    return@setOnClickListener
                }
                if (wasLasso) page.strokeSelection.setEnabled(false)
                sheet.cancelGesture()
                page.clearTextSelection()
                page.eraseWithNib = false
                page.partialErase = false
                page.lineTool = false
                page.textTool = false
                if (page.penStyle != style) {
                    page.penStyle = style
                    loadBrushPreset(style)
                }
                toolPreferences.edit().putInt(PEN_STYLE, style.wire).apply()
                updateInkStrip()
                sheet.inkSettingsChanged()
            }
        }
        quickColorButtons.forEachIndexed { slotIndex, button ->
            button.imageTintList = null
            button.setOnClickListener {
                val color = quickColorSlots[slotIndex]
                // 1-tap recolor when strokes/groups or a text label are selected!
                if (page.strokeSelection.enabled && page.strokeSelection.hasSelection) {
                    val ids = page.strokeSelection.selected.toSet()
                    history { it.restyleStrokes(ids, color = color) }
                    page.inkColor = color
                    saveBrushPreset(page.penStyle, page.penSize, color)
                    updateInkStrip()
                    sheet.inkSettingsChanged()
                    return@setOnClickListener
                }
                val textId = page.selectedTextId
                if (textId != null) {
                    history { it.updateText(textId, color = color) }
                    page.inkColor = color
                    saveBrushPreset(page.penStyle, page.penSize, color)
                    updateInkStrip()
                    sheet.inkSettingsChanged()
                    return@setOnClickListener
                }
                if (page.imageSelection.enabled) setImageMode(false)
                if (page.strokeSelection.enabled) page.strokeSelection.setEnabled(false)
                sheet.cancelGesture()
                page.eraseWithNib = false
                page.partialErase = false
                page.lineTool = false
                page.textTool = false
                if (page.inkColor != color) {
                    page.inkColor = color
                    saveBrushPreset(page.penStyle, page.penSize, color)
                }
                updateInkStrip()
                sheet.inkSettingsChanged()
            }
            button.setOnLongClickListener {
                val color = page.inkColor
                quickColorSlots[slotIndex] = color
                toolPreferences.edit().putInt("${QUICK_COLOR_PREFIX}$slotIndex", color.wire).apply()
                updateInkStrip()
                val label = getString(colors.getValue(color))
                showNotice(getString(R.string.editor_quick_color_pinned, label))
                true
            }
        }
        inkEraser.tooltipText = inkEraser.contentDescription
        inkEraser.setOnClickListener {
            if (page.imageSelection.enabled) setImageMode(false)
            if (page.strokeSelection.enabled) page.strokeSelection.setEnabled(false)
            sheet.cancelGesture()
            page.clearTextSelection()
            // Tap cycles: Off -> Whole eraser -> Partial eraser -> Whole eraser (re-tap toggles mode cleanly!).
            when {
                !page.eraseWithNib && !page.partialErase -> {
                    page.eraseWithNib = true
                    page.partialErase = false
                }
                page.eraseWithNib -> {
                    page.eraseWithNib = false
                    page.partialErase = true
                }
                else -> {
                    page.eraseWithNib = true
                    page.partialErase = false
                }
            }
            page.lineTool = false
            page.textTool = false
            updateInkStrip()
            sheet.inkSettingsChanged()
        }
        inkEraser.setOnLongClickListener {
            if (page.imageSelection.enabled) setImageMode(false)
            if (page.strokeSelection.enabled) page.strokeSelection.setEnabled(false)
            sheet.cancelGesture()
            page.eraseWithNib = false
            page.partialErase = !page.partialErase
            page.lineTool = false
            page.textTool = false
            updateInkStrip()
            sheet.inkSettingsChanged()
            true
        }
        toolLasso.setOnClickListener {
            if (page.imageSelection.enabled) setImageMode(false)
            sheet.cancelGesture()
            page.clearTextSelection()
            val enable = !page.strokeSelection.enabled || page.strokeSelection.quickSelect
            page.strokeSelection.setEnabled(enable)
            page.eraseWithNib = false
            page.partialErase = false
            page.lineTool = false
            page.textTool = false
            updateInkStrip()
            sheet.inkSettingsChanged()
        }
        toolLine.setOnClickListener {
            if (page.imageSelection.enabled) setImageMode(false)
            if (page.strokeSelection.enabled) page.strokeSelection.setEnabled(false)
            sheet.cancelGesture()
            page.lineTool = !page.lineTool
            page.eraseWithNib = false
            page.partialErase = false
            page.textTool = false
            updateInkStrip()
            sheet.inkSettingsChanged()
        }
        toolText.setOnClickListener {
            if (page.imageSelection.enabled) setImageMode(false)
            if (page.strokeSelection.enabled) page.strokeSelection.setEnabled(false)
            sheet.cancelGesture()
            page.textTool = !page.textTool
            page.eraseWithNib = false
            page.partialErase = false
            page.lineTool = false
            updateInkStrip()
            sheet.inkSettingsChanged()
        }
        val showInkSettings = View.OnClickListener { anchor -> openInkPopover(anchor) }
        inkWidth.setOnClickListener(showInkSettings)
        inkColor.setOnClickListener(showInkSettings)
        updateInkStrip()
    }

    private fun updateInkStrip() {
        val page = sheet.page
        val freehand = (!page.strokeSelection.enabled || page.strokeSelection.quickSelect) &&
            !page.eraseWithNib && !page.partialErase && !page.lineTool && !page.textTool
        fun View.markActive(active: Boolean) {
            isActivated = active // The monochrome toolbar background draws a selection outline.
            isSelected = active
        }
        syncImageTool()
        val hasDoc = page.document != null
        brushes.forEach { (style, button) ->
            val iconRes = when (style) {
                InkStyle.FINELINER -> R.drawable.ic_fineliner
                InkStyle.PEN -> R.drawable.ic_pen
                InkStyle.PENCIL -> R.drawable.ic_pencil
                InkStyle.BRUSH -> R.drawable.ic_brush
                InkStyle.HIGHLIGHTER -> R.drawable.ic_highlighter
            }
            button.setImageDrawable(brushIconWithColorBadge(style, iconRes, hasDoc))
            button.markActive(freehand && page.penStyle == style)
        }
        quickColorButtons.forEachIndexed { i, button ->
            val color = quickColorSlots[i]
            val label = getText(colors.getValue(color))
            button.setImageDrawable(inkSwatch(color))
            button.contentDescription = label
            button.tooltipText = label
            button.markActive(page.inkColor == color)
        }
        inkEraser.setImageResource(if (page.partialErase) R.drawable.ic_eraser_partial else R.drawable.ic_eraser)
        inkEraser.contentDescription = getText(if (page.partialErase) R.string.sketchbook_partial_erase else R.string.sketchbook_eraser)
        inkEraser.tooltipText = inkEraser.contentDescription
        inkEraser.markActive(page.eraseWithNib || page.partialErase)
        toolLasso.markActive(page.strokeSelection.enabled && !page.strokeSelection.quickSelect)
        toolLine.markActive(page.lineTool)
        toolText.markActive(page.textTool)
        updateSelectionBar()
        updateModeHintChip()
        inkWidth.setImageDrawable(widthSample(page.penSize))
        inkWidth.contentDescription = getString(R.string.editor_width_value, getText(widths.getValue(page.penSize)))
        inkWidth.tooltipText = inkWidth.contentDescription
        inkColor.setImageDrawable(inkSwatch(page.inkColor))
        inkColor.contentDescription = getString(R.string.editor_color_value, getText(colors.getValue(page.inkColor)))
        inkColor.tooltipText = inkColor.contentDescription
    }

    private fun showNotice(text: CharSequence, durationMs: Long = 2200L) {
        if (!::toastPill.isInitialized) {
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            return
        }
        toastPill.removeCallbacks(hideToastPill)
        toastText.text = text
        toastDivider.visibility = View.GONE
        toastAction.visibility = View.GONE
        toastAction.setOnClickListener(null)
        toastPill.visibility = View.VISIBLE
        toastPill.postDelayed(hideToastPill, durationMs)
    }

    private fun showActionNotice(
        text: CharSequence,
        actionLabel: CharSequence,
        durationMs: Long = 3800L,
        onAction: () -> Unit,
    ) {
        if (!::toastPill.isInitialized) return
        toastPill.removeCallbacks(hideToastPill)
        toastText.text = text
        toastDivider.visibility = View.VISIBLE
        toastAction.text = actionLabel
        toastAction.visibility = View.VISIBLE
        toastAction.setOnClickListener {
            toastPill.removeCallbacks(hideToastPill)
            hideToastPill.run()
            onAction()
        }
        toastPill.visibility = View.VISIBLE
        toastPill.postDelayed(hideToastPill, durationMs)
    }

    private fun showNotice(label: Int, durationMs: Long = 2200L) = showNotice(getText(label), durationMs)

    private fun message(label: Int) = showNotice(label, 3000L)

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
        drawingTool.isActivated = page.imageSelection.enabled || page.partialErase || page.recognizeShapes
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
            outState.putBoolean(FOCUS_MODE, focusMode)
            currentTitle?.let { outState.putString(CURRENT_TITLE, it) }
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
            showNotice(R.string.dispatch_edit_refused)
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
            if (doc == null && ::viewPopover.isInitialized) viewPopover.dismiss()
            val brushEnabledChanged = brushes.values.firstOrNull()?.isEnabled != (doc != null)
            brushes.values.forEach { it.setEnabledIfChanged(doc != null) }
            if (brushEnabledChanged) updateInkStrip()
            quickColorButtons.forEach { it.setEnabledIfChanged(doc != null) }
            inkWidth.setEnabledIfChanged(doc != null)
            inkColor.setEnabledIfChanged(doc != null)
            inkEraser.setEnabledIfChanged(doc != null)
            toolLasso.setEnabledIfChanged(doc != null)
            toolLine.setEnabledIfChanged(doc != null)
            toolText.setEnabledIfChanged(doc != null)
            zoomBadge.setEnabledIfChanged(doc != null)
            einkRefresh.setEnabledIfChanged(doc != null)
        }
        updateLayersBadge()
        updateSelectionBar()
        updateZoomBadge()
        updateOffscreenReturnPill()
        toolbar.display(if (document != null && doc == null) Status.OPENING else editor.status)
        if (pendingImage != null && (doc != null || editor.status == Status.OPEN_FAILED)) {
            // Session refresh can run inside attach or edit. Finish on the next owner turn.
            findViewById<View>(R.id.sheet).post { finishImageImport() }
        }
    }

    internal fun returnToSketchbook() {
        if (activeMenu != null) { activeMenu?.dismiss(); return }
        if (::inkPopover.isInitialized && inkPopover.dismiss()) return
        if (::viewPopover.isInitialized && viewPopover.dismiss()) return
        if (focusMode) { setFocusMode(false); return }
        val sketch = namedSketch
        if (sketch != null && picker != 0) {
            showNotice(R.string.sketchbook_wait_picker)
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
            showNotice(message)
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
        if (::hoverCursor.isInitialized) hoverCursor.clear()
        if (::toastPill.isInitialized) {
            toastPill.removeCallbacks(hideToastPill)
            hideToastPill.run()
        }
        activeMenu?.dismiss()
        activeMenu = null
        closeLayers()
        if (::inkPopover.isInitialized) inkPopover.dismiss()
        if (::viewPopover.isInitialized) viewPopover.dismiss()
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
        const val CURRENT_TITLE = "currentTitle"
        const val LINE_TOOL = "lineTool"
        const val PARTIAL_ERASE = "partialErase"
        const val PEN_SIZE = "penSize"
        const val PEN_STYLE = "penStyle"
        const val PEN_WIDTH_MULT = "penWidthMult"
        const val INK_COLOR = "inkColor"
        const val QUICK_COLOR_PREFIX = "quickColor_"
        const val ZOOM_RELATIVE_SIZE = "zoomRelativeSize"
        const val RAIL_ON_RIGHT = "railOnRight"
        const val FOCUS_MODE = "focusMode"
        const val ROTATION_LOCKED = "rotationLocked"
        const val ANGLE_SNAP = "angleSnap"
        const val STYLUS_BUTTON = "stylusButton"
        const val TEXT_FONT_SIZE = "textFontSize"
        val widths = linkedMapOf(PenSize.THIN to R.string.pen_thin,
            PenSize.MEDIUM to R.string.pen_medium, PenSize.THICK to R.string.pen_thick)
        val colors = linkedMapOf(
            InkColor.BLACK to R.string.ink_black,
            InkColor.GRAY to R.string.ink_gray,
            InkColor.LIGHT_GRAY to R.string.ink_light_gray,
            InkColor.BROWN to R.string.ink_brown,
            InkColor.RED to R.string.ink_red,
            InkColor.ORANGE to R.string.ink_orange,
            InkColor.YELLOW to R.string.ink_yellow,
            InkColor.GREEN to R.string.ink_green,
            InkColor.TEAL to R.string.ink_teal,
            InkColor.BLUE to R.string.ink_blue,
            InkColor.PURPLE to R.string.ink_purple,
            InkColor.PINK to R.string.ink_pink,
        )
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
