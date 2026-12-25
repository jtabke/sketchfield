package org.sketchfield.app

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.sketchfield.platform.android.NotebookMeta

/**
 * Sketchbook, folder tree, and directory action overlay sheets for [StudioActivity]:
 * - Quick Folder Tree popover (1-tap file switch, move, create, organize from canvas)
 * - Move-to-Folder destination picker
 * - Quick Folder Actions & Full-Directory Sketch/Folder Action sheets
 */

internal fun StudioActivity.showQuickFolderTreeOverlay() {
    flushSaveSync()
    val cur = currentNotebook
    val allNotebooks = store.listNotebooks()
    val folders = store.listFolders()

    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }

    val header = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    header.addView(sheetTitle("Folders & Files"), LinearLayout.LayoutParams(0, -2, 1f))
    header.addView(chipButton("All Sketches →") {
        overlayHost.dismiss()
        showDirectory()
    }.apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(-2, dp(34)))
    box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

    if (cur != null) {
        val locRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.editor_pill_background)
            setPadding(dp(10), dp(6), dp(6), dp(6))
        }
        locRow.addView(TextView(this).apply {
            text = if (cur.folder.isEmpty()) "Current: Unfiled" else "In: ${cur.folder}"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.editor_ink))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        locRow.addView(chipButton("Move…") {
            showMoveToFolderOverlay(cur) { showQuickFolderTreeOverlay() }
        }.apply { textSize = 12f }, LinearLayout.LayoutParams(-2, dp(30)))
        box.addView(locRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
    }

    val createRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    createRow.addView(chipButton("+ New sketch") {
        promptCreateSketch(cur?.folder.orEmpty(), allNotebooks.size)
    }.apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
    createRow.addView(chipButton("+ New folder") {
        showPromptOverlay(overlayHost, "New folder", "", selectAll = false) { name ->
            val created = store.createFolder(name)
            if (created != null) {
                collapsedTreeFolders.remove(created)
                showQuickFolderTreeOverlay()
            }
        }
    }, LinearLayout.LayoutParams(0, dp(36), 1f))
    box.addView(createRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

    fun addSketchTreeRow(nb: NotebookMeta, indentDp: Int) {
        val active = nb.id == currentNotebook?.id
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.editor_pill_background)
            markActive(active)
            setPadding(dp(10 + indentDp), dp(5), dp(4), dp(5))
            setOnClickListener {
                switchToNotebook(nb)
                overlayHost.dismiss()
            }
        }
        val labelCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        labelCol.addView(TextView(this).apply {
            text = nb.title
            textSize = 13.5f
            typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            setTextColor(getColor(R.color.editor_ink))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        labelCol.addView(TextView(this).apply {
            text = if (nb.strokeCount == 1) "1 stroke" else "${nb.strokeCount} strokes"
            textSize = 11f
            setTextColor(getColor(R.color.editor_secondary))
        })
        row.addView(labelCol, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(iconActionButton(R.drawable.ic_folder, "Move to folder") {
            showMoveToFolderOverlay(nb) { showQuickFolderTreeOverlay() }
        }, LinearLayout.LayoutParams(dp(34), dp(34)))
        row.addView(iconActionButton(R.drawable.ic_edit, "Rename") {
            promptRenameSketch(nb) { showQuickFolderTreeOverlay() }
        }, LinearLayout.LayoutParams(dp(34), dp(34)))
        box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(5) })
    }

    for (folder in folders) {
        val parts = folder.split('/')
        val depth = (parts.size - 1).coerceAtMost(3)
        val items = allNotebooks.filter { it.folder == folder }
        val collapsed = folder in collapsedTreeFolders

        val folderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4 + depth * 12), dp(4), dp(2), dp(4))
            isClickable = true
            setOnClickListener {
                if (collapsed) collapsedTreeFolders.remove(folder) else collapsedTreeFolders.add(folder)
                showQuickFolderTreeOverlay()
            }
        }
        folderRow.addView(TextView(this).apply {
            text = if (collapsed) "▸" else "▾"
            textSize = 13f
            setTextColor(getColor(R.color.editor_ink))
            setPadding(0, 0, dp(5), 0)
        })
        folderRow.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_folder)
            setColorFilter(getColor(R.color.editor_ink))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) })
        folderRow.addView(TextView(this).apply {
            text = "${parts.last()} (${items.size})"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.editor_ink))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        folderRow.addView(iconActionButton(R.drawable.ic_add, "New sketch in $folder") {
            promptCreateSketch(folder, allNotebooks.size, titleOverride = "New sketch in ${parts.last()}")
        }, LinearLayout.LayoutParams(dp(30), dp(30)))
        folderRow.addView(iconActionButton(R.drawable.ic_more, "Folder actions") {
            showQuickFolderActionsOverlay(folder)
        }, LinearLayout.LayoutParams(dp(30), dp(30)))
        box.addView(folderRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2); bottomMargin = dp(3) })

        if (!collapsed) {
            for (nb in items) addSketchTreeRow(nb, indentDp = 12 + depth * 10)
        }
    }

    val unfiled = allNotebooks.filter { it.folder.isEmpty() }
    if (unfiled.isNotEmpty() || folders.isEmpty()) {
        box.addView(sectionHint("Unfiled (${unfiled.size})"))
        for (nb in unfiled) addSketchTreeRow(nb, indentDp = 0)
    }

    overlayHost.showCard(box, gravity = Gravity.START or Gravity.TOP, maxWidthDp = 390, marginStartDp = 10, marginTopDp = 54)
}

