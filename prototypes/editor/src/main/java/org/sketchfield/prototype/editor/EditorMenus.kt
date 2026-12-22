package org.sketchfield.prototype.editor

import android.content.Context
import org.sketchfield.core.canvas.PageFrame
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.ViewBookmark
import org.sketchfield.core.document.DocumentLayer
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.geometry.AlignDistribute

/** Builds the editor overflow (⋮) and drawing-tool E Ink dropdown menus. */
internal object EditorMenus {

    data class OverflowParams(
        val sketch: Sketchbook.Entry?,
        val doc: StrokeDocument?,
        val isTrial: Boolean,
        val isOriginalSlot: Boolean,
        val overviewEnabled: Boolean,
        val railOnRight: Boolean,
        val imagePickerReady: Boolean,
        val savedRevision: Long?,
        val transfersReady: Boolean,
        val transferNotice: String?,
        val bookmarks: List<ViewBookmark>,
        val pageFrames: List<PageFrame>,
        val referencePinVisible: Boolean,
        val page: EditorPage,
    )

    interface OverflowCallbacks {
        fun onRedo()
        fun onOverview()
        fun onFindText()
        fun onSketchInfo()
        fun onOpenSettings()
        fun onOpenGesturesGuide()
        fun onSaveBookmark()
        fun onRestoreBookmark(bookmark: ViewBookmark)
        fun onDeleteBookmark()
        fun onSelectPaperGrid(grid: PaperGrid)
        fun onToggleRailSide()
        fun onPasteImage()
        fun onInsertImage()
        fun onInsertPdf()
        fun onOpenStamps()
        fun onToggleReferencePin()
        fun onManagePageFrames()
        fun onToggleImageEdit(enable: Boolean)
        fun onToggleDimImagesForTracing()
        fun onDeleteSelectedImage(id: Long)
        fun onPasteClipboardStrokes()
        fun onDuplicateSelectedStrokes(ids: Set<Long>)
        fun onSaveSelectionAsStamp(ids: Set<Long>)
        fun onAlignSelectedStrokes(ids: Set<Long>)
        fun onBringSelectionToFront(ids: Set<Long>)
        fun onSendSelectionToBack(ids: Set<Long>)
        fun onRestyleSelectedStrokes(ids: Set<Long>)
        fun onMoveSelectionToLayer(ids: Set<Long>, targets: List<DocumentLayer>)
        fun onDeleteSelectedStrokes(ids: Set<Long>)
        fun onClearStrokeSelection()
        fun onExportSaved(revision: Long?)
        fun onExportPng(revision: Long?)
        fun onExportSvg(revision: Long?)
        fun onExportPdf(revision: Long?)
        fun onExportFramesPdf(revision: Long?)
        fun onRestoreCopy()
        fun onOpenRecoveredCopy()
        fun onBackToOriginal()
        fun onReturnToSketchbook()
    }

