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
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsetsController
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
import org.sketchfield.core.canvas.PageFrame
import org.sketchfield.core.canvas.PageFrames
import org.sketchfield.core.canvas.PageNavigator
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.SymmetryGuide
import org.sketchfield.core.canvas.ViewBookmark
import org.sketchfield.core.canvas.ViewBookmarks
import org.sketchfield.core.document.DocumentLayer
import org.sketchfield.core.document.DocumentText
import org.sketchfield.core.document.ImageAsset
import org.sketchfield.core.document.PageLayout
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.geometry.AlignDistribute
import org.sketchfield.core.ink.DashPattern
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.ShapeKind
import org.sketchfield.prototype.checkpoint.EditorSession.Attachment
import org.sketchfield.prototype.checkpoint.EditorSession.EditResult
import org.sketchfield.prototype.checkpoint.EditorSession.Status

open class EditorActivity : Activity() {
    internal open val slot = Sheet.ORIGINAL
    internal open val namedSketch: Sketchbook.Entry? get() = null
    private val app get() = application as EditorApplication
    private val prefs by lazy { EditorPreferences(this) }
    private val trial get() = if (slot == Sheet.ORIGINAL && namedSketch == null) app.editDispatchTrial else null
    private data class SavedExport(
        val revision: Long,
        val sketchId: String?,
        val region: ViewPng.Region?,
        val entireCanvas: Boolean = false,
        val transparentBackground: Boolean = false,
        val includePaperGrid: Boolean = false,
    )

