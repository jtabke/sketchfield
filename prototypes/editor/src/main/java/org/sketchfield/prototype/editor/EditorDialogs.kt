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
}
