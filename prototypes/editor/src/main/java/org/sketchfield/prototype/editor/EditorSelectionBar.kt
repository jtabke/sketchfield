package org.sketchfield.prototype.editor

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt
import org.sketchfield.core.document.DocumentLayer
import org.sketchfield.core.document.DocumentText
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.geometry.AlignDistribute

/** Encapsulates the top selection bar and floating contextual selection pill extracted from EditorActivity. */
internal class EditorSelectionBar(
    private val activity: Activity,
    private val sheetHost: FrameLayout,
    private val host: Host,
) {
    interface Host {
        val page: EditorPage
        val isNamedSketch: Boolean
        val focusMode: Boolean
        fun history(change: (StrokeDocument) -> Unit)
        fun pasteFromClipboard()
        fun promptMoveSelectionToLayer(ids: Set<Long>, targets: List<DocumentLayer>)
        fun openAlignDistributeDialog(ids: Set<Long>)
        fun showTextLabelDialog(existing: DocumentText, wx: Double, wy: Double)
        fun showNotice(text: CharSequence)
        fun onBarVisibilityChanged()
    }

    private val bar: View = activity.findViewById(R.id.selection_bar)
    private val count: TextView = activity.findViewById(R.id.selection_count)
    private val copy: View = activity.findViewById(R.id.selection_copy)
    private val paste: View = activity.findViewById(R.id.selection_paste)
    private val duplicate: View = activity.findViewById(R.id.selection_duplicate)
    private val group: TextView = activity.findViewById(R.id.selection_group)
    private val flipH: View = activity.findViewById(R.id.selection_flip_h)
    private val flipV: View = activity.findViewById(R.id.selection_flip_v)
    private val restyle: View = activity.findViewById(R.id.selection_restyle)
    private val layer: View = activity.findViewById(R.id.selection_layer)
    private val delete: View = activity.findViewById(R.id.selection_delete)
    private val done: View = activity.findViewById(R.id.selection_done)

    private val floatingPill: LinearLayout = activity.findViewById(R.id.floating_selection_pill)
    private val floatingEdit: TextView = activity.findViewById(R.id.floating_edit)
    private val floatingDup: TextView = activity.findViewById(R.id.floating_dup)
    private val floatingGroup: TextView = activity.findViewById(R.id.floating_group)
    private val floatingFlip: TextView = activity.findViewById(R.id.floating_flip)
    private val floatingAlign: TextView = activity.findViewById(R.id.floating_align)
    private val floatingDelete: TextView = activity.findViewById(R.id.floating_delete)

    fun bind() {
        copy.setOnClickListener {
            val doc = host.page.document ?: return@setOnClickListener
            val strokes = host.page.strokeSelection.activeStrokes(doc)
            if (SketchClipboard.copy(strokes)) {
                host.showNotice(activity.getString(R.string.selection_copied, strokes.size))
                update()
            }
        }
        paste.setOnClickListener { host.pasteFromClipboard() }
        duplicate.setOnClickListener {
            val ids = host.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            var copied: List<Long> = emptyList()
            host.history { copied = it.duplicateStrokes(ids, 24.0, 24.0).map { s -> s.id } }
            if (copied.isNotEmpty()) host.page.strokeSelection.setSelection(copied)
        }
        group.setOnClickListener {
            val doc = host.page.document ?: return@setOnClickListener
            val sel = host.page.strokeSelection
            val ids = sel.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            val strokes = sel.activeStrokes(doc)
            val anyGrouped = strokes.any { it.groupId != 0L }
            val allSameGroup = anyGrouped && strokes.all { it.groupId == strokes.first().groupId }
            if (allSameGroup) {
                host.history { it.ungroupStrokes(ids) }
            } else if (strokes.size >= 2) {
                host.history { it.groupStrokes(ids) }
            }
            update()
        }
        flipH.setOnClickListener {
            val ids = host.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            host.history { it.flipStrokes(ids, horizontal = true) }
        }
        flipV.setOnClickListener {
            val ids = host.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            host.history { it.flipStrokes(ids, horizontal = false) }
        }
        restyle.setOnClickListener {
            val ids = host.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            host.history { it.restyleStrokes(ids, color = host.page.inkColor, size = host.page.penSize) }
        }
        layer.setOnClickListener {
            val doc = host.page.document ?: return@setOnClickListener
            val ids = host.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            val targets = doc.layers.filter { it.id != doc.activeLayerId && it.visible && !it.locked }
            if (targets.isNotEmpty()) host.promptMoveSelectionToLayer(ids, targets)
        }
        delete.setOnClickListener {
            val ids = host.page.strokeSelection.selected.toSet()
            if (ids.isEmpty()) return@setOnClickListener
            host.history { it.deleteStrokes(ids) }
            host.page.strokeSelection.clearSelection()
        }
        done.setOnClickListener { host.page.strokeSelection.clearSelection() }

        floatingEdit.setOnClickListener {
            val doc = host.page.document ?: return@setOnClickListener
            val id = host.page.selectedTextId ?: return@setOnClickListener
            val item = doc.editableText(id) ?: return@setOnClickListener
            host.showTextLabelDialog(item, item.x, item.y)
        }
        floatingDup.setOnClickListener { duplicate.performClick() }
        floatingGroup.setOnClickListener { group.performClick() }
        floatingFlip.setOnClickListener { flipH.performClick() }
        floatingAlign.setOnClickListener {
            val ids = host.page.strokeSelection.selected.toSet()
            if (ids.isNotEmpty()) host.openAlignDistributeDialog(ids)
        }
        floatingDelete.setOnClickListener {
            val textId = host.page.selectedTextId
            if (textId != null) {
                host.history { it.removeText(textId) }
                host.page.clearTextSelection()
            } else {
                delete.performClick()
            }
        }
    }

    fun update() {
        if (!host.isNamedSketch || host.focusMode) {
            bar.visibility = View.GONE
            floatingPill.visibility = View.GONE
            return
        }
        val sel = host.page.strokeSelection
        val doc = host.page.document
        val hasSel = sel.enabled && sel.hasSelection && doc != null
        val showPasteOnly = sel.enabled && !sel.hasSelection && doc != null && SketchClipboard.hasContent && doc.canEditActive
        val show = hasSel || showPasteOnly
        bar.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            val selVis = if (hasSel) View.VISIBLE else View.GONE
            copy.visibility = selVis
            duplicate.visibility = selVis
            flipH.visibility = selVis
            flipV.visibility = selVis
            restyle.visibility = selVis
            delete.visibility = selVis
            done.visibility = selVis
            paste.visibility = if (SketchClipboard.hasContent && doc!!.canEditActive) View.VISIBLE else View.GONE
            if (!hasSel) {
                count.setText(R.string.selection_clipboard_ready)
                group.visibility = View.GONE
                layer.visibility = View.GONE
            } else {
                count.text = activity.getString(R.string.selection_count, sel.selected.size)
                val active = sel.activeStrokes(doc!!)
                val allSameGroup = active.isNotEmpty() && active.first().groupId != 0L &&
                    active.all { it.groupId == active.first().groupId }
                if (allSameGroup) {
                    group.visibility = View.VISIBLE
                    group.setText(R.string.selection_action_ungroup)
                } else if (active.size >= 2) {
                    group.visibility = View.VISIBLE
                    group.setText(R.string.selection_action_group)
                } else {
                    group.visibility = View.GONE
                }
                val hasLayerTargets = doc.layers.any { it.id != doc.activeLayerId && it.visible && !it.locked }
                layer.visibility = if (hasLayerTargets) View.VISIBLE else View.GONE
            }
        }
        updateFloatingPill()
        host.onBarVisibilityChanged()
    }

    fun updateFloatingPill() {
        if (!host.isNamedSketch || host.focusMode || sheetHost.width <= 0 || sheetHost.height <= 0) {
            floatingPill.visibility = View.GONE
            return
        }
        val doc = host.page.document ?: run {
            floatingPill.visibility = View.GONE
            return
        }
        val strokeBox = host.page.strokeSelection.selectionScreenBounds(doc)
        val textBox = if (strokeBox == null) host.page.selectedTextScreenBounds(doc) else null
        val box = strokeBox ?: textBox ?: run {
            floatingPill.visibility = View.GONE
            return
        }
        if (strokeBox != null) {
            floatingEdit.visibility = View.GONE
            floatingDup.visibility = View.VISIBLE
            floatingFlip.visibility = View.VISIBLE
            floatingAlign.visibility = if (AlignDistribute.unitCount(doc, host.page.strokeSelection.selected) >= 2) View.VISIBLE else View.GONE
            floatingDelete.visibility = View.VISIBLE
            val active = host.page.strokeSelection.activeStrokes(doc)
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
        floatingPill.measure(
            View.MeasureSpec.makeMeasureSpec(sheetHost.width, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(activity.dp(44), View.MeasureSpec.AT_MOST),
        )
        val pw = floatingPill.measuredWidth
        val ph = floatingPill.measuredHeight
        val pad = activity.dp(10)
        val minTop = if (bar.visibility == View.VISIBLE) activity.dp(54) else pad
        val gap = activity.dp(14)
        val cx = ((box.left + box.right) * 0.5f - pw * 0.5f).roundToInt()
            .coerceIn(pad, (sheetHost.width - pw - pad).coerceAtLeast(pad))
        val belowY = (box.bottom + gap).roundToInt()
        val aboveY = (box.top - ph - activity.dp(38)).roundToInt()
        val topY = when {
            belowY + ph + pad <= sheetHost.height -> maxOf(minTop, belowY)
            aboveY >= minTop -> aboveY
            else -> (sheetHost.height - ph - pad).coerceAtLeast(minTop)
        }
        val lp = floatingPill.layoutParams as FrameLayout.LayoutParams
        if (lp.leftMargin != cx || lp.topMargin != topY) {
            lp.leftMargin = cx
            lp.topMargin = topY
            floatingPill.layoutParams = lp
        }
        floatingPill.visibility = View.VISIBLE
    }
}
