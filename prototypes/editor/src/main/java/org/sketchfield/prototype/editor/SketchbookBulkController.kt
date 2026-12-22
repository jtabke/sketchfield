package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.Dialog
import android.view.View
import android.widget.TextView
import java.util.UUID

/** Encapsulates Sketchbook multi-select bar state, batch Move, and batch Delete extracted from SketchbookActivity. */
internal class SketchbookBulkController(
    private val activity: Activity,
    private val onRefreshList: () -> Unit,
    private val onTrackDialog: (Dialog) -> Unit,
    private val onBatchMove: (entries: List<Sketchbook.Entry>, destination: UUID?) -> Unit,
    private val onBatchDelete: (entries: List<Sketchbook.Entry>) -> Unit,
    private val currentListing: () -> Sketchbook.Listing?,
) {
    private val bar: View = activity.findViewById(R.id.sketchbook_bulk_bar)
    private val countText: TextView = activity.findViewById(R.id.sketchbook_bulk_count)
    private val moveBtn: View = activity.findViewById(R.id.sketchbook_bulk_move)
    private val deleteBtn: View = activity.findViewById(R.id.sketchbook_bulk_delete)
    private val cancelBtn: View = activity.findViewById(R.id.sketchbook_bulk_cancel)

    var active = false
        private set
    private val selected = linkedMapOf<UUID, Sketchbook.Entry>()

    init {
        moveBtn.setOnClickListener { promptMove() }
        deleteBtn.setOnClickListener { confirmDelete() }
        cancelBtn.setOnClickListener { exit() }
    }

    fun isSelected(id: UUID): Boolean = active && id in selected

    fun enter() {
        active = true
        selected.clear()
        updateBar()
        onRefreshList()
    }

    fun exit() {
        if (!active) return
        active = false
        selected.clear()
        updateBar()
        onRefreshList()
    }

    fun toggle(entry: Sketchbook.Entry) {
        if (entry.id in selected) selected.remove(entry.id) else selected[entry.id] = entry
        updateBar()
    }

    fun retainPresent(rows: List<Sketchbook.Item>) {
        if (!active) return
        val present = rows.filterIsInstance<Sketchbook.Row>().mapTo(HashSet()) { it.entry.id }
        selected.keys.retainAll(present)
        updateBar()
    }

    private fun updateBar() {
        if (!active) {
            bar.visibility = View.GONE
            return
        }
        val count = selected.size
        bar.visibility = View.VISIBLE
        countText.text = activity.getString(R.string.sketchbook_bulk_count, count)
        moveBtn.isEnabled = count > 0
        moveBtn.alpha = if (count > 0) 1f else 0.35f
        deleteBtn.isEnabled = count > 0
        deleteBtn.alpha = if (count > 0) 1f else 0.35f
    }

    private fun promptMove() {
        val entries = selected.values.toList()
        if (entries.isEmpty()) return
        val current = currentListing() ?: return
        val paths = current.folders.keys.map { it to current.path(it) }.sortedBy { it.second }
        val targets = listOf(null to activity.getString(R.string.sketchbook_root)) + paths
        val dialog = EInkDialogs.showChoices(
            context = activity,
            title = activity.getString(R.string.sketchbook_move),
            items = targets.map { it.second },
            onSelected = { which ->
                val dest = targets[which].first
                exit()
                onBatchMove(entries, dest)
            },
        )
        onTrackDialog(dialog)
    }

    private fun confirmDelete() {
        val entries = selected.values.toList()
        if (entries.isEmpty()) return
        val dialog = EInkDialogs.show(
            context = activity,
            title = activity.getString(R.string.sketchbook_bulk_delete_title),
            message = activity.getString(R.string.sketchbook_bulk_delete_message, entries.size),
            positiveText = activity.getString(R.string.sketchbook_delete_confirm),
            onPositive = {
                exit()
                onBatchDelete(entries)
            },
            negativeText = activity.getString(android.R.string.cancel),
        )
        onTrackDialog(dialog)
    }
}
