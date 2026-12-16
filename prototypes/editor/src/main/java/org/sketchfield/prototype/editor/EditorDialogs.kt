package org.sketchfield.prototype.editor

import android.app.Dialog
import android.content.Context
import android.text.InputFilter
import android.view.Gravity
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.sketchfield.core.canvas.ViewBookmark
import org.sketchfield.core.canvas.ViewBookmarks
import org.sketchfield.core.document.DocumentLayer
import org.sketchfield.core.document.DocumentText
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
}