internal fun StudioActivity.showQuickFolderActionsOverlay(folderPath: String) {
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }
    val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    header.addView(iconActionButton(R.drawable.ic_back, "Back") { showQuickFolderTreeOverlay() }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(6) })
    header.addView(sheetTitle(folderPath), LinearLayout.LayoutParams(0, -2, 1f))
    box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

    fun item(label: String, onClick: () -> Unit) {
        box.addView(sheetActionButton(label, onClick = onClick), LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
    }
    item("Open in Full Directory") {
        overlayHost.dismiss()
        directoryView.selectFolder(DirectoryView.Filter.Folder(folderPath), currentNotebook?.id)
        showDirectory()
    }
    item("New subfolder") {
        promptCreateSubfolder(folderPath) { showQuickFolderTreeOverlay() }
    }
    item("Rename folder") {
        promptRenameFolder(folderPath) { showQuickFolderTreeOverlay() }
    }
    item("Delete folder (keep sketches)") {
        deleteFolderKeepingSketches(folderPath)
        showQuickFolderTreeOverlay()
    }
    overlayHost.showCard(box, gravity = Gravity.START or Gravity.TOP, maxWidthDp = 310, marginStartDp = 10, marginTopDp = 54)
}

internal fun StudioActivity.showMoveToFolderOverlay(meta: NotebookMeta, onMoved: () -> Unit) {
    val folders = store.listFolders()
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }
    box.addView(sheetTitle("Move “${meta.title}”"))
    box.addView(sectionHint("Choose destination folder"))

    fun applyMove(dest: String) {
        store.moveNotebook(meta.id, dest)
        if (meta.id == currentNotebook?.id) {
            currentNotebook = currentNotebook?.copy(folder = dest)
            syncTitleDisplay()
        }
        overlayHost.dismiss()
        onMoved()
    }

    box.addView(sheetActionButton("Unfiled (Root)", active = meta.folder.isEmpty()) { applyMove("") }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
    for (folder in folders) {
        box.addView(sheetActionButton(folder, active = meta.folder == folder) { applyMove(folder) }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
    }
    box.addView(chipButton("+ New folder & move here") {
        showPromptOverlay(overlayHost, "New folder", "", selectAll = false) { name ->
            val created = store.createFolder(name)
            if (created != null) applyMove(created)
        }
    }.apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(4) })

    overlayHost.showCard(box, gravity = Gravity.CENTER, maxWidthDp = 340)
}

