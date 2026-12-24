package org.sketchfield.prototype.editor

import android.app.Dialog
import android.content.Context
import android.os.Build
import android.text.InputFilter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt
import org.sketchfield.core.document.DocumentLayer
import org.sketchfield.core.document.StrokeDocument

/** Layer list and controls inside the toolbar popover. */
internal class LayerPanel(
    context: Context,
    val document: StrokeDocument,
    private val edit: ((StrokeDocument) -> Unit) -> Unit,
    close: () -> Unit,
) : LinearLayout(context) {
    private val rows: ListView
    private val add: Button
    private val clearActive: Button
    private val opacityLabel: TextView
    private val opacitySlider: SeekBar
    private val adapter = LayerRows()
    private var stack = document.layers
    private var active = document.activeLayerId
    private var syncingOpacity = false
    private var child: Dialog? = null
    private var rowMenu: EInkMenu? = null

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.layer_panel, this)
        rows = findViewById(R.id.layer_rows)
        rows.itemsCanFocus = true
        rows.adapter = adapter
        findViewById<View>(R.id.layer_close).setOnClickListener { close() }
        opacityLabel = findViewById(R.id.layer_opacity_label)
        opacitySlider = findViewById(R.id.layer_opacity_slider)
        clearActive = findViewById(R.id.layer_clear_active)
        clearActive.setOnClickListener {
            val layer = document.activeLayer
            if (!layer.locked) edit { it.clearLayer(layer.id) }
        }
        opacitySlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var dragging = false
            override fun onStartTrackingTouch(view: SeekBar) { dragging = true }
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                if (syncingOpacity) return
                val percent = MIN_OPACITY_PERCENT + progress
                showOpacity(percent)
                if (fromUser && !dragging) commitOpacity(percent)
            }
            override fun onStopTrackingTouch(view: SeekBar) {
                dragging = false
                commitOpacity(MIN_OPACITY_PERCENT + view.progress)
                syncOpacity()
            }
        })
        syncOpacity()
        add = findViewById(R.id.layer_add)
        add.isEnabled = stack.size < DocumentLayer.LIMIT
        add.setOnClickListener {
            val used = stack.mapTo(hashSetOf()) { it.name }
            val suggestion = (1..DocumentLayer.LIMIT + 1).map { context.getString(R.string.layer_default_name, it) }
                .first { it !in used }
            name(R.string.layer_new, suggestion) { value ->
                edit { it.addLayer(value) }
                rows.setSelectionFromTop(0, 0)
            }
        }
        rows.setSelectionFromTop(0, 0)
    }

    fun dismissMenus() {
        rowMenu?.dismiss()
        child?.dismiss()
    }

    fun refresh() {
        if (stack === document.layers && active == document.activeLayerId) return
        stack = document.layers
        active = document.activeLayerId
        adapter.notifyDataSetChanged()
        add.isEnabled = stack.size < DocumentLayer.LIMIT
        syncOpacity()
    }

    private fun syncOpacity() {
        val layer = document.activeLayer
        val percent = (layer.opacity * 100f).roundToInt().coerceIn(MIN_OPACITY_PERCENT, 100)
        showOpacity(percent)
        syncingOpacity = true
        opacitySlider.progress = percent - MIN_OPACITY_PERCENT
        syncingOpacity = false
        opacitySlider.isEnabled = !layer.locked
        opacityLabel.alpha = if (layer.locked) 0.5f else 1f
        clearActive.isEnabled = !layer.locked
    }

    private fun showOpacity(percent: Int) {
        val text = context.getString(R.string.layer_opacity_value, percent)
        opacityLabel.text = text
        if (Build.VERSION.SDK_INT >= 30) {
            opacitySlider.contentDescription = context.getText(R.string.layer_opacity)
            opacitySlider.stateDescription = "$percent%"
        } else {
            opacitySlider.contentDescription = text
        }
    }

    private fun commitOpacity(percent: Int) {
        val layer = document.activeLayer
        if (layer.locked) return
        val target = (percent / 100f).coerceIn(DocumentLayer.MIN_OPACITY, 1f)
        if (layer.opacity != target) edit { it.setLayerOpacity(layer.id, target) }
    }

    private fun trackPrompt(prompt: Dialog) {
        child = prompt
        prompt.setOnDismissListener {
            if (child === prompt) child = null
        }
    }

    private fun name(title: Int, initial: String, accept: (String) -> Unit) {
        val entry = EInkDialogs.styleInput(context, EditText(context)).apply {
            setSingleLine()
            setText(initial)
            setSelectAllOnFocus(true)
            filters = arrayOf(InputFilter.LengthFilter(DocumentLayer.NAME_LIMIT))
        }
        var dialogRef: Dialog? = null
        val prompt = EInkDialogs.show(
            context = context,
            title = context.getString(title),
            contentView = entry,
            positiveText = context.getString(android.R.string.ok),
            dismissOnPositive = false,
            onPositive = {
                val value = DocumentLayer.validName(entry.text.toString())
                if (value == null) entry.error = context.getString(R.string.layer_name_required)
                else {
                    dialogRef?.dismiss()
                    accept(value)
                }
            },
            negativeText = context.getString(android.R.string.cancel),
        )
        dialogRef = prompt
        prompt.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        trackPrompt(prompt)
        entry.requestFocus()
        entry.selectAll()
    }

    private fun actions(anchor: View, layer: DocumentLayer) {
        val index = stack.indexOfFirst { it.id == layer.id }
        if (index < 0) return
        val belowUnlocked = index > 0 && !stack[index - 1].locked
        var handle: EInkMenu? = null
        handle = EInkMenu.show(context, anchor, onDismiss = {
            if (rowMenu === handle) rowMenu = null
        }) {
            item(R.string.layer_rename, iconRes = R.drawable.ic_edit) {
                post {
                    if (isAttachedToWindow) name(R.string.layer_rename, layer.name) { value -> edit { it.renameLayer(layer.id, value) } }
                }
            }
            item(R.string.layer_duplicate, iconRes = R.drawable.ic_add, enabled = stack.size < DocumentLayer.LIMIT) {
                edit { it.duplicateLayer(layer.id) }
            }
            item(R.string.layer_merge_down, iconRes = R.drawable.ic_layers, enabled = !layer.locked && belowUnlocked) {
                edit { it.mergeLayerDown(layer.id) }
            }
            divider()
            item(R.string.layer_up, iconRes = R.drawable.ic_folder_up, enabled = index < stack.lastIndex) { edit { it.moveLayer(layer.id, 1) } }
            item(R.string.layer_down, iconRes = R.drawable.ic_sort, enabled = index > 0) { edit { it.moveLayer(layer.id, -1) } }
            divider()
            item(R.string.layer_clear, iconRes = R.drawable.ic_eraser, enabled = !layer.locked, destructive = true) {
                edit { it.clearLayer(layer.id) }
            }
            item(R.string.layer_delete, iconRes = R.drawable.ic_trash, enabled = !layer.locked && stack.size > 1, destructive = true) {
                post {
                    if (isAttachedToWindow) confirmDelete(layer)
                }
            }
        }
        rowMenu = handle
    }

    private fun confirmDelete(layer: DocumentLayer) {
        val prompt = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.layer_delete),
            message = context.getString(R.string.layer_delete_question, layer.name),
            positiveText = context.getString(R.string.layer_delete),
            onPositive = { edit { it.deleteLayer(layer.id) } },
            negativeText = context.getString(android.R.string.cancel),
        )
        trackPrompt(prompt)
    }

    private fun ImageButton.control(icon: Int, label: Int, layer: DocumentLayer, onClick: (View) -> Unit) {
        setImageResource(icon)
        contentDescription = context.getString(label, layer.name)
        tooltipText = contentDescription
        setOnClickListener(onClick)
    }

    private inner class LayerRows : BaseAdapter() {
        override fun getCount() = stack.size
        override fun getItem(position: Int) = stack[stack.lastIndex - position]
        override fun getItemId(position: Int) = getItem(position).id
        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: LayoutInflater.from(context).inflate(R.layout.layer_item, parent, false)
            val layer = getItem(position)
            val selected = layer.id == active
            row.setBackgroundResource(if (selected) R.drawable.layer_row_active else 0)
            row.findViewById<View>(R.id.layer_active_mark).visibility = if (selected) VISIBLE else INVISIBLE
            row.findViewById<Button>(R.id.layer_select).apply {
                text = layer.name
                contentDescription = if (selected) context.getString(R.string.layer_selected_name, layer.name) else layer.name
                isSelected = selected
                setOnClickListener {
                    if (active != layer.id) {
                        document.selectLayer(layer.id)
                        refresh()
                    }
                }
            }
            row.findViewById<ImageButton>(R.id.layer_visibility).control(
                if (layer.visible) R.drawable.ic_eye else R.drawable.ic_eye_off,
                if (layer.visible) R.string.layer_hide_named else R.string.layer_show_named, layer,
            ) { edit { it.setLayerVisible(layer.id, !layer.visible) } }
            row.findViewById<ImageButton>(R.id.layer_lock_toggle).control(
                if (layer.locked) R.drawable.ic_lock else R.drawable.ic_unlock,
                if (layer.locked) R.string.layer_unlock_named else R.string.layer_lock_named, layer,
            ) { edit { it.setLayerLocked(layer.id, !layer.locked) } }
            row.findViewById<ImageButton>(R.id.layer_actions).control(R.drawable.ic_more, R.string.layer_actions, layer) {
                actions(it, layer)
            }
            return row
        }
    }

    private companion object {
        const val MIN_OPACITY_PERCENT = 10
    }
}
