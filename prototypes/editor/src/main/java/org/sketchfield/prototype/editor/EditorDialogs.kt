package org.sketchfield.prototype.editor

import android.app.Dialog
import android.content.Context
import android.text.InputFilter
import android.view.Gravity
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.sketchfield.core.canvas.PageFrame
import org.sketchfield.core.canvas.PageFramePreset
import org.sketchfield.core.canvas.ViewBookmark
import org.sketchfield.core.canvas.ViewBookmarks
import org.sketchfield.core.document.DocumentLayer
import org.sketchfield.core.document.DocumentText
import org.sketchfield.core.geometry.AlignOp
import kotlin.math.abs

/** E Ink modal dialogs launched from the editor (rename, bookmarks, move layer, text labels). */
internal object EditorDialogs {

    fun showRenameActive(
        context: Context,
        currentTitle: String,
        onMenuVisibility: (Boolean) -> Unit,
        onSubmit: (String, dismiss: () -> Unit) -> Unit,
    ) {
        val input = EInkDialogs.styleInput(context, EditText(context)).apply {
            hint = context.getText(R.string.sketchbook_name)
            setSingleLine(true)
            setText(currentTitle)
            setSelection(length())
            filters = arrayOf(InputFilter.LengthFilter(Sketchbook.TITLE_LIMIT))
        }
        onMenuVisibility(true)
        var dialogRef: Dialog? = null
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.sketchbook_rename_title),
            contentView = input,
            positiveText = context.getString(R.string.sketchbook_rename),
            dismissOnPositive = false,
            onPositive = {
                val valid = Sketchbook.validTitle(input.text.toString())
                if (valid == null) {
                    input.error = context.getString(R.string.sketchbook_name_required)
                } else if (valid == currentTitle) {
                    dialogRef?.dismiss()
                } else {
                    onSubmit(valid) { dialogRef?.dismiss() }
                }
            },
            negativeText = context.getString(android.R.string.cancel),
        )
        dialogRef = dialog
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.setOnDismissListener { onMenuVisibility(false) }
        input.requestFocus()
        input.selectAll()
    }

    fun showSaveBookmark(
        context: Context,
        defaultName: String,
        onMenuVisibility: (Boolean) -> Unit,
        onSave: (String) -> Unit,
    ) {
        val input = EInkDialogs.styleInput(context, EditText(context)).apply {
            hint = context.getString(R.string.save_view_hint)
            setSingleLine(true)
            setText(defaultName)
            selectAll()
        }
        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.save_view_title),
            contentView = input,
            positiveText = context.getString(R.string.save_view_action),
            onPositive = {
                val name = ViewBookmarks.validName(input.text.toString()) ?: return@show
                onSave(name)
            },
            negativeText = context.getString(android.R.string.cancel),
        )
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    fun showMoveSelectionToLayer(
        context: Context,
        targets: List<DocumentLayer>,
        onMenuVisibility: (Boolean) -> Unit,
        onSelect: (DocumentLayer) -> Unit,
    ) {
        onMenuVisibility(true)
        val dialog = EInkDialogs.showChoices(
            context = context,
            title = context.getString(R.string.selection_move_layer),
            items = targets.map { it.name },
            onSelected = { which -> onSelect(targets[which]) },
        )
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    fun showDeleteBookmark(
        context: Context,
        bookmarks: List<ViewBookmark>,
        onMenuVisibility: (Boolean) -> Unit,
        onDeleteIndex: (Int) -> Unit,
    ) {
        if (bookmarks.isEmpty()) return
        onMenuVisibility(true)
        val dialog = EInkDialogs.showChoices(
            context = context,
            title = context.getString(R.string.delete_saved_view),
            items = bookmarks.map { it.name },
            onSelected = onDeleteIndex,
        )
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    fun showTextLabel(
        context: Context,
        existing: DocumentText?,
        initialFontSize: Float,
        onMenuVisibility: (Boolean) -> Unit,
        onCommit: (text: String, fontSize: Float) -> Unit,
        onDelete: (() -> Unit)? = null,
    ) {
        val input = EInkDialogs.styleInput(context, EditText(context), multiline = true).apply {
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
        var chosenSize = existing?.fontSize ?: initialFontSize
        val pills = ArrayList<TextView>(sizes.size)
        val sizeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, context.dp(14), 0, 0)
        }
        fun refreshPills() {
            for (i in sizes.indices) {
                val active = abs(chosenSize - sizes[i].first) < 3f
                pills[i].isSelected = active
                pills[i].isActivated = active
            }
        }
        for ((sizeVal, labelRes) in sizes) {
            val pill = TextView(context).apply {
                setText(labelRes)
                setBackgroundResource(R.drawable.editor_pill_background)
                setTextColor(context.getColor(R.color.editor_ink))
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                setOnClickListener {
                    chosenSize = sizeVal
                    refreshPills()
                }
            }
            pills.add(pill)
            sizeRow.addView(pill, LinearLayout.LayoutParams(0, context.dp(38), 1f).apply {
                if (pills.size < sizes.size) marginEnd = context.dp(8)
            })
        }
        refreshPills()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(sizeRow, LinearLayout.LayoutParams(-1, -2))
        }
        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(if (existing == null) R.string.text_dialog_add else R.string.text_dialog_edit),
            contentView = container,
            positiveText = context.getString(if (existing == null) R.string.text_dialog_add_action else R.string.text_dialog_save),
            onPositive = {
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) onCommit(text, chosenSize)
            },
            negativeText = context.getString(android.R.string.cancel),
            neutralText = if (existing != null) context.getString(R.string.text_dialog_delete) else null,
            onNeutral = onDelete,
        )
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.setOnDismissListener { onMenuVisibility(false) }
        input.requestFocus()
    }

    fun showPdfImportDialog(
        context: Context,
        pageCount: Int,
        maxPages: Int,
        canCreateLayer: Boolean,
        onMenuVisibility: (Boolean) -> Unit,
        onConfirm: (startPageZeroBased: Int, count: Int, horizontal: Boolean, createPdfLayer: Boolean) -> Unit,
    ) {
        var startPage = 1
        var count = minOf(1, maxPages, pageCount).coerceAtLeast(1)
        var horizontal = false
        var createLayer = canCreateLayer

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun stepperRow(labelRes: Int, initial: String, onDelta: (Int) -> String): TextView {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, context.dp(6), 0, context.dp(6))
            }
            val label = TextView(context).apply {
                setText(labelRes)
                setTextColor(context.getColor(R.color.editor_ink))
                textSize = 14f
            }
            val valueView = TextView(context).apply {
                text = initial
                setTextColor(context.getColor(R.color.editor_ink))
                textSize = 15f
                gravity = Gravity.CENTER
                minWidth = context.dp(48)
            }
            fun stepBtn(symbol: String, delta: Int) = TextView(context).apply {
                text = symbol
                setBackgroundResource(R.drawable.editor_pill_background)
                setTextColor(context.getColor(R.color.editor_ink))
                textSize = 16f
                gravity = Gravity.CENTER
                setOnClickListener { valueView.text = onDelta(delta) }
            }
            row.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(stepBtn("−", -1), LinearLayout.LayoutParams(context.dp(40), context.dp(36)))
            row.addView(valueView, LinearLayout.LayoutParams(context.dp(54), -2))
            row.addView(stepBtn("+", 1), LinearLayout.LayoutParams(context.dp(40), context.dp(36)))
            container.addView(row, LinearLayout.LayoutParams(-1, -2))
            return valueView
        }

        lateinit var countView: TextView
        stepperRow(R.string.pdf_start_page, startPage.toString()) { delta ->
            startPage = (startPage + delta).coerceIn(1, pageCount)
            val maxFromStart = minOf(maxPages, pageCount - startPage + 1).coerceAtLeast(1)
            if (count > maxFromStart) {
                count = maxFromStart
                countView.text = count.toString()
            }
            startPage.toString()
        }
        countView = stepperRow(R.string.pdf_page_count, count.toString()) { delta ->
            val maxFromStart = minOf(maxPages, pageCount - startPage + 1).coerceAtLeast(1)
            count = (count + delta).coerceIn(1, maxFromStart)
            count.toString()
        }

        val layoutLabel = TextView(context).apply {
            setText(R.string.pdf_layout_label)
            setTextColor(context.getColor(R.color.editor_disabled))
            textSize = 12f
            setPadding(0, context.dp(10), 0, context.dp(6))
        }
        container.addView(layoutLabel, LinearLayout.LayoutParams(-1, -2))

        val verticalBtn = TextView(context)
        val horizontalBtn = TextView(context)
        fun refreshLayoutPills() {
            verticalBtn.isSelected = !horizontal
            verticalBtn.isActivated = !horizontal
            horizontalBtn.isSelected = horizontal
            horizontalBtn.isActivated = horizontal
        }
        fun styleLayoutBtn(btn: TextView, labelRes: Int, isHoriz: Boolean) = btn.apply {
            setText(labelRes)
            setBackgroundResource(R.drawable.editor_pill_background)
            setTextColor(context.getColor(R.color.editor_ink))
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
            setOnClickListener {
                horizontal = isHoriz
                refreshLayoutPills()
            }
        }
        styleLayoutBtn(verticalBtn, R.string.pdf_layout_vertical, false)
        styleLayoutBtn(horizontalBtn, R.string.pdf_layout_horizontal, true)
        refreshLayoutPills()
        val layoutRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(verticalBtn, LinearLayout.LayoutParams(0, context.dp(38), 1f).apply { marginEnd = context.dp(8) })
            addView(horizontalBtn, LinearLayout.LayoutParams(0, context.dp(38), 1f))
        }
        container.addView(layoutRow, LinearLayout.LayoutParams(-1, -2))

        if (canCreateLayer) {
            val layerBox = android.widget.CheckBox(context).apply {
                setText(R.string.pdf_new_layer)
                setTextColor(context.getColor(R.color.editor_ink))
                textSize = 14f
                isChecked = createLayer
                setPadding(context.dp(4), context.dp(12), 0, 0)
                setOnCheckedChangeListener { _, checked -> createLayer = checked }
            }
            container.addView(layerBox, LinearLayout.LayoutParams(-1, -2))
        }

        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.pdf_dialog_title, pageCount),
            contentView = container,
            positiveText = context.getString(R.string.pdf_import_action),
            onPositive = { onConfirm(startPage - 1, count, horizontal, createLayer) },
            negativeText = context.getString(android.R.string.cancel),
        )
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    fun showPageFramesDialog(
        context: Context,
        frames: List<PageFrame>,
        canAdd: Boolean,
        canExportPdf: Boolean,
        onMenuVisibility: (Boolean) -> Unit,
        onAddPreset: (PageFramePreset) -> Unit,
        onJumpTo: (PageFrame) -> Unit,
        onMove: (index: Int, delta: Int) -> Unit,
        onDelete: (index: Int) -> Unit,
        onExportFramesPdf: () -> Unit,
    ) {
        val ink = context.getColor(R.color.editor_ink)
        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var dlgRef: android.app.Dialog? = null

        val addLabel = TextView(context).apply {
            setText(R.string.page_frames_add_heading)
            setTextColor(ink)
            textSize = 13f
            setPadding(0, 0, 0, context.dp(6))
        }
        container.addView(addLabel)

        val presets = PageFramePreset.entries
        for (chunk in presets.chunked(3)) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            chunk.forEachIndexed { idx, preset ->
                val pill = TextView(context).apply {
                    text = preset.label
                    setBackgroundResource(R.drawable.editor_pill_background)
                    setTextColor(ink)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    isEnabled = canAdd
                    alpha = if (canAdd) 1f else 0.45f
                    setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
                    setOnClickListener {
                        dlgRef?.dismiss()
                        onAddPreset(preset)
                    }
                }
                row.addView(pill, LinearLayout.LayoutParams(0, context.dp(38), 1f).apply {
                    if (idx < chunk.lastIndex) marginEnd = context.dp(6)
                })
            }
            container.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(6) })
        }

        if (frames.isEmpty()) {
            val empty = TextView(context).apply {
                setText(R.string.page_frames_empty)
                setTextColor(context.getColor(R.color.editor_disabled))
                textSize = 13f
                setPadding(0, context.dp(8), 0, context.dp(4))
            }
            container.addView(empty)
        } else {
            val scroll = android.widget.ScrollView(context)
            val listBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            frames.forEachIndexed { idx, frame ->
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, context.dp(4), 0, context.dp(4))
                }
                val titleView = TextView(context).apply {
                    text = "${idx + 1}. ${frame.title}"
                    setTextColor(ink)
                    textSize = 14f
                    setPadding(context.dp(4), context.dp(6), context.dp(8), context.dp(6))
                    setOnClickListener {
                        dlgRef?.dismiss()
                        onJumpTo(frame)
                    }
                }
                fun miniBtn(label: String, enabled: Boolean, action: () -> Unit) = TextView(context).apply {
                    text = label
                    setBackgroundResource(R.drawable.editor_pill_background)
                    setTextColor(ink)
                    textSize = 13f
                    gravity = Gravity.CENTER
                    isEnabled = enabled
                    alpha = if (enabled) 1f else 0.35f
                    setOnClickListener {
                        dlgRef?.dismiss()
                        action()
                    }
                }
                row.addView(titleView, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(miniBtn("↑", idx > 0) { onMove(idx, -1) },
                    LinearLayout.LayoutParams(context.dp(36), context.dp(34)).apply { marginEnd = context.dp(4) })
                row.addView(miniBtn("↓", idx < frames.lastIndex) { onMove(idx, 1) },
                    LinearLayout.LayoutParams(context.dp(36), context.dp(34)).apply { marginEnd = context.dp(4) })
                row.addView(miniBtn("×", true) { onDelete(idx) },
                    LinearLayout.LayoutParams(context.dp(36), context.dp(34)))
                listBox.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
            scroll.addView(listBox)
            container.addView(scroll, LinearLayout.LayoutParams(-1, minOf(context.dp(240), context.dp(48 * frames.size))))
        }

        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.page_frames_title),
            contentView = container,
            positiveText = if (frames.isNotEmpty() && canExportPdf) context.getString(R.string.export_frames_pdf, frames.size) else null,
            onPositive = if (frames.isNotEmpty() && canExportPdf) onExportFramesPdf else null,
            negativeText = context.getString(android.R.string.ok),
        )
        dlgRef = dialog
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    fun showEraserDialog(
        context: Context,
        isPartial: Boolean,
        radiusDp: Float,
        onMenuVisibility: (Boolean) -> Unit,
        onApply: (partial: Boolean, radiusDp: Float) -> Unit,
    ) {
        val ink = context.getColor(R.color.editor_ink)
        var chosenPartial = isPartial
        var chosenRadius = radiusDp.coerceIn(6f, 40f)

        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val wholeBtn = TextView(context)
        val partialBtn = TextView(context)
        fun refreshModes() {
            wholeBtn.isSelected = !chosenPartial; wholeBtn.isActivated = !chosenPartial
            partialBtn.isSelected = chosenPartial; partialBtn.isActivated = chosenPartial
        }
        fun styleBtn(btn: TextView, labelRes: Int, partial: Boolean) = btn.apply {
            setText(labelRes)
            setBackgroundResource(R.drawable.editor_pill_background)
            setTextColor(ink)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
            setOnClickListener {
                chosenPartial = partial
                refreshModes()
                onApply(chosenPartial, chosenRadius)
            }
        }
        styleBtn(wholeBtn, R.string.sketchbook_eraser, false)
        styleBtn(partialBtn, R.string.sketchbook_partial_erase, true)
        refreshModes()
        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(wholeBtn, LinearLayout.LayoutParams(0, context.dp(40), 1f).apply { marginEnd = context.dp(8) })
            addView(partialBtn, LinearLayout.LayoutParams(0, context.dp(40), 1f))
        }
        container.addView(modeRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(14) })

        val sizeLabel = TextView(context).apply {
            text = context.getString(R.string.eraser_size_label, chosenRadius.toInt())
            setTextColor(ink)
            textSize = 13f
        }
        container.addView(sizeLabel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(6) })

        val previewDot = android.view.View(context).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(android.graphics.Color.WHITE)
                setStroke(context.dp(2), ink)
            }
        }
        val previewBox = android.widget.FrameLayout(context).apply {
            val d = (chosenRadius * 2f).toInt()
            addView(previewDot, android.widget.FrameLayout.LayoutParams(context.dp(d), context.dp(d), Gravity.CENTER))
        }
        val slider = android.widget.SeekBar(context).apply {
            max = 34 // 6..40 dp
            progress = (chosenRadius.toInt() - 6).coerceIn(0, 34)
            progressDrawable = context.getDrawable(R.drawable.eink_slider_track)
            thumb = context.getDrawable(R.drawable.eink_slider_thumb)
            splitTrack = false
            thumbOffset = context.dp(10)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar, progress: Int, fromUser: Boolean) {
                    chosenRadius = (progress + 6).toFloat()
                    sizeLabel.text = context.getString(R.string.eraser_size_label, chosenRadius.toInt())
                    val diam = context.dp((chosenRadius * 2f).toInt().coerceAtMost(52))
                    previewDot.layoutParams = android.widget.FrameLayout.LayoutParams(diam, diam, Gravity.CENTER)
                    if (fromUser) onApply(chosenPartial, chosenRadius)
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar) = Unit
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar) = Unit
            })
        }
        val sliderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(slider, LinearLayout.LayoutParams(0, context.dp(48), 1f))
            addView(previewBox, LinearLayout.LayoutParams(context.dp(56), context.dp(56)).apply { marginStart = context.dp(8) })
        }
        container.addView(sliderRow, LinearLayout.LayoutParams(-1, -2))

        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.eraser_dialog_title),
            contentView = container,
            positiveText = context.getString(android.R.string.ok),
            onPositive = { onApply(chosenPartial, chosenRadius) },
        )
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    fun showAlignDistributeDialog(
        context: Context,
        unitCount: Int,
        onMenuVisibility: (Boolean) -> Unit,
        onPick: (AlignOp) -> Unit,
    ) {
        val ink = context.getColor(R.color.editor_ink)
        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var dlgRef: android.app.Dialog? = null
        val rows = listOf(
            listOf(AlignOp.LEFT to R.string.align_left, AlignOp.CENTER_X to R.string.align_center_h, AlignOp.RIGHT to R.string.align_right),
            listOf(AlignOp.TOP to R.string.align_top, AlignOp.CENTER_Y to R.string.align_center_v, AlignOp.BOTTOM to R.string.align_bottom),
            listOf(AlignOp.DISTRIBUTE_H to R.string.distribute_h, AlignOp.DISTRIBUTE_V to R.string.distribute_v),
        )
        for (items in rows) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            items.forEachIndexed { idx, (op, labelRes) ->
                val enabled = if (op == AlignOp.DISTRIBUTE_H || op == AlignOp.DISTRIBUTE_V) unitCount >= 3 else unitCount >= 2
                val pill = TextView(context).apply {
                    setText(labelRes)
                    setBackgroundResource(R.drawable.editor_pill_background)
                    setTextColor(ink)
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    isEnabled = enabled
                    alpha = if (enabled) 1f else 0.38f
                    setPadding(context.dp(6), context.dp(8), context.dp(6), context.dp(8))
                    setOnClickListener {
                        dlgRef?.dismiss()
                        onPick(op)
                    }
                }
                row.addView(pill, LinearLayout.LayoutParams(0, context.dp(42), 1f).apply {
                    if (idx < items.lastIndex) marginEnd = context.dp(6)
                })
            }
            container.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(8) })
        }
        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.align_dialog_title),
            contentView = container,
            negativeText = context.getString(android.R.string.cancel),
        )
        dlgRef = dialog
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    data class ExportChoices(
        val entireCanvas: Boolean,
        val transparentBackground: Boolean,
        val includePaperGrid: Boolean,
    )

    fun showExportOptionsDialog(
        context: Context,
        title: String,
        allowTransparency: Boolean,
        hasPaperGrid: Boolean,
        defaultEntireCanvas: Boolean,
        onMenuVisibility: (Boolean) -> Unit,
        onConfirm: (ExportChoices) -> Unit,
    ) {
        val ink = context.getColor(R.color.editor_ink)
        val tint = android.content.res.ColorStateList.valueOf(ink)
        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        var entireCanvas = defaultEntireCanvas
        var transparentBg = false
        var includeGrid = false

        val scopeLabel = TextView(context).apply {
            setText(R.string.export_scope_heading)
            textSize = 12f
            setTextColor(context.getColor(R.color.editor_disabled))
            setPadding(0, 0, 0, context.dp(6))
        }
        container.addView(scopeLabel, LinearLayout.LayoutParams(-1, -2))

        val currentViewBtn = TextView(context).apply {
            setText(R.string.export_scope_view)
            setBackgroundResource(R.drawable.editor_pill_background)
            setTextColor(ink)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
        }
        val entireCanvasBtn = TextView(context).apply {
            setText(R.string.export_scope_entire)
            setBackgroundResource(R.drawable.editor_pill_background)
            setTextColor(ink)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
        }
        fun refreshScope() {
            currentViewBtn.isSelected = !entireCanvas
            currentViewBtn.isActivated = !entireCanvas
            entireCanvasBtn.isSelected = entireCanvas
            entireCanvasBtn.isActivated = entireCanvas
        }
        currentViewBtn.setOnClickListener { entireCanvas = false; refreshScope() }
        entireCanvasBtn.setOnClickListener { entireCanvas = true; refreshScope() }
        refreshScope()
        val scopeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(currentViewBtn, LinearLayout.LayoutParams(0, context.dp(40), 1f).apply { marginEnd = context.dp(8) })
            addView(entireCanvasBtn, LinearLayout.LayoutParams(0, context.dp(40), 1f))
        }
        container.addView(scopeRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(10) })

        if (allowTransparency) {
            container.addView(android.widget.CheckBox(context).apply {
                setText(R.string.export_transparent_bg)
                textSize = 14f
                setTextColor(ink)
                buttonTintList = tint
                isChecked = transparentBg
                minHeight = context.dp(42)
                setOnCheckedChangeListener { _, checked -> transparentBg = checked }
            }, LinearLayout.LayoutParams(-1, -2))
        }
        if (hasPaperGrid) {
            container.addView(android.widget.CheckBox(context).apply {
                setText(R.string.export_include_grid)
                textSize = 14f
                setTextColor(ink)
                buttonTintList = tint
                isChecked = includeGrid
                minHeight = context.dp(42)
                setOnCheckedChangeListener { _, checked -> includeGrid = checked }
            }, LinearLayout.LayoutParams(-1, -2))
        }

        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = title,
            contentView = container,
            positiveText = context.getString(R.string.export_continue),
            onPositive = { onConfirm(ExportChoices(entireCanvas, transparentBg, includeGrid)) },
            negativeText = context.getString(android.R.string.cancel),
        )
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    fun showFindTextDialog(
        context: Context,
        texts: List<DocumentText>,
        onMenuVisibility: (Boolean) -> Unit,
        onJumpTo: (DocumentText) -> Unit,
    ) {
        val ink = context.getColor(R.color.editor_ink)
        val muted = context.getColor(R.color.editor_disabled)
        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var dlgRef: android.app.Dialog? = null

        val queryInput = EditText(context).apply {
            hint = context.getString(R.string.find_text_hint)
            setTextColor(ink)
            setHintTextColor(muted)
            textSize = 15f
            isSingleLine = true
            setBackgroundResource(R.drawable.eink_input_background)
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }
        container.addView(queryInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(10) })

        val resultsList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = android.widget.ScrollView(context).apply {
            addView(resultsList, android.view.ViewGroup.LayoutParams(-1, -2))
        }
        container.addView(scroll, LinearLayout.LayoutParams(-1, context.dp(240)))

        fun renderMatches(q: String) {
            resultsList.removeAllViews()
            val needle = q.trim()
            val matches = if (needle.isEmpty()) texts else texts.filter { it.text.contains(needle, ignoreCase = true) }
            if (matches.isEmpty()) {
                resultsList.addView(TextView(context).apply {
                    setText(R.string.find_text_no_matches)
                    textSize = 13.5f
                    setTextColor(muted)
                    setPadding(context.dp(4), context.dp(12), context.dp(4), context.dp(12))
                })
                return
            }
            for (item in matches) {
                val preview = item.text.replace('\n', ' ').trim().take(60)
                val row = TextView(context).apply {
                    text = preview
                    textSize = 14f
                    setTextColor(ink)
                    setBackgroundResource(R.drawable.editor_action_background)
                    setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
                    setOnClickListener {
                        dlgRef?.dismiss()
                        onJumpTo(item)
                    }
                }
                resultsList.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(4) })
            }
        }
        renderMatches("")
        queryInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = renderMatches(s?.toString().orEmpty())
        })

        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.find_text_title),
            contentView = container,
            negativeText = context.getString(android.R.string.cancel),
        )
        dlgRef = dialog
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }

    fun showSketchInfoDialog(
        context: Context,
        title: String,
        doc: org.sketchfield.core.document.StrokeDocument,
        pageFrameCount: Int,
        paperGridLabel: CharSequence,
        onMenuVisibility: (Boolean) -> Unit,
    ) {
        val ink = context.getColor(R.color.editor_ink)
        val muted = context.getColor(R.color.editor_disabled)
        var totalSamples = 0L
        for (i in 0 until doc.strokeCount) totalSamples += doc[i].sampleCount
        val rows = listOf(
            context.getString(R.string.info_title) to title,
            context.getString(R.string.info_revision) to "r${doc.revision}",
            context.getString(R.string.info_strokes) to "${doc.strokeCount} ($totalSamples pts)",
            context.getString(R.string.info_layers) to doc.layers.size.toString(),
            context.getString(R.string.info_images) to doc.images.size.toString(),
            context.getString(R.string.info_texts) to doc.textCount.toString(),
            context.getString(R.string.info_frames) to pageFrameCount.toString(),
            context.getString(R.string.info_grid) to paperGridLabel.toString(),
        )
        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for ((k, v) in rows) {
            val line = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, context.dp(5), 0, context.dp(5))
                addView(TextView(context).apply {
                    text = k
                    textSize = 13.5f
                    setTextColor(muted)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(TextView(context).apply {
                    text = v
                    textSize = 13.5f
                    setTextColor(ink)
                    paint.isFakeBoldText = true
                }, LinearLayout.LayoutParams(-2, -2))
            }
            container.addView(line, LinearLayout.LayoutParams(-1, -2))
        }
        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.sketch_info_title),
            contentView = container,
            positiveText = context.getString(android.R.string.ok),
        )
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }
}