    fun buildOverflow(
        context: Context,
        menu: EInkMenu.Builder,
        params: OverflowParams,
        cb: OverflowCallbacks,
    ) = with(menu) {
        val sketch = params.sketch
        val page = params.page
        if (sketch == null) {
            item(R.string.redo, iconRes = R.drawable.ic_redo, enabled = params.doc?.canRedo == true) { cb.onRedo() }
        } else {
            section(R.string.menu_section_canvas)
            item(R.string.overview, iconRes = R.drawable.ic_overview, enabled = params.overviewEnabled) { cb.onOverview() }
            if ((params.doc?.textCount ?: 0) > 0) {
                item(R.string.find_text_menu, iconRes = R.drawable.ic_search) { cb.onFindText() }
            }
            if (params.doc != null) {
                item(R.string.sketch_info_menu, iconRes = R.drawable.ic_template_lined) { cb.onSketchInfo() }
            }
            val saved = params.bookmarks
            subMenu(
                labelRes = R.string.saved_views,
                iconRes = R.drawable.ic_bookmark,
                detail = if (saved.isNotEmpty()) saved.size.toString() else null,
            ) {
                item(R.string.save_current_view, iconRes = R.drawable.ic_add) { cb.onSaveBookmark() }
                if (saved.isNotEmpty()) divider()
                for (bm in saved) {
                    item(bm.name, iconRes = R.drawable.ic_bookmark) { cb.onRestoreBookmark(bm) }
                }
                if (saved.isNotEmpty()) {
                    divider()
                    item(R.string.delete_saved_view, iconRes = R.drawable.ic_trash, destructive = true) {
                        cb.onDeleteBookmark()
                    }
                }
            }
            val activeGrid = page.paperGrid
            subMenu(
                labelRes = R.string.paper_grid,
                iconRes = PaperTemplatePicker.iconRes(activeGrid),
                detail = context.getText(PaperTemplatePicker.descriptionRes(activeGrid, compact = true)),
            ) {
                for (grid in PaperGrid.entries) {
                    item(
                        labelRes = PaperTemplatePicker.descriptionRes(grid, compact = true),
                        iconRes = PaperTemplatePicker.iconRes(grid),
                        checked = page.paperGrid == grid,
                    ) { cb.onSelectPaperGrid(grid) }
                }
            }
            item(
                labelRes = if (params.railOnRight) R.string.editor_rail_to_left else R.string.editor_rail_to_right,
                iconRes = R.drawable.ic_swap_rail,
            ) { cb.onToggleRailSide() }
            item(R.string.settings_menu, iconRes = R.drawable.ic_edit) { cb.onOpenSettings() }
            item(R.string.gestures_guide_menu, iconRes = R.drawable.ic_bookmark) { cb.onOpenGesturesGuide() }
        }
        if (!params.isTrial) {
            val doc = params.doc
            if (doc != null) {
                section(R.string.menu_section_insert)
                actionRow {
                    tile(R.string.image_paste, iconRes = R.drawable.ic_clipboard, enabled = params.imagePickerReady) {
                        cb.onPasteImage()
                    }
                    tile(R.string.image_insert, iconRes = R.drawable.ic_image, enabled = params.imagePickerReady) {
                        cb.onInsertImage()
                    }
                }
                item(R.string.pdf_insert, iconRes = R.drawable.ic_template_lined, enabled = params.imagePickerReady) {
                    cb.onInsertPdf()
                }
                if (sketch != null) {
                    item(R.string.stamps_menu, iconRes = R.drawable.ic_add) { cb.onOpenStamps() }
                    item(
                        labelRes = if (params.referencePinVisible) R.string.reference_pin_close_menu else R.string.reference_pin_menu,
                        iconRes = R.drawable.ic_image,
                        enabled = params.referencePinVisible || params.imagePickerReady,
                    ) { cb.onToggleReferencePin() }
                    item(
                        labelRes = R.string.page_frames_menu,
                        iconRes = R.drawable.ic_template_square,
                        detail = if (params.pageFrames.isNotEmpty()) params.pageFrames.size.toString() else null,
                    ) { cb.onManagePageFrames() }
                }
                val editing = page.imageSelection.enabled
                if (doc.hasImages || editing) {
                    item(if (editing) R.string.image_done else R.string.image_edit, iconRes = R.drawable.ic_image) {
                        cb.onToggleImageEdit(!editing)
                    }
                    if (doc.hasImages) {
                        item(R.string.image_dim_tracing, checked = page.dimImagesForTracing) {
                            cb.onToggleDimImagesForTracing()
                        }
                    }
                }
                val selected = page.imageSelection.selected(doc)
                if (selected != null) {
                    item(R.string.image_delete, iconRes = R.drawable.ic_trash, destructive = true) {
                        cb.onDeleteSelectedImage(selected.id)
                    }
                }
                if (SketchClipboard.hasContent && doc.canEditActive) {
                    item(R.string.selection_paste_menu, iconRes = R.drawable.ic_clipboard) {
                        cb.onPasteClipboardStrokes()
                    }
                }
                if (page.strokeSelection.enabled && page.strokeSelection.hasSelection) {
                    section(R.string.menu_section_selection)
                    val ids = page.strokeSelection.selected.toSet()
                    item(R.string.selection_duplicate, iconRes = R.drawable.ic_add) { cb.onDuplicateSelectedStrokes(ids) }
                    if (sketch != null) {
                        item(R.string.stamps_save_menu, iconRes = R.drawable.ic_bookmark) { cb.onSaveSelectionAsStamp(ids) }
                    }
                    if (AlignDistribute.unitCount(doc, ids) >= 2) {
                        item(R.string.selection_align, iconRes = R.drawable.ic_template_square) {
                            cb.onAlignSelectedStrokes(ids)
                        }
                    }
                    item(R.string.selection_bring_front, iconRes = R.drawable.ic_folder_up) { cb.onBringSelectionToFront(ids) }
                    item(R.string.selection_send_back, iconRes = R.drawable.ic_sort) { cb.onSendSelectionToBack(ids) }
                    item(R.string.selection_restyle, iconRes = R.drawable.ic_edit) { cb.onRestyleSelectedStrokes(ids) }
                    val layerTargets = doc.layers.filter { it.id != doc.activeLayerId && it.visible && !it.locked }
                    if (layerTargets.isNotEmpty()) {
                        item(R.string.selection_move_layer, iconRes = R.drawable.ic_layers) {
                            cb.onMoveSelectionToLayer(ids, layerTargets)
                        }
                    }
                    item(R.string.selection_delete, iconRes = R.drawable.ic_trash, destructive = true) {
                        cb.onDeleteSelectedStrokes(ids)
                    }
                    item(R.string.selection_clear, iconRes = R.drawable.ic_close) { cb.onClearStrokeSelection() }
                }
            }
            val revision = params.savedRevision
            val canExport = params.transfersReady && revision != null
            if (sketch == null) note(R.string.backup_heading) else section(R.string.menu_section_export)
            item(
                label = revision?.let { context.getString(R.string.export_saved, it) }
                    ?: context.getString(R.string.export_disabled),
                iconRes = R.drawable.ic_export,
                enabled = canExport,
            ) { cb.onExportSaved(revision) }
            if (sketch != null) {
                item(R.string.export_view_png, iconRes = R.drawable.ic_image, enabled = canExport) {
                    cb.onExportPng(revision)
                }
                actionRow {
                    tile(
                        labelRes = R.string.export_svg_short,
                        iconRes = R.drawable.ic_export,
                        enabled = canExport,
                        contentDescriptionRes = R.string.export_svg,
                    ) { cb.onExportSvg(revision) }
                    tile(
                        labelRes = R.string.export_pdf_short,
                        iconRes = R.drawable.ic_export,
                        enabled = canExport,
                        contentDescriptionRes = R.string.export_view_pdf,
                    ) { cb.onExportPdf(revision) }
                }
                if (params.pageFrames.isNotEmpty()) {
                    item(
                        label = context.getString(R.string.export_frames_pdf, params.pageFrames.size),
                        iconRes = R.drawable.ic_export,
                        enabled = canExport,
                    ) { cb.onExportFramesPdf(revision) }
                }
            } else {
                if (params.isOriginalSlot) {
                    item(R.string.restore_copy, iconRes = R.drawable.ic_export, enabled = params.transfersReady) {
                        cb.onRestoreCopy()
                    }
                    item(R.string.open_copy, iconRes = R.drawable.ic_folder, enabled = params.transfersReady) {
                        cb.onOpenRecoveredCopy()
                    }
                } else {
                    item(R.string.back_to_original, iconRes = R.drawable.ic_back) { cb.onBackToOriginal() }
                }
            }
            params.transferNotice?.let {
                divider()
                note(it)
            }
        }
        if (sketch != null) {
            divider()
            item(R.string.sketchbook_return, iconRes = R.drawable.ic_back) { cb.onReturnToSketchbook() }
        }
    }

