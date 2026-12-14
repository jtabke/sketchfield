package org.sketchfield.prototype.editor

import android.app.AlertDialog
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
import android.widget.PopupMenu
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
    private val opacityLabel: TextView
    private val opacitySlider: SeekBar
    private val adapter = LayerRows()
    private var stack = document.layers
    private var active = document.activeLayerId
    private var syncingOpacity = false
    private var child: AlertDialog? = null
    private var rowMenu: PopupMenu? = null

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.layer_panel, this)
        rows = findViewById(R.id.layer_rows)
        rows.itemsCanFocus = true
        rows.adapter = adapter
        findViewById<View>(R.id.layer_close).setOnClickListener { close() }
        opacityLabel = findViewById(R.id.layer_opacity_label)
        opacitySlider = findViewById(R.id.layer_opacity_slider)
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

    private fun showPrompt(prompt: AlertDialog) {
        child = prompt
        prompt.setOnDismissListener {
            if (child === prompt) child = null
        }
        prompt.show()
    }

    private fun name(title: Int, initial: String, accept: (String) -> Unit) {
        val entry = EditText(context).apply {
            setSingleLine()
            setText(initial)
            setSelectAllOnFocus(true)
            filters = arrayOf(InputFilter.LengthFilter(DocumentLayer.NAME_LIMIT))
        }
        val prompt = AlertDialog.Builder(context).setTitle(title).setView(entry)
            .setNegativeButton(android.R.string.cancel, null).setPositiveButton(android.R.string.ok, null).create()
        prompt.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        showPrompt(prompt)
        entry.requestFocus()
        entry.selectAll()
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = DocumentLayer.validName(entry.text.toString())
            if (value == null) entry.error = context.getString(R.string.layer_name_required)
            else { prompt.dismiss(); accept(value) }
        }
    }

    private fun actions(anchor: View, layer: DocumentLayer) {
        val index = stack.indexOfFirst { it.id == layer.id }
        if (index < 0) return
        val popup = PopupMenu(context, anchor).apply {
            fun action(label: Int, enabled: Boolean = true, run: () -> Unit) {
                menu.add(label).apply {
                    isEnabled = enabled
                    setOnMenuItemClickListener { run(); true }
                }
            }
            action(R.string.layer_rename) { post {
                if (isAttachedToWindow) name(R.string.layer_rename, layer.name) { value -> edit { it.renameLayer(layer.id, value) } }
            } }
            action(R.string.layer_up, index < stack.lastIndex) { edit { it.moveLayer(layer.id, 1) } }
            action(R.string.layer_down, index > 0) { edit { it.moveLayer(layer.id, -1) } }
            action(R.string.layer_delete, !layer.locked && stack.size > 1) { post {
                if (isAttachedToWindow) confirmDelete(layer)
            } }
        }
        rowMenu = popup
        popup.setOnDismissListener {
            if (rowMenu === popup) rowMenu = null
        }
        popup.show()
    }

    private fun confirmDelete(layer: DocumentLayer) {
        showPrompt(AlertDialog.Builder(context).setTitle(R.string.layer_delete)
            .setMessage(context.getString(R.string.layer_delete_question, layer.name))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.layer_delete) { _, _ -> edit { it.deleteLayer(layer.id) } }.create())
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