internal fun StudioActivity.showDirectorySketchActionsOverlay(meta: NotebookMeta) {
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }
    box.addView(sheetTitle(meta.title))
    box.addView(sectionHint(if (meta.folder.isEmpty()) "Unfiled" else meta.folder))

    fun item(label: String, onClick: () -> Unit) {
        box.addView(sheetActionButton(label, onClick = onClick), LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
    }
    item("Open canvas") {
        overlayHost.dismiss()
        switchToNotebook(meta)
        hideDirectory()
    }
    item("Rename sketch") {
        promptRenameSketch(meta) {
            overlayHost.dismiss()
            directoryView.refresh(currentNotebook?.id)
        }
    }
    item("Move to folder…") {
        showMoveToFolderOverlay(meta) { directoryView.refresh(currentNotebook?.id) }
    }
    item("Duplicate") {
        overlayHost.dismiss()
        if (meta.id == currentNotebook?.id) {
            flushSaveSync()
            saveThumbnailForCurrent()
        }
        store.duplicateNotebook(meta)
        directoryView.refresh(currentNotebook?.id)
        Toast.makeText(this, "Duplicated sketch", Toast.LENGTH_SHORT).show()
    }
    item("Delete sketch") {
        overlayHost.dismiss()
        val deletingCurrent = meta.id == currentNotebook?.id
        store.deleteNotebook(meta.id)
        if (deletingCurrent) {
            val next = store.listNotebooks().firstOrNull() ?: store.createNotebook("Product Sketch 1")
            openNotebook(next)
        }
        directoryView.refresh(currentNotebook?.id)
    }
    overlayHost.showCard(box, gravity = Gravity.CENTER, maxWidthDp = 310)
}

internal fun StudioActivity.showDirectoryFolderActionsOverlay(folderPath: String) {
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }
    box.addView(sheetTitle(folderPath))
    fun item(label: String, onClick: () -> Unit) {
        box.addView(sheetActionButton(label, onClick = onClick), LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
    }
    item("+ New sketch in folder") {
        promptCreateSketch(folderPath, store.listNotebooks().size, closeDirectory = true)
    }
    item("+ New subfolder") {
        promptCreateSubfolder(folderPath) { created ->
            overlayHost.dismiss()
            if (created != null) directoryView.selectFolder(DirectoryView.Filter.Folder(created), currentNotebook?.id)
        }
    }
    item("Rename folder") {
        promptRenameFolder(folderPath) { renamed ->
            overlayHost.dismiss()
            if (renamed != null) directoryView.selectFolder(DirectoryView.Filter.Folder(renamed), currentNotebook?.id)
        }
    }
    item("Delete folder (keep sketches)") {
        overlayHost.dismiss()
        deleteFolderKeepingSketches(folderPath)
        directoryView.selectFolder(DirectoryView.Filter.All, currentNotebook?.id)
    }
    overlayHost.showCard(box, gravity = Gravity.CENTER, maxWidthDp = 310)
}

internal fun StudioActivity.promptCreateSketch(
    folder: String,
    existingCount: Int,
    titleOverride: String = "New sketch",
    closeDirectory: Boolean = false,
) {
    showPromptOverlay(overlayHost, titleOverride, "Product Study ${existingCount + 1}") { name ->
        flushSaveSync()
        saveThumbnailForCurrent()
        openNotebook(store.createNotebook(name, folder))
        overlayHost.dismiss()
        if (closeDirectory) hideDirectory()
    }
}

internal fun StudioActivity.promptCreateSubfolder(parentFolder: String, onDone: (String?) -> Unit) {
    val title = if (parentFolder.isEmpty()) "New folder" else "Subfolder in $parentFolder"
    showPromptOverlay(overlayHost, title, "", selectAll = false) { leaf ->
        val clean = leaf.replace("/", " ").trim()
        val created = if (clean.isNotEmpty()) {
            val fullPath = if (parentFolder.isEmpty()) clean else "$parentFolder/$clean"
            store.createFolder(fullPath)
        } else null
        onDone(created)
    }
}

private fun StudioActivity.promptRenameSketch(meta: NotebookMeta, onDone: () -> Unit) {
    showPromptOverlay(overlayHost, "Rename sketch", meta.title) { newName ->
        store.renameNotebook(meta.id, newName)
        if (meta.id == currentNotebook?.id) {
            currentNotebook = currentNotebook?.copy(title = newName)
            syncTitleDisplay()
        }
        onDone()
    }
}

private fun StudioActivity.promptRenameFolder(folderPath: String, onDone: (String?) -> Unit) {
    showPromptOverlay(overlayHost, "Rename folder", folderPath) { next ->
        val renamed = store.renameFolder(folderPath, next)
        if (renamed != null) syncCurrentNotebookFromStore()
        onDone(renamed)
    }
}

private fun StudioActivity.deleteFolderKeepingSketches(folderPath: String) {
    store.deleteFolder(folderPath)
    syncCurrentNotebookFromStore()
    Toast.makeText(this, "Folder removed · sketches kept", Toast.LENGTH_SHORT).show()
}
