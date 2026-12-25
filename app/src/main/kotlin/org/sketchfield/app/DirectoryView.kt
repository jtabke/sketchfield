package org.sketchfield.app

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt
import org.sketchfield.platform.android.NotebookMeta
import org.sketchfield.platform.android.SqliteNotebookStore

/**
 * Full-screen E Ink Sketchbook Directory & Folder Browser.
 * Hosted directly inside [StudioActivity] so switching between Canvas and Directory has zero
 * Activity window-transition flash and preserves BOOX E Ink refresh discipline.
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
        fun onRenameNotebook(meta: NotebookMeta)
        fun onMoveNotebook(meta: NotebookMeta)
        fun onDuplicateNotebook(meta: NotebookMeta)
        fun onDeleteNotebook(meta: NotebookMeta)
        fun onRenameFolder(folderPath: String)
        fun onDeleteFolder(folderPath: String)
        fun onPulseView(view: View)
    }

    companion object {
        const val FILTER_ALL = "__ALL__"
        const val FILTER_UNFILED = ""
    }

    var selectedFilter: String = FILTER_ALL
        private set
    private var sortByName: Boolean = false
    private var activeNotebookId: String? = null

    private val headerSubTitle: TextView
    private val sortBtn: TextView
    private val resumeBtn: TextView
    private val folderTreeContainer: LinearLayout
    private val galleryContainer: LinearLayout

    init {
        orientation = VERTICAL
        setBackgroundColor(context.getColor(R.color.editor_paper))
        isClickable = true

        // ── Top Bar ───────────────────────────────────────────────────────────
        val topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(4), dp(12), dp(4))
            setBackgroundColor(context.getColor(R.color.editor_paper))
        }

        val titleCol = LinearLayout(context).apply { orientation = VERTICAL }
        titleCol.addView(TextView(context).apply {
            text = "Sketchfield"
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(context.getColor(R.color.editor_ink))
        })
        headerSubTitle = TextView(context).apply {
            text = "All Sketches"
            textSize = 11.5f
            setTextColor(context.getColor(R.color.editor_disabled))
        }
        titleCol.addView(headerSubTitle)
        topBar.addView(titleCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        sortBtn = pillButton("Recent") {
            sortByName = !sortByName
            refresh(activeNotebookId)
            callbacks.onPulseView(this)
        }
        topBar.addView(sortBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) })

        val newFolderBtn = pillButton("+ Folder") {
            val parent = if (selectedFilter == FILTER_ALL || selectedFilter == FILTER_UNFILED) "" else selectedFilter
            callbacks.onCreateFolder(parent)
        }
        topBar.addView(newFolderBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) })

        val newSketchBtn = pillButton("+ New sketch", primary = true) {
            val targetFolder = if (selectedFilter == FILTER_ALL || selectedFilter == FILTER_UNFILED) "" else selectedFilter
            callbacks.onCreateNotebook(targetFolder)
        }
        topBar.addView(newSketchBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(8) })

        resumeBtn = pillButton("Canvas →") { callbacks.onResumeCurrent() }
        topBar.addView(resumeBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)))

        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(56)))
        addView(dividerView(), LayoutParams(LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))

        // ── Split Body: Folder Tree (Left) + Sketch Gallery Grid (Right) ──────
        val body = LinearLayout(context).apply { orientation = HORIZONTAL }

        folderTreeContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(10), dp(12), dp(10), dp(16))
        }
        val folderScroll = einkScroll().apply {
            addView(folderTreeContainer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        body.addView(folderScroll, LayoutParams(dp(206), LayoutParams.MATCH_PARENT))
        body.addView(dividerView(), LayoutParams(dp(1).coerceAtLeast(1), LayoutParams.MATCH_PARENT))

        galleryContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }
        val galleryScroll = einkScroll().apply {
            addView(galleryContainer, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        body.addView(galleryScroll, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))

        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun selectFolder(filter: String, activeId: String?) {
        selectedFilter = filter
        refresh(activeId)
    }

    fun refresh(activeId: String?) {
        activeNotebookId = activeId
        resumeBtn.visibility = if (activeId != null) VISIBLE else GONE
        sortBtn.text = if (sortByName) "A–Z" else "Recent"

        val allNotebooks = store.listNotebooks(sortByName = sortByName)
        val folders = store.listFolders()
        if (selectedFilter != FILTER_ALL && selectedFilter != FILTER_UNFILED && selectedFilter !in folders) {
            selectedFilter = FILTER_ALL
        }

        headerSubTitle.text = when (selectedFilter) {
            FILTER_ALL -> "All Sketches · ${allNotebooks.size}"
            FILTER_UNFILED -> "Unfiled · ${allNotebooks.count { it.folder.isEmpty() }}"
            else -> "$selectedFilter · ${allNotebooks.count { it.folder == selectedFilter || it.folder.startsWith("$selectedFilter/") }}"
        }

        // ── Build Folder Tree ─────────────────────────────────────────────────
        folderTreeContainer.removeAllViews()
        folderTreeContainer.addView(sectionLabel("FOLDERS"))

        fun addFolderRow(label: String, count: Int, filterKey: String, indentLevel: Int = 0, manageablePath: String? = null) {
            val active = selectedFilter == filterKey
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.editor_pill_background)
                isSelected = active
                isActivated = active
                setPadding(dp(10 + indentLevel * 12), dp(6), dp(4), dp(6))
                setOnClickListener {
                    selectedFilter = filterKey
                    refresh(activeNotebookId)
                    callbacks.onPulseView(this@DirectoryView)
                }
            }
            val icon = ImageView(context).apply {
                setImageResource(R.drawable.ic_folder)
                setColorFilter(context.getColor(R.color.editor_ink))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }
            row.addView(icon, LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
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
                textSize = 11.5f
                setTextColor(context.getColor(R.color.editor_disabled))
                setPadding(dp(4), 0, dp(4), 0)
            })
            if (manageablePath != null) {
                val more = ImageButton(context).apply {
                    contentDescription = "Folder actions"
                    setImageResource(R.drawable.ic_more)
                    setColorFilter(context.getColor(R.color.editor_ink))
                    setBackgroundResource(R.drawable.editor_action_background)
                    stateListAnimator = null
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    setOnClickListener { showFolderActionsMenu(manageablePath) }
                }
                row.addView(more, LayoutParams(dp(28), dp(28)))
            }
            folderTreeContainer.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, dp(38)).apply { bottomMargin = dp(4) })
        }

        addFolderRow("All Sketches", allNotebooks.size, FILTER_ALL)
        addFolderRow("Unfiled", allNotebooks.count { it.folder.isEmpty() }, FILTER_UNFILED)

        if (folders.isNotEmpty()) {
            folderTreeContainer.addView(dividerView(), LayoutParams(LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)).apply {
                topMargin = dp(6); bottomMargin = dp(8)
            })
            for (folder in folders) {
                val parts = folder.split('/')
                val depth = (parts.size - 1).coerceAtMost(3)
                val leaf = parts.last()
                val count = allNotebooks.count { it.folder == folder || it.folder.startsWith("$folder/") }
                addFolderRow(leaf, count, folder, indentLevel = depth, manageablePath = folder)
            }
        }

        // ── Build Gallery Grid ────────────────────────────────────────────────
        galleryContainer.removeAllViews()
        val visible = when (selectedFilter) {
            FILTER_ALL -> allNotebooks
            FILTER_UNFILED -> allNotebooks.filter { it.folder.isEmpty() }
            else -> allNotebooks.filter { it.folder == selectedFilter || it.folder.startsWith("$selectedFilter/") }
        }

        if (visible.isEmpty()) {
            val emptyBox = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(64), dp(24), dp(64))
            }
            emptyBox.addView(TextView(context).apply {
                text = if (selectedFilter == FILTER_ALL) "No sketches yet" else "This folder is empty"
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(context.getColor(R.color.editor_ink))
            })
            emptyBox.addView(TextView(context).apply {
                text = "Tap “+ New sketch” above to start drawing, or move an existing sketch here."
                textSize = 13f
                setTextColor(context.getColor(R.color.editor_disabled))
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(14))
            })
            emptyBox.addView(pillButton("+ New sketch here", primary = true) {
                val targetFolder = if (selectedFilter == FILTER_ALL || selectedFilter == FILTER_UNFILED) "" else selectedFilter
                callbacks.onCreateNotebook(targetFolder)
            }, LayoutParams(LayoutParams.WRAP_CONTENT, dp(40)))
            galleryContainer.addView(emptyBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            return
        }

        val cols = if (resources.displayMetrics.widthPixels / resources.displayMetrics.density >= 560f) 3 else 2
        var i = 0
        while (i < visible.size) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL }
            for (c in 0 until cols) {
                val idx = i + c
                if (idx < visible.size) {
                    val card = buildSketchCard(visible[idx])
                    row.addView(card, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (c > 0) marginStart = dp(12)
                    })
                } else {
                    row.addView(View(context), LayoutParams(0, 1, 1f).apply { if (c > 0) marginStart = dp(12) })
                }
            }
            galleryContainer.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) })
            i += cols
        }
    }

    private fun buildSketchCard(meta: NotebookMeta): View {
        val isCurrent = meta.id == activeNotebookId
        val card = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.WHITE)
                setStroke(
                    if (isCurrent) dp(2.2f).coerceAtLeast(3) else dp(1.1f).coerceAtLeast(1),
                    context.getColor(if (isCurrent) R.color.editor_ink else R.color.editor_divider),
                )
            }
            clipToOutline = true
            isClickable = true
            setOnClickListener { callbacks.onOpenNotebook(meta) }
        }

        // Thumbnail preview box
        val thumbWrap = FrameLayout(context).apply {
            setBackgroundColor(Color.rgb(250, 250, 250))
        }
        val thumbFile = store.thumbnailFile(meta.id)
        if (thumbFile.exists()) {
            val bmp = runCatching { BitmapFactory.decodeFile(thumbFile.absolutePath) }.getOrNull()
            if (bmp != null) {
                thumbWrap.addView(ImageView(context).apply {
                    setImageBitmap(bmp)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(148)))
            } else {
                addEmptyThumbHint(thumbWrap, meta)
            }
        } else {
            addEmptyThumbHint(thumbWrap, meta)
        }
        card.addView(thumbWrap, LayoutParams(LayoutParams.MATCH_PARENT, dp(148)))
        card.addView(dividerView(), LayoutParams(LayoutParams.MATCH_PARENT, dp(1).coerceAtLeast(1)))

        // Footer with title, metadata, and ⋯ menu
        val footer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(4), dp(8))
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
            if (selectedFilter == FILTER_ALL && meta.folder.isNotEmpty()) {
                append(meta.folder); append(" · ")
            }
            append(if (meta.strokeCount == 1) "1 stroke" else "${meta.strokeCount} strokes")
            append(" · ")
            append(formatRelativeTime(meta.updatedAtMs))
        }
        textCol.addView(TextView(context).apply {
            text = sub
            textSize = 11f
            setTextColor(context.getColor(R.color.editor_disabled))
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
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setOnClickListener { showSketchActionsDialog(meta) }
        }
        footer.addView(moreBtn, LayoutParams(dp(34), dp(34)))
        card.addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        return card
    }

    private fun addEmptyThumbHint(wrap: FrameLayout, meta: NotebookMeta) {
        wrap.addView(TextView(context).apply {
            text = if (meta.strokeCount == 0) "Blank canvas" else "${meta.strokeCount} strokes"
            textSize = 12f
            setTextColor(context.getColor(R.color.editor_disabled))
            gravity = Gravity.CENTER
        }, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(148)))
    }

    private fun showSketchActionsDialog(meta: NotebookMeta) {
        // Delegate clean actions to callbacks via StudioActivity's OverlayHost!
        onSketchActionsRequested?.invoke(meta)
    }

    private fun showFolderActionsMenu(folderPath: String) {
        onFolderActionsRequested?.invoke(folderPath)
    }

    var onSketchActionsRequested: ((NotebookMeta) -> Unit)? = null
    var onFolderActionsRequested: ((String) -> Unit)? = null

    private fun einkScroll(): ScrollView = object : ScrollView(context) {
        override fun shouldDelayChildPressedState(): Boolean = false
    }.apply {
        overScrollMode = OVER_SCROLL_NEVER
        isScrollbarFadingEnabled = false
    }

    private fun sectionLabel(label: String): TextView = TextView(context).apply {
        text = label
        textSize = 11f
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = 0.08f
        setTextColor(context.getColor(R.color.editor_disabled))
        setPadding(dp(6), dp(2), dp(6), dp(8))
    }

    private fun pillButton(label: String, primary: Boolean = false, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(if (primary) Color.WHITE else context.getColor(R.color.editor_ink))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(if (primary) context.getColor(R.color.editor_ink) else Color.WHITE)
            setStroke(dp(1.2f).coerceAtLeast(1), context.getColor(R.color.editor_ink))
        }
        setPadding(dp(12), dp(6), dp(12), dp(6))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun dividerView(): View = View(context).apply {
        setBackgroundColor(context.getColor(R.color.editor_divider))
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

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()
}