    fun buildNibTools(
        context: Context,
        menu: EInkMenu.Builder,
        page: EditorPage,
        onToolChanged: () -> Unit,
        onStylusButtonChanged: (EditorPage.StylusButtonAction) -> Unit,
    ) {
        for (label in listOf(
            R.string.sketchbook_pen,
            R.string.sketchbook_line,
            R.string.tool_text,
            R.string.sketchbook_lasso,
            R.string.sketchbook_eraser,
            R.string.sketchbook_partial_erase,
        )) {
            val isChecked = when (label) {
                R.string.sketchbook_lasso -> page.strokeSelection.enabled
                R.string.sketchbook_eraser -> page.eraseWithNib
                R.string.sketchbook_line -> page.lineTool
                R.string.tool_text -> page.textTool
                R.string.sketchbook_partial_erase -> page.partialErase
                else -> !page.strokeSelection.enabled && !page.eraseWithNib && !page.lineTool && !page.textTool && !page.partialErase
            }
            menu.item(label, checked = isChecked) {
                page.strokeSelection.setEnabled(label == R.string.sketchbook_lasso)
                page.eraseWithNib = label == R.string.sketchbook_eraser
                page.lineTool = label == R.string.sketchbook_line
                page.textTool = label == R.string.tool_text
                page.partialErase = label == R.string.sketchbook_partial_erase
                onToolChanged()
            }
        }
        menu.divider()
        menu.item(R.string.sketchbook_shape_hold, checked = page.recognizeShapes) {
            page.recognizeShapes = !page.recognizeShapes
            onToolChanged()
        }
        val stylusOptions = listOf(
            EditorPage.StylusButtonAction.ERASER to R.string.editor_stylus_button_eraser,
            EditorPage.StylusButtonAction.PARTIAL_ERASER to R.string.editor_stylus_button_partial,
            EditorPage.StylusButtonAction.LASSO to R.string.editor_stylus_button_lasso,
        )
        val activeStylusLabel = stylusOptions.firstOrNull { it.first == page.stylusButtonAction }?.second
        menu.subMenu(R.string.editor_stylus_button, detail = activeStylusLabel?.let(context::getText)) {
            for ((action, label) in stylusOptions) {
                item(label, checked = page.stylusButtonAction == action) {
                    page.stylusButtonAction = action
                    onStylusButtonChanged(action)
                }
            }
        }
    }
}