    private var picker = 0
    private var selectedExport: SavedExport? = null
    private var imageLayer = 0L // Retain the requested destination across the picker, never pick another layer.
    private var loadingImage = false
    private var pendingImage: ImageAsset? = null
    private var sharedImportConsumed = false
    private data class PendingPdfImport(
        val assets: List<ImageAsset>,
        val horizontal: Boolean,
        val createPdfLayer: Boolean,
    )
    private var pendingPdf: PendingPdfImport? = null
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
    private lateinit var pageJumpBar: LinearLayout
    private lateinit var pageJumpPrev: TextView
    private lateinit var pageJumpLabel: TextView
    private lateinit var pageJumpNext: TextView
    private var referencePin: ReferenceImagePin? = null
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
    private lateinit var floatingAlign: TextView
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
        pageJumpBar = findViewById(R.id.page_jump_bar)
        pageJumpPrev = findViewById(R.id.page_jump_prev)
        pageJumpLabel = findViewById(R.id.page_jump_label)
        pageJumpNext = findViewById(R.id.page_jump_next)
        pageJumpPrev.setOnClickListener { stepPageJump(-1) }
        pageJumpNext.setOnClickListener { stepPageJump(+1) }
        pageJumpLabel.setOnClickListener { stepPageJump(0) }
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
        floatingAlign = findViewById(R.id.floating_align)
        floatingDelete = findViewById(R.id.floating_delete)
        overview = findViewById(R.id.overview)
        overview.setOnClickListener { sheet.overview() }
        undo = findViewById(R.id.undo)
        redo = findViewById(R.id.redo)
        redo.setOnClickListener { history(StrokeDocument::redo) }
        drawingTool = findViewById(R.id.drawing_tool)
        drawingTool.setOnClickListener { if (sheet.page.imageSelection.enabled) setImageMode(false) else showToolMenu(it) }
        sheetView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> finishImageImport(); finishPdfImport() }
        layers = findViewById(R.id.layers)
        layersBadge = findViewById(R.id.layers_badge)
        if (trial != null) layers.visibility = View.GONE
        layers.setOnClickListener { showLayers() }
        if (slot == Sheet.RECOVERED) toolbar.showRecoveredTitle()
        namedSketch?.let {
            sheet.page.eraseWithNib = savedInstanceState?.getBoolean(NIB_ERASER) == true
            sheet.page.lineTool = savedInstanceState?.getBoolean(LINE_TOOL) == true
            sheet.page.partialErase = savedInstanceState?.getBoolean(PARTIAL_ERASE) == true
            val style = prefs.penStyle
            sheet.page.penStyle = style
            loadBrushPreset(style)
            sheet.page.zoomRelativeSize = prefs.zoomRelativeSize
            sheet.page.rotationLocked = prefs.rotationLocked
            sheet.page.angleSnap = prefs.angleSnap
            sheet.page.gridSnap = prefs.gridSnap
            sheet.page.pressureCurve = prefs.pressureCurve
            sheet.page.shapeKind = prefs.shapeKind
            sheet.page.stylusButtonAction = prefs.stylusButtonAction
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
            sheet.page.onToolModeChanged = {
                updateInkStrip()
                sheet.inkSettingsChanged()
                updatePageJumpBar()
            }
            sheet.page.onTextTapped = ::showTextLabelDialog
            sheet.page.shapeFilled = prefs.shapeFilled
            sheet.page.dashPattern = prefs.dashPattern
            sheet.page.eraserRadiusDp = prefs.eraserRadiusDp
            sheet.page.onEyedropperColor = { picked ->
                if (picked != null) {
                    sheet.page.inkColor = picked
                    saveBrushPreset(sheet.page.penStyle, sheet.page.penSize, picked)
                    showNotice(getString(R.string.eyedropper_picked, getString(colors.getValue(picked))))
                } else {
                    showNotice(R.string.eyedropper_miss)
                }
                updateInkStrip()
                sheet.inkSettingsChanged()
            }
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
                            HoverCursorView.Style.ERASER, HoverCursorView.Style.PARTIAL_ERASER -> p.eraserRadiusDp * resources.displayMetrics.density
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
            railOnRight = prefs.railOnRight
            applyRailSide()
            setupInkStrip()
            setupSelectionBar()
            sheet.page.onViewportChanged = {
                updateZoomBadge()
                updateFloatingSelectionPill()
                updateOffscreenReturnPill()
                updatePageJumpBar()
            }
            sheet.page.strokeSelection.onSelectionChanged = ::updateSelectionBar
            updateZoomBadge()
            updateOffscreenReturnPill()
            updatePageJumpBar()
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
                selectedExport = SavedExport(
                    revision = revision,
                    sketchId = state.getString("exportEntryId"),
                    region = region,
                    entireCanvas = state.getBoolean("exportEntireCanvas", false),
                    transparentBackground = state.getBoolean("exportTransparent", false),
                    includePaperGrid = state.getBoolean("exportIncludeGrid", false),
                )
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
        val sketch = namedSketch
        val transfers = app.backups
        val params = EditorMenus.OverflowParams(
            sketch = sketch,
            doc = editor.document,
            isTrial = trial != null,
            isOriginalSlot = slot == Sheet.ORIGINAL,
            overviewEnabled = overview.isEnabled,
            railOnRight = railOnRight,
            imagePickerReady = picker == 0 && !loadingImage,
            savedRevision = editor.document?.revision?.takeIf { editor.status == Status.SAVED },
            transfersReady = !transfers.busy && picker == 0,
            transferNotice = transfers.notice,
            bookmarks = sketch?.let(app.sketchbook::bookmarks) ?: emptyList(),
            pageFrames = sketch?.let(app.sketchbook::pageFrames) ?: emptyList(),
            referencePinVisible = referencePin?.isVisible == true,
            page = sheet.page,
        )
        showSheetMenu(anchor) {
            EditorMenus.buildOverflow(this@EditorActivity, this, params, object : EditorMenus.OverflowCallbacks {
                override fun onRedo() = history(StrokeDocument::redo)
                override fun onOverview() = sheet.overview()
                override fun onFindText() {
                    val doc = sheet.page.document ?: return
                    val visibleIds = doc.layers.filter { it.visible }.mapTo(HashSet()) { it.id }
                    val items = doc.texts().filter { it.layerId in visibleIds }
                    EditorDialogs.showFindTextDialog(this@EditorActivity, items, sheet::menuVisible) { match ->
                        val b = match.inkBounds
                        val pad = maxOf(60.0, (b.right - b.left) * 0.4)
                        sheet.cancelGesture()
                        sheet.page.fitWorldRect(b.left - pad, b.top - pad, b.right + pad, b.bottom + pad)
                    }
                }
                override fun onSketchInfo() {
                    val doc = sheet.page.document ?: return
                    val title = currentTitle ?: sketch?.title ?: getString(R.string.sketchbook)
                    val gridLabel = getText(PaperTemplatePicker.descriptionRes(sheet.page.paperGrid, compact = true))
                    EditorDialogs.showSketchInfoDialog(
                        context = this@EditorActivity,
                        title = title,
                        doc = doc,
                        pageFrameCount = sheet.page.pageFrames.size,
                        paperGridLabel = gridLabel,
                        onMenuVisibility = sheet::menuVisible,
                    )
                }
                override fun onSaveBookmark() { sketch?.let(::promptSaveBookmark) }
                override fun onRestoreBookmark(bookmark: ViewBookmark) {
                    sheet.cancelGesture()
                    if (sheet.page.restoreCenter(bookmark.center)) sheet.page.redraw()
                }
                override fun onDeleteBookmark() { sketch?.let(::promptDeleteBookmark) }
                override fun onSelectPaperGrid(grid: PaperGrid) {
                    sheet.page.paperGrid = grid
                    sketch?.let { app.sketchbook.setPaperGrid(it, grid) }
                }
                override fun onToggleRailSide() {
                    railOnRight = !railOnRight
                    prefs.railOnRight = railOnRight
                    applyRailSide()
                }
                override fun onPasteImage() = pasteImage()
                override fun onInsertImage() = pick(INSERT_IMAGE)
                override fun onInsertPdf() = pick(INSERT_PDF)
                override fun onToggleReferencePin() {
                    val existing = referencePin
                    if (existing != null && existing.isVisible) {
                        existing.dismiss()
                        referencePin = null
                    } else {
                        pick(INSERT_REFERENCE_IMAGE)
                    }
                }
                override fun onManagePageFrames() { sketch?.let(::openPageFramesDialog) }
                override fun onToggleImageEdit(enable: Boolean) {
                    setImageMode(enable)
                    if (enable) message(R.string.image_edit_help)
                }
                override fun onToggleDimImagesForTracing() {
                    sheet.page.dimImagesForTracing = !sheet.page.dimImagesForTracing
                    sheet.page.redraw()
                }
                override fun onDeleteSelectedImage(id: Long) = history { it.deleteImage(id) }
                override fun onPasteClipboardStrokes() = pasteFromClipboard()
                override fun onDuplicateSelectedStrokes(ids: Set<Long>) {
                    var copied: List<Long> = emptyList()
                    history { copied = it.duplicateStrokes(ids, 24.0, 24.0).map { s -> s.id } }
                    if (copied.isNotEmpty()) sheet.page.strokeSelection.setSelection(copied)
                }
                override fun onAlignSelectedStrokes(ids: Set<Long>) = openAlignDistributeDialog(ids)
                override fun onBringSelectionToFront(ids: Set<Long>) = history { it.reorderStrokes(ids, toFront = true) }
                override fun onSendSelectionToBack(ids: Set<Long>) = history { it.reorderStrokes(ids, toFront = false) }
                override fun onRestyleSelectedStrokes(ids: Set<Long>) =
                    history { it.restyleStrokes(ids, color = sheet.page.inkColor, size = sheet.page.penSize) }
                override fun onMoveSelectionToLayer(ids: Set<Long>, targets: List<org.sketchfield.core.document.DocumentLayer>) =
                    promptMoveSelectionToLayer(ids, targets)
                override fun onDeleteSelectedStrokes(ids: Set<Long>) {
                    history { it.deleteStrokes(ids) }
                    sheet.page.strokeSelection.clearSelection()
                }
                override fun onClearStrokeSelection() = sheet.page.strokeSelection.clearSelection()
                override fun onExportSaved(revision: Long?) = pick(EXPORT, revision)
                override fun onExportPng(revision: Long?) = promptExportOptions(EXPORT_PNG, revision)
                override fun onExportSvg(revision: Long?) = promptExportOptions(EXPORT_SVG, revision)
                override fun onExportPdf(revision: Long?) = promptExportOptions(EXPORT_PDF, revision)
                override fun onExportFramesPdf(revision: Long?) = pick(EXPORT_FRAMES_PDF, revision)
                override fun onRestoreCopy() = pick(RESTORE)
                override fun onOpenRecoveredCopy() =
                    startActivity(Intent(this@EditorActivity, RecoveredActivity::class.java))
                override fun onBackToOriginal() = finish()
                override fun onReturnToSketchbook() = returnToSketchbook()
            })
        }
    }

    private fun openPageFramesDialog(sketch: Sketchbook.Entry) {
        val frames = app.sketchbook.pageFrames(sketch)
        val editor = attachment
        val savedRev = editor?.document?.revision?.takeIf { editor.status == Status.SAVED }
        val canExport = !app.backups.busy && picker == 0 && savedRev != null
        EditorDialogs.showPageFramesDialog(
            context = this,
            frames = frames,
            canAdd = frames.size < PageFrames.MAX_COUNT,
            canExportPdf = canExport,
            onMenuVisibility = sheet::menuVisible,
            onAddPreset = { preset ->
                val center = sheet.page.captureCenter()
                val cx = center?.x ?: 0.0
                val cy = center?.y ?: 0.0
                val frame = PageFrames.createNext(frames, preset, cx, cy)
                val updated = frames + frame
                app.sketchbook.setPageFrames(sketch, updated)
                sheet.page.pageFrames = updated
                sheet.page.fitPageFrame(frame)
                updatePageJumpBar()
                showNotice(getString(R.string.page_frames_added, frame.title))
            },
            onJumpTo = { frame -> sheet.page.fitPageFrame(frame) },
            onMove = { idx, delta ->
                val updated = PageFrames.move(frames, idx, delta)
                app.sketchbook.setPageFrames(sketch, updated)
                sheet.page.pageFrames = updated
                updatePageJumpBar()
                openPageFramesDialog(sketch)
            },
            onDelete = { idx ->
                val updated = frames.filterIndexed { i, _ -> i != idx }
                app.sketchbook.setPageFrames(sketch, updated)
                sheet.page.pageFrames = updated
                updatePageJumpBar()
                if (updated.isNotEmpty()) openPageFramesDialog(sketch)
            },
            onExportFramesPdf = { pick(EXPORT_FRAMES_PDF, savedRev) },
        )
    }

    private fun openAlignDistributeDialog(ids: Set<Long>) {
        val doc = sheet.page.document ?: return
        val unitCount = AlignDistribute.unitCount(doc, ids)
        if (unitCount < 2) return
        EditorDialogs.showAlignDistributeDialog(
            context = this,
            unitCount = unitCount,
            onMenuVisibility = sheet::menuVisible,
            onPick = { op ->
                history { AlignDistribute.apply(it, ids, op) }
                updateSelectionBar()
            },
        )
    }

    private fun promptSaveBookmark(sketch: Sketchbook.Entry) {
        val current = app.sketchbook.bookmarks(sketch)
        if (current.size >= ViewBookmarks.MAX_COUNT) {
            message(R.string.saved_view_limit)
            return
        }
        val center = sheet.page.captureCenter() ?: return
        EditorDialogs.showSaveBookmark(
            context = this,
            defaultName = getString(R.string.save_view_default, current.size + 1),
            onMenuVisibility = sheet::menuVisible,
        ) { name ->
            val updated = current.filterNot { it.name == name } + ViewBookmark(name, center)
            app.sketchbook.setBookmarks(sketch, updated)
        }
    }

    private fun promptMoveSelectionToLayer(ids: Set<Long>, targets: List<org.sketchfield.core.document.DocumentLayer>) {
        EditorDialogs.showMoveSelectionToLayer(this, targets, sheet::menuVisible) { destination ->
            history { it.restyleStrokes(ids, targetLayerId = destination.id) }
            sheet.page.strokeSelection.clearSelection()
        }
    }

    private fun promptDeleteBookmark(sketch: Sketchbook.Entry) {
        val current = app.sketchbook.bookmarks(sketch)
        EditorDialogs.showDeleteBookmark(this, current, sheet::menuVisible) { which ->
            app.sketchbook.setBookmarks(sketch, current.filterIndexed { i, _ -> i != which })
        }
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
        showSheetMenu(anchor) {
            EditorMenus.buildNibTools(
                context = this@EditorActivity,
                menu = this,
                page = sheet.page,
                onToolChanged = {
                    updateInkStrip()
                    sheet.inkSettingsChanged()
                },
                onStylusButtonChanged = { prefs.stylusButtonAction = it },
            )
        }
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

    private fun loadBrushPreset(style: InkStyle) {
        val preset = prefs.loadBrushPreset(style)
        sheet.page.penSize = preset.size
        sheet.page.inkColor = preset.color
        sheet.page.customWidthMultiplier = preset.widthMultiplier
        sheet.page.strokeSmoothing = preset.smoothing
    }

    private fun saveBrushPreset(
        style: InkStyle,
        size: PenSize,
        color: InkColor,
        widthMult: Float = sheet.page.customWidthMultiplier,
        smoothing: Float = sheet.page.strokeSmoothing,
    ) {
        prefs.saveBrushPreset(style, size, color, widthMult, smoothing)
    }

    private fun promptRenameActive(sketch: Sketchbook.Entry) {
        val current = currentTitle ?: sketch.title
        EditorDialogs.showRenameActive(this, current, sheet::menuVisible) { valid, dismiss ->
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
            if (started) dismiss() else showNotice(R.string.sketchbook_busy)
        }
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
            gridSnap = page.gridSnap,
            rulerVisible = page.ruler.visible,
            symmetryMode = page.symmetry.mode,
            currentGrid = page.paperGrid,
            bookmarks = bookmarks,
            pageFrames = page.pageFrames,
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
                prefs.rotationLocked = locked
            },
            onToggleAngleSnap = { snap ->
                page.angleSnap = snap
                prefs.angleSnap = snap
            },
            onToggleGridSnap = { snap ->
                page.gridSnap = snap
                prefs.gridSnap = snap
            },
            onToggleRuler = { show ->
                if (show && !page.ruler.visible) {
                    page.ruler.centerIn(sheetView.width, sheetView.height)
                    page.ruler.visible = true
                    showNotice(R.string.ruler_hint)
                } else {
                    page.ruler.visible = show
                }
                page.redraw()
                sheet.inkSettingsChanged()
                updatePageJumpBar()
            },
            onSelectSymmetry = { mode ->
                if (mode != SymmetryGuide.Mode.OFF && page.symmetry.mode != mode) {
                    page.symmetry.mode = mode
                    val center = page.captureCenter()
                    if (center != null) page.symmetry.centerAt(center.x, center.y)
                    showNotice(R.string.symmetry_hint)
                } else {
                    page.symmetry.mode = mode
                }
                page.redraw()
                sheet.inkSettingsChanged()
                updatePageJumpBar()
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
        updatePageJumpBar()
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
        updatePageJumpBar()
    }

    private fun pageJumpTargets(): List<PageNavigator.Target> {
        val page = sheet.page
        return PageNavigator.targets(page.pageFrames, page.document)
    }

    private fun updatePageJumpBar() {
        if (!::pageJumpBar.isInitialized || namedSketch == null) return
        val page = sheet.page
        val targets = pageJumpTargets()
        val show = targets.size >= 2 &&
            !focusMode &&
            !page.ruler.visible &&
            !page.strokeSelection.hasSelection &&
            (!::offscreenReturnPill.isInitialized || offscreenReturnPill.visibility != View.VISIBLE)
        if (!show) {
            if (pageJumpBar.visibility != View.GONE) pageJumpBar.visibility = View.GONE
            return
        }
        val center = page.captureCenter()
        val idx = if (center != null) PageNavigator.currentIndex(targets, center.x, center.y) else 0
        pageJumpLabel.text = getString(R.string.page_jump_status, idx + 1, targets.size)
        pageJumpPrev.isEnabled = idx > 0
        pageJumpPrev.alpha = if (idx > 0) 1f else 0.35f
        pageJumpNext.isEnabled = idx < targets.lastIndex
        pageJumpNext.alpha = if (idx < targets.lastIndex) 1f else 0.35f
        if (pageJumpBar.visibility != View.VISIBLE) pageJumpBar.visibility = View.VISIBLE
    }

    private fun stepPageJump(delta: Int) {
        val targets = pageJumpTargets()
        if (targets.size < 2) return
        val center = sheet.page.captureCenter()
        val cur = if (center != null) PageNavigator.currentIndex(targets, center.x, center.y) else 0
        val next = PageNavigator.stepIndex(cur, delta, targets.size)
        val target = targets[next]
        sheet.cancelGesture()
        sheet.page.fitWorldRect(target.left, target.top, target.right, target.bottom)
        updatePageJumpBar()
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
        EditorDialogs.showTextLabel(
            context = this,
            existing = existing,
            initialFontSize = prefs.textFontSize,
            onMenuVisibility = sheet::menuVisible,
            onCommit = { text, chosenSize ->
                prefs.textFontSize = chosenSize
                if (existing == null) {
                    history { it.addText(wx, wy, text, chosenSize, sheet.page.inkColor) }
                } else {
                    history { it.updateText(existing.id, text = text, fontSize = chosenSize, color = sheet.page.inkColor) }
                }
            },
            onDelete = if (existing != null) {
                {
                    history { it.removeText(existing.id) }
                    sheet.page.clearTextSelection()
                }
            } else null,
        )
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
        floatingAlign.setOnClickListener {
            val ids = sheet.page.strokeSelection.selected.toSet()
            if (ids.isNotEmpty()) openAlignDistributeDialog(ids)
        }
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
        updatePageJumpBar()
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
            floatingAlign.visibility = if (AlignDistribute.unitCount(doc, sheet.page.strokeSelection.selected) >= 2) View.VISIBLE else View.GONE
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
            floatingAlign.visibility = View.GONE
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
        val hintText: CharSequence? = when {
            page.imageSelection.enabled -> getText(R.string.hint_image_edit)
            page.partialErase -> getText(R.string.hint_partial_eraser)
            page.lineTool -> getString(R.string.mode_hint_shape, getString(shapeLabel(page.shapeKind)))
            page.textTool -> getText(R.string.hint_text_tool)
            page.strokeSelection.enabled && !page.strokeSelection.quickSelect && !page.strokeSelection.hasSelection ->
                getText(R.string.hint_lasso_tool)
            else -> null
        }
        if (hintText == null) {
            modeHintChip.visibility = View.GONE
        } else {
            modeHintChip.text = hintText
            modeHintChip.visibility = View.VISIBLE
        }
    }

    private fun shapeLabel(kind: ShapeKind): Int = when (kind) {
        ShapeKind.LINE -> R.string.shape_line
        ShapeKind.ARROW -> R.string.shape_arrow
        ShapeKind.RECTANGLE -> R.string.shape_rectangle
        ShapeKind.ROUNDED_RECT -> R.string.shape_rounded_rect
        ShapeKind.ELLIPSE -> R.string.shape_ellipse
        ShapeKind.DIAMOND -> R.string.shape_diamond
    }

    private fun showShapeMenu(anchor: View) {
        val page = sheet.page
        showSheetMenu(anchor) {
            section(R.string.shape_menu_title)
            for (kind in ShapeKind.entries) {
                item(labelRes = shapeLabel(kind), checked = page.lineTool && page.shapeKind == kind) {
                    if (page.imageSelection.enabled) setImageMode(false)
                    if (page.strokeSelection.enabled) page.strokeSelection.setEnabled(false)
                    sheet.cancelGesture()
                    page.shapeKind = kind
                    prefs.shapeKind = kind
                    page.lineTool = true
                    page.eraseWithNib = false
                    page.partialErase = false
                    page.textTool = false
                    updateInkStrip()
                    sheet.inkSettingsChanged()
                }
            }
            divider()
            item(R.string.shape_fill_toggle, checked = page.shapeFilled) {
                page.shapeFilled = !page.shapeFilled
                prefs.shapeFilled = page.shapeFilled
            }
            divider()
            section(R.string.dash_pattern_title)
            for ((pat, labelRes) in listOf(
                DashPattern.SOLID to R.string.dash_solid,
                DashPattern.DASHED to R.string.dash_dashed,
                DashPattern.DOTTED to R.string.dash_dotted,
            )) {
                item(labelRes, checked = page.dashPattern == pat) {
                    page.dashPattern = pat
                    prefs.dashPattern = pat
                }
            }
            if (page.lineTool) {
                divider()
                item(R.string.shape_exit, iconRes = R.drawable.ic_pen) {
                    sheet.cancelGesture()
                    page.lineTool = false
                    updateInkStrip()
                    sheet.inkSettingsChanged()
                }
            }
        }
    }

    private fun rememberedColorFor(style: InkStyle): InkColor =
        if (sheet.page.penStyle == style) sheet.page.inkColor else prefs.loadBrushPreset(style).color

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
            smoothing = page.strokeSmoothing,
            pressureCurve = page.pressureCurve,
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
                    prefs.zoomRelativeSize = relative
                    sheet.inkSettingsChanged()
                }
            },
            changeSmoothing = { smooth ->
                if (page.strokeSmoothing != smooth) {
                    page.strokeSmoothing = smooth
                    saveBrushPreset(page.penStyle, page.penSize, page.inkColor, page.customWidthMultiplier, smooth)
                }
            },
            changePressureCurve = { curve ->
                if (page.pressureCurve != curve) {
                    page.pressureCurve = curve
                    prefs.pressureCurve = curve
                }
            },
            onPickEyedropper = {
                sheet.cancelGesture()
                page.eyedropperMode = true
                showNotice(R.string.eyedropper_active, 3200L)
                sheet.inkSettingsChanged()
            },
            favorites = (0..2).map { prefs.loadFavoriteBrush(it) },
            onSelectFavorite = { slotIdx ->
                val fav = prefs.loadFavoriteBrush(slotIdx)
                if (page.imageSelection.enabled) setImageMode(false)
                if (page.strokeSelection.enabled) page.strokeSelection.setEnabled(false)
                sheet.cancelGesture()
                page.eraseWithNib = false
                page.partialErase = false
                page.lineTool = false
                page.textTool = false
                page.penStyle = fav.style
                page.penSize = fav.size
                page.inkColor = fav.color
                page.customWidthMultiplier = fav.widthMultiplier
                page.strokeSmoothing = fav.smoothing
                page.pressureCurve = fav.pressureCurve
                prefs.penStyle = fav.style
                prefs.pressureCurve = fav.pressureCurve
                saveBrushPreset(fav.style, fav.size, fav.color, fav.widthMultiplier, fav.smoothing)
                updateInkStrip()
                sheet.inkSettingsChanged()
            },
            onSaveFavorite = { slotIdx ->
                val current = EditorPreferences.FavoriteBrush(
                    style = page.penStyle,
                    size = page.penSize,
                    color = page.inkColor,
                    widthMultiplier = page.customWidthMultiplier,
                    smoothing = page.strokeSmoothing,
                    pressureCurve = page.pressureCurve,
                )
                prefs.saveFavoriteBrush(slotIdx, current)
                showNotice(getString(R.string.editor_brush_preset_saved, slotIdx + 1))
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
        val loadedSlots = prefs.loadQuickColors(quickColorSlots)
        for (i in quickColorSlots.indices) quickColorSlots[i] = loadedSlots[i]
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
                prefs.penStyle = style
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
                prefs.saveQuickColor(slotIndex, color)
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
            EditorDialogs.showEraserDialog(
                context = this,
                isPartial = page.partialErase,
                radiusDp = page.eraserRadiusDp,
                onMenuVisibility = sheet::menuVisible,
                onApply = { partial, radiusDp ->
                    page.eraserRadiusDp = radiusDp
                    prefs.eraserRadiusDp = radiusDp
                    page.eraseWithNib = !partial
                    page.partialErase = partial
                    page.lineTool = false
                    page.textTool = false
                    updateInkStrip()
                    sheet.inkSettingsChanged()
                },
            )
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
            if (page.lineTool) {
                showShapeMenu(it)
                return@setOnClickListener
            }
            page.lineTool = true
            page.eraseWithNib = false
            page.partialErase = false
            page.textTool = false
            updateInkStrip()
            sheet.inkSettingsChanged()
        }
        toolLine.setOnLongClickListener {
            showShapeMenu(it)
            true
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

    private fun receivePdfCount(uri: Uri, result: Result<Int>) {
        if (isDestroyed || isFinishing) return
        val totalPages = result.getOrNull()
        if (totalPages == null || totalPages <= 0) {
            loadingImage = false
            message(R.string.pdf_load_failed)
            return
        }
        val doc = sheet.page.document
        if (doc == null || !checkImageDestination(doc, imageLayer)) {
            loadingImage = false
            return
        }
        val remaining = (ImageAsset.MAX_IMAGES - doc.images.size).coerceAtLeast(1)
        val canCreateLayer = doc.layers.size < DocumentLayer.LIMIT
        if (totalPages == 1) {
            renderPdfPages(uri, startPageZeroBased = 0, count = 1, horizontal = false, createPdfLayer = canCreateLayer)
            return
        }
        loadingImage = false
        EditorDialogs.showPdfImportDialog(
            context = this,
            pageCount = totalPages,
            maxPages = minOf(totalPages, remaining),
            canCreateLayer = canCreateLayer,
            onMenuVisibility = sheet::menuVisible,
        ) { startZero, count, horizontal, createLayer ->
            renderPdfPages(uri, startZero, count, horizontal, createLayer)
        }
    }

    private fun renderPdfPages(
        uri: Uri,
        startPageZeroBased: Int,
        count: Int,
        horizontal: Boolean,
        createPdfLayer: Boolean,
    ) {
        loadingImage = true
        val activity = WeakReference(this)
        PdfPageImport.renderPages(contentResolver, uri, startPageZeroBased, count) { result ->
            val act = activity.get() ?: return@renderPages
            if (act.isDestroyed || act.isFinishing) return@renderPages
            val assets = result.getOrNull()
            if (assets.isNullOrEmpty()) {
                act.loadingImage = false
                act.message(R.string.pdf_load_failed)
            } else {
                act.pendingPdf = PendingPdfImport(assets, horizontal, createPdfLayer)
                act.finishPdfImport()
            }
        }
    }

    private fun finishPdfImport() {
        if (isFinishing || isDestroyed) return
        val request = pendingPdf ?: return
        val editor = attachment ?: return
        val doc = sheet.page.document
        if (doc == null && editor.status != Status.OPEN_FAILED) return
        if (sheet.page.hasPenContact) return
        pendingPdf = null
        loadingImage = false
        if (doc == null || !checkImageDestination(doc, imageLayer)) return
        val firstBounds = sheet.page.imageSelection.placement(request.assets.first()) ?: run {
            message(R.string.image_view_unavailable)
            return
        }
        val arranged = PageLayout.arrange(
            firstBounds = firstBounds,
            pageSizes = request.assets.map { it.width to it.height },
            horizontal = request.horizontal,
        )
        sheet.cancelGesture()
        val beforeRev = doc.revision
        val priorActive = doc.activeLayerId
        var firstId: Long? = null
        var addedCount = 0
        val baseName = getString(R.string.pdf_layer_name)
        edit { d ->
            var targetLayer = imageLayer
            if (request.createPdfLayer && d.layers.size < DocumentLayer.LIMIT) {
                val existingNames = d.layers.map { it.name }.toSet()
                var candidate = baseName
                var suffix = 2
                while (candidate in existingNames) candidate = "$baseName ${suffix++}"
                d.addLayer(candidate)
                val pdfLayerId = d.activeLayerId
                // Place PDF layer directly underneath the prior active drawing layer so ink lands on top.
                val priorIdx = d.layers.indexOfFirst { it.id == priorActive }
                if (priorIdx >= 0) {
                    while (d.layers.indexOfFirst { it.id == pdfLayerId } > priorIdx) {
                        d.moveLayer(pdfLayerId, -1)
                    }
                }
                targetLayer = pdfLayerId
            }
            for (i in arranged.indices) {
                if (!d.canAddImage) break
                val placed = d.addImage(targetLayer, request.assets[i], arranged[i])
                if (firstId == null) firstId = placed.id
                addedCount++
            }
            if (request.createPdfLayer && d.layers.any { it.id == priorActive && it.visible && !it.locked }) {
                d.selectLayer(priorActive)
            }
        }
        if (addedCount > 0) {
            sheet.page.redrawEdit(beforeRev)
            layerPanel?.refresh()
            if (addedCount == 1 && firstId != null && !request.createPdfLayer) {
                setImageMode(true, firstId)
                message(R.string.pdf_imported_single)
            } else {
                showNotice(getString(R.string.pdf_imported_multi, addedCount))
            }
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(event)
        if ((pendingImage != null || pendingPdf != null) && (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_POINTER_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)) {
            finishImageImport()
            finishPdfImport()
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

    private fun promptExportOptions(request: Int, revision: Long?) {
        val editor = attachment ?: return
        if (picker != 0 || app.backups.busy) return
        if (revision == null || editor.status != Status.SAVED || editor.document?.revision != revision) {
            app.backups.report(getString(R.string.export_changed))
            return
        }
        val titleRes = when (request) {
            EXPORT_PNG -> R.string.export_options_png
            EXPORT_SVG -> R.string.export_options_svg
            else -> R.string.export_options_pdf
        }
        EditorDialogs.showExportOptionsDialog(
            context = this,
            title = getString(titleRes),
            allowTransparency = request == EXPORT_PNG || request == EXPORT_SVG,
            hasPaperGrid = sheet.page.paperGrid != PaperGrid.NONE,
            defaultEntireCanvas = request == EXPORT_SVG,
            onMenuVisibility = sheet::menuVisible,
        ) { choices ->
            pick(request, revision, choices)
        }
    }

    @Suppress("DEPRECATION") // Framework-only Activity, no Activity Result library in this APK.
    private fun pick(request: Int, revision: Long? = null, exportChoices: EditorDialogs.ExportChoices? = null) {
        val editor = attachment ?: return
        if (picker != 0 || app.backups.busy) return
        val sketch = namedSketch
        val intent = when (request) {
            EXPORT, EXPORT_PNG, EXPORT_SVG, EXPORT_PDF, EXPORT_FRAMES_PDF -> {
                if (revision == null || editor.status != Status.SAVED || editor.document?.revision != revision) {
                    app.backups.report(getString(R.string.export_changed)); return
                }
                val needsViewRegion = request == EXPORT_PNG || request == EXPORT_PDF ||
                    (request == EXPORT_SVG && exportChoices?.entireCanvas == false)
                val region = if (needsViewRegion) {
                    if (sketch == null) return
                    sheet.page.captureView() ?: run {
                        app.backups.report(getString(R.string.png_region_unavailable)); return
                    }
                } else null
                selectedExport = SavedExport(
                    revision = revision,
                    sketchId = sketch?.id?.toString(),
                    region = region,
                    entireCanvas = exportChoices?.entireCanvas ?: (request == EXPORT_SVG),
                    transparentBackground = exportChoices?.transparentBackground ?: false,
                    includePaperGrid = exportChoices?.includePaperGrid ?: false,
                )
                when (request) {
                    EXPORT_PNG -> DocumentBackups.createPngPicker(revision)
                    EXPORT_SVG -> DocumentBackups.createSvgPicker(revision)
                    EXPORT_PDF, EXPORT_FRAMES_PDF -> DocumentBackups.createPdfPicker(revision)
                    else -> DocumentBackups.createPicker(revision)
                }
            }
            INSERT_IMAGE -> {
                val doc = sheet.page.document ?: return
                if (loadingImage || !checkImageDestination(doc, doc.activeLayerId)) return
                imageLayer = doc.activeLayerId
                Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
            }
            INSERT_PDF -> {
                val doc = sheet.page.document ?: return
                if (loadingImage || !checkImageDestination(doc, doc.activeLayerId)) return
                imageLayer = doc.activeLayerId
                Intent(Intent.ACTION_OPEN_DOCUMENT).setType("application/pdf").addCategory(Intent.CATEGORY_OPENABLE)
            }
            INSERT_REFERENCE_IMAGE -> {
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
            outState.putBoolean("exportEntireCanvas", selection.entireCanvas)
            outState.putBoolean("exportTransparent", selection.transparentBackground)
            outState.putBoolean("exportIncludeGrid", selection.includePaperGrid)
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
        if (requestCode == INSERT_REFERENCE_IMAGE) {
            if (resultCode == RESULT_OK && uri != null) {
                val pin = referencePin ?: ReferenceImagePin(sheetHost) { referencePin = null }.also { referencePin = it }
                pin.loadFromUri(contentResolver, uri) { showNotice(R.string.reference_pin_failed) }
            } else if (resultCode != RESULT_CANCELED) {
                message(R.string.picker_failed)
            }
            return
        }
        if (requestCode == INSERT_PDF) {
            if (resultCode == RESULT_OK && uri != null) {
                loadingImage = true
                val activity = WeakReference(this)
                PdfPageImport.inspectPageCount(contentResolver, uri) { result ->
                    activity.get()?.receivePdfCount(uri, result)
                }
            } else if (resultCode != RESULT_CANCELED) message(R.string.picker_failed)
            return
        }
        val sketch = namedSketch
        when {
            resultCode == RESULT_CANCELED -> app.backups.report(getString(R.string.picker_canceled))
            resultCode != RESULT_OK || uri == null -> app.backups.report(getString(R.string.picker_failed))
            requestCode == EXPORT_PNG && selection != null && sketch != null &&
                selection.sketchId == sketch.id.toString() ->
                app.backups.exportView(
                    entry = sketch,
                    revision = selection.revision,
                    region = selection.region,
                    uri = uri,
                    entireCanvas = selection.entireCanvas,
                    transparentBackground = selection.transparentBackground,
                    paperGrid = if (selection.includePaperGrid) sheet.page.paperGrid else PaperGrid.NONE,
                )
            requestCode == EXPORT_SVG && selection != null && sketch != null &&
                selection.sketchId == sketch.id.toString() -> {
                val customBounds = if (!selection.entireCanvas && selection.region != null) {
                    val r = selection.region
                    val cam = org.sketchfield.core.canvas.Viewport(r.left, r.top, r.scale, r.angle)
                    val b = cam.worldBounds(0.0, 0.0, r.width.toDouble(), r.height.toDouble())
                    org.sketchfield.core.ink.InkBounds.of(b.left, b.top, b.right, b.bottom)
                } else null
                app.backups.exportSvg(
                    entry = sketch,
                    revision = selection.revision,
                    uri = uri,
                    transparentBackground = selection.transparentBackground,
                    paperGrid = if (selection.includePaperGrid) sheet.page.paperGrid else PaperGrid.NONE,
                    customBounds = customBounds,
                )
            }
            requestCode == EXPORT_PDF && selection != null && sketch != null &&
                selection.sketchId == sketch.id.toString() ->
                app.backups.exportViewPdf(
                    entry = sketch,
                    revision = selection.revision,
                    region = selection.region,
                    uri = uri,
                    entireCanvas = selection.entireCanvas,
                    paperGrid = if (selection.includePaperGrid) sheet.page.paperGrid else PaperGrid.NONE,
                )
            requestCode == EXPORT_FRAMES_PDF && selection != null && sketch != null &&
                selection.sketchId == sketch.id.toString() ->
                app.backups.exportFramesPdf(
                    entry = sketch,
                    revision = selection.revision,
                    frames = app.sketchbook.pageFrames(sketch),
                    uri = uri,
                    paperGrid = if (selection.includePaperGrid) sheet.page.paperGrid else PaperGrid.NONE,
                )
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
        sheet.page.pageFrames = app.sketchbook.pageFrames(sketch)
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
        updatePageJumpBar()
        toolbar.display(if (document != null && doc == null) Status.OPENING else editor.status)
        if (pendingImage != null && (doc != null || editor.status == Status.OPEN_FAILED)) {
            // Session refresh can run inside attach or edit. Finish on the next owner turn.
            findViewById<View>(R.id.sheet).post { finishImageImport(); finishPdfImport() }
        }
        if (doc != null && !sharedImportConsumed) {
            val sharedUriStr = intent?.getStringExtra(NamedEditorActivity.EXTRA_SHARED_URI)
            val sharedMime = intent?.getStringExtra(NamedEditorActivity.EXTRA_SHARED_MIME)
            if (sharedUriStr != null && sharedMime != null) {
                sharedImportConsumed = true
                val uri = Uri.parse(sharedUriStr)
                if (sharedMime == "application/pdf") {
                    imageLayer = doc.activeLayerId
                    loadingImage = true
                    val activity = WeakReference(this)
                    PdfPageImport.inspectPageCount(contentResolver, uri) { result ->
                        activity.get()?.receivePdfCount(uri, result)
                    }
                } else if (sharedMime.startsWith("image/")) {
                    loadImage(uri, doc.activeLayerId, R.string.image_load_failed)
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (namedSketch == null || activeMenu != null || layerPopup != null ||
            (::inkPopover.isInitialized && inkPopover.isOpen) ||
            (::viewPopover.isInitialized && viewPopover.isOpen)) {
            return super.onKeyDown(keyCode, event)
        }
        val ctrl = event.isCtrlPressed || event.isMetaPressed
        val page = sheet.page
        if (ctrl && keyCode == KeyEvent.KEYCODE_Z) {
            if (event.isShiftPressed) history(StrokeDocument::redo) else history(StrokeDocument::undo)
            return true
        }
        if (ctrl && keyCode == KeyEvent.KEYCODE_Y) {
            history(StrokeDocument::redo)
            return true
        }
        if (!ctrl && !event.isAltPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_1 -> { brushes[InkStyle.FINELINER]?.performClick(); return true }
                KeyEvent.KEYCODE_2 -> { brushes[InkStyle.PEN]?.performClick(); return true }
                KeyEvent.KEYCODE_3 -> { brushes[InkStyle.PENCIL]?.performClick(); return true }
                KeyEvent.KEYCODE_4 -> { brushes[InkStyle.BRUSH]?.performClick(); return true }
                KeyEvent.KEYCODE_5 -> { brushes[InkStyle.HIGHLIGHTER]?.performClick(); return true }
                KeyEvent.KEYCODE_E -> { inkEraser.performClick(); return true }
                KeyEvent.KEYCODE_L -> { toolLasso.performClick(); return true }
                KeyEvent.KEYCODE_S -> { toolLine.performClick(); return true }
                KeyEvent.KEYCODE_T -> { toolText.performClick(); return true }
                KeyEvent.KEYCODE_R -> {
                    val show = !page.ruler.visible
                    if (show) {
                        val v = findViewById<View>(R.id.sheet)
                        page.ruler.centerIn(v.width, v.height)
                    }
                    page.ruler.visible = show
                    page.redraw()
                    sheet.inkSettingsChanged()
                    updatePageJumpBar()
                    return true
                }
                KeyEvent.KEYCODE_F -> { setFocusMode(!focusMode); return true }
                KeyEvent.KEYCODE_0 -> { sheet.overview(); return true }
                KeyEvent.KEYCODE_ESCAPE -> {
                    when {
                        page.strokeSelection.hasSelection -> page.strokeSelection.clearSelection()
                        page.ruler.visible -> {
                            page.ruler.visible = false
                            page.redraw()
                            sheet.inkSettingsChanged()
                            updatePageJumpBar()
                        }
                        page.symmetry.active -> {
                            page.symmetry.mode = SymmetryGuide.Mode.OFF
                            page.redraw()
                            sheet.inkSettingsChanged()
                        }
                        focusMode -> setFocusMode(false)
                        else -> return super.onKeyDown(keyCode, event)
                    }
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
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

    override fun onDestroy() {
        referencePin?.dismiss()
        referencePin = null
        super.onDestroy()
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
        const val FOCUS_MODE = "focusMode"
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
        const val INSERT_PDF = 17
        const val EXPORT_FRAMES_PDF = 18
        const val INSERT_REFERENCE_IMAGE = 19
    }
}

/** Not exported. Back returns to the original; no callback or intent data selects a file. */
class RecoveredActivity : EditorActivity() {
    override val slot = Sheet.RECOVERED
}
