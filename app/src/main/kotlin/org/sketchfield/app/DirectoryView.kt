package org.sketchfield.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.sketchfield.platform.android.NotebookMeta
import org.sketchfield.platform.android.SqliteNotebookStore

/**
 * Full-screen E Ink Sketchbook Directory & Folder Browser.
 * Hosted directly inside [StudioActivity] so switching between Canvas and Directory has zero
 * Activity window-transition flash and preserves BOOX E Ink refresh discipline.
 *
 * Layout hierarchy:
 * - Calm Top Bar: brand title + "Canvas →" return button.
 * - Left Sidebar (Folders): "FOLDERS" header with inline `+` folder creation + folder tree.
 * - Right Gallery (Sketches): active folder title + sort toggle + "+ New sketch" button,
 *   followed by a responsive sketch grid whose first tile is an immediate "+ New sketch" card.
 */
class DirectoryView(
    context: Context,
    private val store: SqliteNotebookStore,
    private val callbacks: Callbacks,
) : LinearLayout(context) {

    interface Callbacks {
        fun onOpenNotebook(meta: NotebookMeta)
        fun onResumeCurrent()
        fun onCreateNotebook(folder: String)
        fun onCreateFolder(parentFolder: String)
        fun onSketchActionsRequested(meta: NotebookMeta)
        fun onFolderActionsRequested(folderPath: String)
        fun onPulseView(view: View)
    }

    sealed interface Filter {
        data object All : Filter
        data object Unfiled : Filter
        data class Folder(val path: String) : Filter
    }

    var selectedFilter: Filter = Filter.All
        private set
    private var sortByName: Boolean = false
    private var activeNotebookId: String? = null
    private val thumbCache = object : LruCache<String, Bitmap>(THUMB_CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
    private val thumbMtimes = HashMap<String, Long>()

    fun clearThumbnailCache() {
        thumbCache.evictAll()
        thumbMtimes.clear()
    }

    private val resumeBtn: TextView
    private val galleryTitle: TextView
    private val galleryCountPill: TextView
    private val sortBtn: TextView
    private val folderTreeContainer: LinearLayout
    private val galleryContainer: LinearLayout

    init {
        orientation = VERTICAL
        setBackgroundColor(context.getColor(R.color.editor_paper))
        isClickable = true

        // ── Calm Top Bar (Brand + Return to Canvas) ───────────────────────────
        val topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), context.dp(6), context.dp(14), context.dp(6))
            setBackgroundColor(context.getColor(R.color.editor_paper))
        }
        topBar.addView(TextView(context).apply {
            text = "Sketchfield"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(context.getColor(R.color.editor_ink))
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        resumeBtn = pillButton("Canvas →") { callbacks.onResumeCurrent() }
        topBar.addView(resumeBtn, LayoutParams(LayoutParams.WRAP_CONTENT, context.dp(36)))

        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(52)))
        addView(context.einkDivider(), LayoutParams(LayoutParams.MATCH_PARENT, context.dp(1.5f).coerceAtLeast(2)))

        // ── Split Body: Folders Sidebar (Left) + Sketches Gallery (Right) ─────
        val body = LinearLayout(context).apply { orientation = HORIZONTAL }

        // Left pane: Folders header with inline "+ Folder" + scrollable tree
        val leftPane = LinearLayout(context).apply { orientation = VERTICAL }
        val folderHeader = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(14), context.dp(10), context.dp(10), context.dp(8))
        }
        folderHeader.addView(sectionLabel("FOLDERS"), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val addFolderBtn = ImageButton(context).apply {
            contentDescription = "New folder"
            tooltipText = "New folder"
            setImageResource(R.drawable.ic_add)
            setColorFilter(context.getColor(R.color.editor_ink))
            setBackgroundResource(R.drawable.editor_pill_background)
            stateListAnimator = null
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(context.dp(6), context.dp(6), context.dp(6), context.dp(6))
            setOnClickListener { callbacks.onCreateFolder(activeTargetFolder()) }
        }
        folderHeader.addView(addFolderBtn, LayoutParams(context.dp(32), context.dp(32)))
        leftPane.addView(folderHeader, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        folderTreeContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(10), context.dp(2), context.dp(10), context.dp(16))
        }
        val folderScroll = context.einkScroll().apply {
            addView(folderTreeContainer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        leftPane.addView(folderScroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        body.addView(leftPane, LayoutParams(context.dp(224), LayoutParams.MATCH_PARENT))
        body.addView(context.einkDivider(), LayoutParams(context.dp(1.5f).coerceAtLeast(2), LayoutParams.MATCH_PARENT))

        // Right pane: Sketches header (scope title + sort + "+ New sketch") + gallery grid
        val rightPane = LinearLayout(context).apply { orientation = VERTICAL }
        val galleryHeader = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(10))
        }
        galleryTitle = TextView(context).apply {
            text = "All Sketches"
            textSize = 16.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(context.getColor(R.color.editor_ink))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        galleryHeader.addView(galleryTitle, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginEnd = context.dp(8)
        })
        galleryCountPill = TextView(context).apply {
            text = "0"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(context.getColor(R.color.editor_secondary))
            setBackgroundResource(R.drawable.editor_pill_background)
            setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(2))
        }
        galleryHeader.addView(galleryCountPill, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        galleryHeader.addView(View(context), LayoutParams(0, 1, 1f))

        sortBtn = pillButton("Recent") {
            sortByName = !sortByName
            refresh(activeNotebookId)
            callbacks.onPulseView(this)
        }
        galleryHeader.addView(sortBtn, LayoutParams(LayoutParams.WRAP_CONTENT, context.dp(34)).apply { marginEnd = context.dp(8) })

        val newSketchBtn = pillButton("+ New sketch", primary = true) {
            callbacks.onCreateNotebook(activeTargetFolder())
        }
        galleryHeader.addView(newSketchBtn, LayoutParams(LayoutParams.WRAP_CONTENT, context.dp(34)))
        rightPane.addView(galleryHeader, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        galleryContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(context.dp(16), context.dp(4), context.dp(16), context.dp(24))
        }
        val galleryScroll = context.einkScroll().apply {
            addView(galleryContainer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        rightPane.addView(galleryScroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        body.addView(rightPane, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun activeTargetFolder(): String =
        when (val f = selectedFilter) {
            Filter.All, Filter.Unfiled -> ""
            is Filter.Folder -> f.path
        }

    fun selectFolder(filter: Filter, activeId: String?) {
        selectedFilter = filter
        refresh(activeId)
    }

    fun refresh(activeId: String?) {
        activeNotebookId = activeId
        resumeBtn.visibility = if (activeId != null) VISIBLE else GONE
        sortBtn.text = if (sortByName) "A–Z" else "Recent"

        val allNotebooks = store.listNotebooks(sortByName = sortByName)
        val liveIds = allNotebooks.mapTo(HashSet(allNotebooks.size)) { it.id }
        for (id in thumbCache.snapshot().keys) {
            if (id !in liveIds) thumbCache.remove(id)
        }
        thumbMtimes.keys.retainAll(liveIds)
        val folders = store.listFolders()
        val activeFilter = selectedFilter
        if (activeFilter is Filter.Folder && activeFilter.path !in folders) {
            selectedFilter = Filter.All
        }

        val visible = when (val f = selectedFilter) {
            Filter.All -> allNotebooks
            Filter.Unfiled -> allNotebooks.filter { it.folder.isEmpty() }
            is Filter.Folder -> allNotebooks.filter { it.folder == f.path || it.folder.startsWith("${f.path}/") }
        }

        galleryTitle.text = when (val f = selectedFilter) {
            Filter.All -> "All Sketches"
            Filter.Unfiled -> "Unfiled"
            is Filter.Folder -> f.path.substringAfterLast('/')
        }
        galleryCountPill.text = visible.size.toString()

        // ── Build Folder Tree (Left Sidebar) ──────────────────────────────────
        folderTreeContainer.removeAllViews()

        fun addFolderRow(
            label: String,
            count: Int,
            filterKey: Filter,
            iconRes: Int = R.drawable.ic_folder,
            indentLevel: Int = 0,
            manageablePath: String? = null,
        ) {
            val active = selectedFilter == filterKey
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.editor_pill_background)
                markActive(active)
                setPadding(context.dp(10 + indentLevel * 12), context.dp(6), context.dp(4), context.dp(6))
                setOnClickListener {
                    selectedFilter = filterKey
                    refresh(activeNotebookId)
                    callbacks.onPulseView(this@DirectoryView)
                }
            }
            row.addView(ImageView(context).apply {
                setImageResource(iconRes)
                setColorFilter(context.getColor(R.color.editor_ink))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }, LayoutParams(context.dp(16), context.dp(16)).apply { marginEnd = context.dp(8) })
            row.addView(TextView(context).apply {
                text = label
                textSize = 13f
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(context.getColor(R.color.editor_ink))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(context).apply {
                text = count.toString()
                textSize = 12f
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(context.getColor(R.color.editor_secondary))
                setPadding(context.dp(4), 0, context.dp(4), 0)
            })
            if (manageablePath != null) {
                val more = ImageButton(context).apply {
                    contentDescription = "Folder actions"
                    setImageResource(R.drawable.ic_more)
                    setColorFilter(context.getColor(R.color.editor_ink))
                    setBackgroundResource(R.drawable.editor_action_background)
                    stateListAnimator = null
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
                    setOnClickListener { callbacks.onFolderActionsRequested(manageablePath) }
                }
                row.addView(more, LayoutParams(context.dp(28), context.dp(28)))
            }
            folderTreeContainer.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(38)).apply { bottomMargin = context.dp(4) })
        }

        addFolderRow("All Sketches", allNotebooks.size, Filter.All, iconRes = R.drawable.ic_layers)
        addFolderRow("Unfiled", allNotebooks.count { it.folder.isEmpty() }, Filter.Unfiled, iconRes = R.drawable.ic_folder)

        if (folders.isNotEmpty()) {
            folderTreeContainer.addView(context.einkDivider(), LayoutParams(LayoutParams.MATCH_PARENT, context.dp(1.5f).coerceAtLeast(2)).apply {
                topMargin = context.dp(6); bottomMargin = context.dp(8)
            })
            for (folder in folders) {
                val parts = folder.split('/')
                val depth = (parts.size - 1).coerceAtMost(3)
                val count = allNotebooks.count { it.folder == folder || it.folder.startsWith("$folder/") }
                addFolderRow(parts.last(), count, Filter.Folder(folder), indentLevel = depth, manageablePath = folder)
            }
        }

        // Inline "+ New folder" action right at the bottom of the folder list for effortless discovery.
        val newFolderRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(8).toFloat()
                setColor(Color.WHITE)
                setStroke(
                    context.dp(1.5f).coerceAtLeast(2),
                    context.getColor(R.color.editor_divider),
                    context.dp(5).toFloat(),
                    context.dp(3.5f).toFloat(),
                )
            }
            setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
            isClickable = true
            setOnClickListener { callbacks.onCreateFolder(activeTargetFolder()) }
        }
        newFolderRow.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_add)
            setColorFilter(context.getColor(R.color.editor_ink))
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }, LayoutParams(context.dp(15), context.dp(15)).apply { marginEnd = context.dp(8) })
        newFolderRow.addView(TextView(context).apply {
            text = "New folder"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(context.getColor(R.color.editor_ink))
        })
        folderTreeContainer.addView(
            newFolderRow,
            LayoutParams(LayoutParams.MATCH_PARENT, context.dp(36)).apply { topMargin = context.dp(8) },
        )

        // ── Build Sketches Gallery Grid (Right Pane) ──────────────────────────
        galleryContainer.removeAllViews()
        if (visible.isEmpty()) {
            val emptyBox = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                setPadding(context.dp(24), context.dp(64), context.dp(24), context.dp(64))
            }
            emptyBox.addView(TextView(context).apply {
                text = if (selectedFilter == Filter.All) "No sketches yet" else "This folder is empty"
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(context.getColor(R.color.editor_ink))
            })
            emptyBox.addView(TextView(context).apply {
                text = "Start a fresh canvas here or move an existing sketch into this folder."
                textSize = 13f
                setTextColor(context.getColor(R.color.editor_secondary))
                gravity = Gravity.CENTER
                setPadding(0, context.dp(6), 0, context.dp(16))
            })
            emptyBox.addView(pillButton("+ New sketch here", primary = true) {
                callbacks.onCreateNotebook(activeTargetFolder())
            }, LayoutParams(LayoutParams.WRAP_CONTENT, context.dp(40)))
            galleryContainer.addView(emptyBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            return
        }

        val cols = if (resources.displayMetrics.widthPixels / resources.displayMetrics.density >= 560f) 3 else 2
        // First tile is an immediate visual "+ New sketch" card right beside the user's sketches.
        val totalTiles = visible.size + 1
        var i = 0
        while (i < totalTiles) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            for (c in 0 until cols) {
                val idx = i + c
                val child: View = when {
                    idx == 0 -> buildNewSketchCard()
                    idx < totalTiles -> buildSketchCard(visible[idx - 1])
                    else -> View(context)
                }
                val height = if (idx < totalTiles) LayoutParams.MATCH_PARENT else 1
                row.addView(child, LayoutParams(0, height, 1f).apply { if (c > 0) marginStart = context.dp(12) })
            }
            galleryContainer.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = context.dp(12) })
            i += cols
        }
    }

    private fun buildNewSketchCard(): View {
        val strokePx = context.dp(1.8f).coerceAtLeast(2)
        return LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            minimumHeight = context.dp(CARD_THUMB_HEIGHT_DP + 52)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(10).toFloat()
                setColor(Color.WHITE)
                setStroke(
                    strokePx,
                    context.getColor(R.color.editor_ink),
                    context.dp(7).toFloat(),
                    context.dp(5).toFloat(),
                )
            }
            setPadding(context.dp(12), context.dp(16), context.dp(12), context.dp(16))
            isClickable = true
            setOnClickListener { callbacks.onCreateNotebook(activeTargetFolder()) }

            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_add)
                setColorFilter(context.getColor(R.color.editor_ink))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LayoutParams(context.dp(32), context.dp(32)).apply { bottomMargin = context.dp(8) })
            addView(TextView(context).apply {
                text = "New sketch"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(context.getColor(R.color.editor_ink))
            })
        }
    }

    private fun buildSketchCard(meta: NotebookMeta): View {
        val isCurrent = meta.id == activeNotebookId
        val strokePx = if (isCurrent) context.dp(2.5f).coerceAtLeast(4) else context.dp(1.5f).coerceAtLeast(2)
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(10).toFloat()
                setColor(Color.WHITE)
                setStroke(strokePx, context.getColor(if (isCurrent) R.color.editor_ink else R.color.editor_divider))
            }
            setPadding(strokePx, strokePx, strokePx, strokePx)
            clipToOutline = true
            isClickable = true
            setOnClickListener { callbacks.onOpenNotebook(meta) }
        }

        val thumbWrap = FrameLayout(context)
        val thumbFile = store.thumbnailFile(meta.id)
        val bmp = loadCachedThumbnail(meta.id, thumbFile)
        val thumbHeightPx = context.dp(CARD_THUMB_HEIGHT_DP)
        if (bmp != null) {
            thumbWrap.addView(ImageView(context).apply {
                setImageBitmap(bmp)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(context.dp(4), context.dp(4), context.dp(4), context.dp(4))
            }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, thumbHeightPx))
        } else {
            thumbWrap.addView(TextView(context).apply {
                text = if (meta.strokeCount == 0) "Blank canvas" else "${meta.strokeCount} strokes"
                textSize = 12.5f
                setTextColor(context.getColor(R.color.editor_secondary))
                gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, thumbHeightPx))
        }
        if (isCurrent) {
            val openBadge = TextView(context).apply {
                text = "Open"
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = context.dp(5).toFloat()
                    setColor(context.getColor(R.color.editor_ink))
                }
                setPadding(context.dp(6), context.dp(2), context.dp(6), context.dp(2))
            }
            thumbWrap.addView(openBadge, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ).apply {
                marginStart = context.dp(6)
                topMargin = context.dp(6)
            })
        }
        card.addView(thumbWrap, LayoutParams(LayoutParams.MATCH_PARENT, thumbHeightPx))
        card.addView(context.einkDivider(), LayoutParams(LayoutParams.MATCH_PARENT, context.dp(1.5f).coerceAtLeast(2)))

        val footer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(10), context.dp(8), context.dp(4), context.dp(8))
        }
        val textCol = LinearLayout(context).apply { orientation = VERTICAL }
        textCol.addView(TextView(context).apply {
            text = meta.title
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(context.getColor(R.color.editor_ink))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val sub = buildString {
            if (selectedFilter == Filter.All && meta.folder.isNotEmpty()) {
                append(meta.folder); append(" · ")
            }
            append(if (meta.strokeCount == 1) "1 stroke" else "${meta.strokeCount} strokes")
            append(" · ")
            append(formatRelativeTime(meta.updatedAtMs))
        }
        textCol.addView(TextView(context).apply {
            text = sub
            textSize = 11.5f
            setTextColor(context.getColor(R.color.editor_secondary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        footer.addView(textCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        val moreBtn = ImageButton(context).apply {
            contentDescription = "Sketch actions"
            setImageResource(R.drawable.ic_more)
            setColorFilter(context.getColor(R.color.editor_ink))
            setBackgroundResource(R.drawable.editor_action_background)
            stateListAnimator = null
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(context.dp(6), context.dp(6), context.dp(6), context.dp(6))
            setOnClickListener { callbacks.onSketchActionsRequested(meta) }
        }
        footer.addView(moreBtn, LayoutParams(context.dp(34), context.dp(34)))
        card.addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        return card
    }

    private fun loadCachedThumbnail(id: String, thumbFile: java.io.File): Bitmap? {
        if (!thumbFile.exists()) {
            thumbCache.remove(id)
            thumbMtimes.remove(id)
            return null
        }
        val mtime = thumbFile.lastModified()
        val cached = thumbCache.get(id)
        if (cached != null && thumbMtimes[id] == mtime && !cached.isRecycled) {
            return cached
        }
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val decoded = runCatching { BitmapFactory.decodeFile(thumbFile.absolutePath, opts) }.getOrNull()
        if (decoded != null) {
            thumbMtimes[id] = mtime
            thumbCache.put(id, decoded)
        } else {
            thumbCache.remove(id)
            thumbMtimes.remove(id)
        }
        return decoded
    }

    private fun sectionLabel(label: String): TextView = TextView(context).apply {
        text = label
        textSize = 11.5f
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
        setTextColor(context.getColor(R.color.editor_secondary))
    }

    private fun pillButton(label: String, primary: Boolean = false, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(if (primary) Color.WHITE else context.getColor(R.color.editor_ink))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dp(8).toFloat()
            setColor(if (primary) context.getColor(R.color.editor_ink) else Color.WHITE)
            setStroke(context.dp(1.8f).coerceAtLeast(2), context.getColor(R.color.editor_ink))
        }
        setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun formatRelativeTime(ts: Long): String {
        val diff = (System.currentTimeMillis() - ts).coerceAtLeast(0L)
        val mins = diff / 60_000L
        val hours = mins / 60L
        val days = hours / 24L
        return when {
            mins < 1 -> "Just now"
            mins < 60 -> "${mins}m ago"
            hours < 24 -> "${hours}h ago"
            days < 7 -> "${days}d ago"
            else -> android.text.format.DateFormat.format("MMM d", ts).toString()
        }
    }

    companion object {
        private const val THUMB_CACHE_MAX_BYTES = 12 * 1024 * 1024
        private const val CARD_THUMB_HEIGHT_DP = 152
    }
}
