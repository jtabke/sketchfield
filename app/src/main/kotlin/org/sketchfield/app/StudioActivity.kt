package org.sketchfield.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.sketchfield.platform.android.NotebookMeta
import org.sketchfield.platform.android.SqliteNotebookStore
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.Layer
import org.sketchfield.v2.export.V2SvgExport
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.PressureFeel
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusProfile
import org.sketchfield.v2.ink.StylusCalibration
import org.sketchfield.v2.tools.ShapeKind
import org.sketchfield.v2.tools.SymmetryGuide
import org.sketchfield.v2.tools.ToolState

/**
 * Sketchfield Product Sketching Studio (v2).
 * Polished monochrome E Ink UI with Geist typography, crisp vector icons, zero nested PopupWindows,
 * cached zero-lag left tool rail, Focus mode, two-finger canvas spin + 90° snap, Lasso selection pill,
 * Shape tool, Floating Ruler, Symmetry Mirror, Isometric 30° paper, and PNG/SVG export.
 */
class StudioActivity : Activity() {

    private lateinit var store: SqliteNotebookStore
    private lateinit var canvasView: SketchCanvasView
    private lateinit var directoryView: DirectoryView
    private lateinit var overlayHost: OverlayHost
    private lateinit var topBar: LinearLayout
    private lateinit var topDivider: View
    private lateinit var workspace: LinearLayout
    private lateinit var leftRail: View
    private lateinit var railDivider: View
    private lateinit var focusExitBtn: ImageButton
    private lateinit var selectionBar: LinearLayout
    private lateinit var titleButton: TextView
    private lateinit var folderSubLabel: TextView
    private lateinit var zoomHudPill: TextView
    private lateinit var undoBtn: ImageButton
    private lateinit var redoBtn: ImageButton
    private lateinit var layersBadge: TextView
    private lateinit var brushButtons: Map<ProductBrush, ImageButton>
    private lateinit var eraserBtn: ImageButton
    private lateinit var lassoBtn: ImageButton
    private lateinit var shapeBtn: ImageButton
    private lateinit var textBtn: ImageButton
    private lateinit var quickColorBtns: List<ImageButton>

    private val saveExecutor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("sketchfield-v2", Context.MODE_PRIVATE) }
    private var autosaveQueued = false
    private val autosaveRunnable = Runnable {
        autosaveQueued = false
        val id = currentNotebook?.id ?: return@Runnable
        val snap = canvasView.document.snapshot()
        saveExecutor.execute { runCatching { store.saveSnapshot(id, snap) } }
    }

    private var currentNotebook: NotebookMeta? = null
    private var directoryVisible = false
    private var focusMode = false
    private var railOnRight = false
    private val collapsedTreeFolders = HashSet<String>()
    private val brushColors = HashMap<ProductBrush, PaletteColor>()
    private val brushScales = HashMap<ProductBrush, Float>()
    private val brushSmooth = HashMap<ProductBrush, Float>()
    private val brushFlows = HashMap<ProductBrush, Float>()
    private var stylusProfile: StylusProfile = StylusProfile.DEFAULT

    // Cached rail button state so tapping a brush never rebuilds unchanged drawables (zero UI lag!).
    private data class BrushVisualKey(val brush: ProductBrush, val color: PaletteColor, val selected: Boolean)
    private val lastBrushKey = HashMap<ProductBrush, BrushVisualKey>()
    private val cachedBrushDrawables = HashMap<BrushVisualKey, Drawable>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SqliteNotebookStore(this)
        loadBrushPrefs()
        railOnRight = prefs.getBoolean("rail_right", false)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }

        // Full-bleed canvas fills 100% behind floating toolbars so toggling Focus mode or swapping
        // rail sides NEVER shifts or resizes the canvas — it simply uncovers the area behind chrome!
        val canvasStage = FrameLayout(this)
        canvasView = SketchCanvasView(this, createFastInkBridge()).apply {
            rotationLocked = prefs.getBoolean("rotation_locked", false)
            shapeRecognition = prefs.getBoolean("shape_recognition", true)
            onDocumentMutated = {
                syncHeaderButtons()
                scheduleAutosave()
            }
            onCameraChanged = {
                syncZoomHud()
                if (hasSelection) syncSelectionBar()
            }
            onSelectionChanged = { syncSelectionBar() }
            onTwoFingerUndo = { performUndo() }
            onThreeFingerRedo = { performRedo() }
            onTextTap = { wx, wy ->
                showPromptOverlay("Add annotation", "") { body ->
                    val worldFont = (22.0 / camera.scale.coerceAtLeast(0.05)).toFloat().coerceIn(2f, 400f)
                    if (document.addText(wx, wy, body, worldFont, toolState.color) != null) {
                        notifyExternalEdit()
                    }
                    overlayHost.dismiss()
                }
            }
        }
        canvasStage.addView(canvasView, FrameLayout.LayoutParams(-1, -1))

        // Floating Selection Action Pill (anchored near selected strokes when Lasso selects)
        selectionBar = buildSelectionBar()
        canvasStage.addView(selectionBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        root.addView(canvasStage, FrameLayout.LayoutParams(-1, -1))

        // Floating chrome overlay (top bar + side tool rail; transparent non-clickable open center)
        val chromeShell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        topBar = buildTopBar().apply { isClickable = true }
        topDivider = divider()
        chromeShell.addView(topBar, LinearLayout.LayoutParams(-1, dp(50)))
        chromeShell.addView(topDivider, LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)))

        workspace = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        leftRail = buildToolRail().apply { isClickable = true }
        railDivider = divider()
        assembleWorkspace()
        chromeShell.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(chromeShell, FrameLayout.LayoutParams(-1, -1))

        // Floating Focus-mode exit button (visible only in Focus mode)
        focusExitBtn = iconActionButton(R.drawable.ic_focus_exit, "Exit focus mode") { toggleFocusMode(false) }.apply {
            background = ContextCompatPill(selected = false)
            visibility = View.GONE
        }
        root.addView(focusExitBtn, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(10); marginEnd = dp(10)
        })

        // Full-screen Sketchbook Directory & Folder Browser (zero window-transition flash!)
        directoryView = DirectoryView(this, store, object : DirectoryView.Callbacks {
            override fun onOpenNotebook(meta: NotebookMeta) {
                if (meta.id != currentNotebook?.id) {
                    flushSaveSync()
                    saveThumbnailForCurrent()
                    openNotebook(meta)
                }
                hideDirectory()
            }
            override fun onResumeCurrent() {
                hideDirectory()
            }
            override fun onCreateNotebook(folder: String) {
                val count = store.listNotebooks().size
                showPromptOverlay("New sketch", "Product Study ${count + 1}") { name ->
                    flushSaveSync()
                    saveThumbnailForCurrent()
                    val created = store.createNotebook(name, folder)
                    openNotebook(created)
                    overlayHost.dismiss()
                    hideDirectory()
                }
            }
            override fun onCreateFolder(parentFolder: String) {
                val title = if (parentFolder.isEmpty()) "New folder" else "New subfolder in $parentFolder"
                showPromptOverlay(title, "", selectAll = false) { name ->
                    val cleanLeaf = name.replace("/", " ").trim()
                    if (cleanLeaf.isNotEmpty()) {
                        val fullPath = if (parentFolder.isEmpty()) cleanLeaf else "$parentFolder/$cleanLeaf"
                        val created = store.createFolder(fullPath)
                        overlayHost.dismiss()
                        if (created != null) {
                            directoryView.selectFolder(created, currentNotebook?.id)
                            canvasView.pulseUiView(directoryView)
                        }
                    }
                }
            }
            override fun onRenameNotebook(meta: NotebookMeta) {
                showPromptOverlay("Rename sketch", meta.title) { newName ->
                    store.renameNotebook(meta.id, newName)
                    if (meta.id == currentNotebook?.id) {
                        currentNotebook = currentNotebook?.copy(title = newName)
                        syncTitleDisplay()
                    }
                    overlayHost.dismiss()
                    directoryView.refresh(currentNotebook?.id)
                    canvasView.pulseUiView(directoryView)
                }
            }
            override fun onMoveNotebook(meta: NotebookMeta) {
                showMoveToFolderOverlay(meta) {
                    directoryView.refresh(currentNotebook?.id)
                    canvasView.pulseUiView(directoryView)
                }
            }
            override fun onDuplicateNotebook(meta: NotebookMeta) {
                if (meta.id == currentNotebook?.id) {
                    flushSaveSync()
                    saveThumbnailForCurrent()
                }
                store.duplicateNotebook(meta)
                directoryView.refresh(currentNotebook?.id)
                canvasView.pulseUiView(directoryView)
                Toast.makeText(this@StudioActivity, "Duplicated sketch", Toast.LENGTH_SHORT).show()
            }
            override fun onDeleteNotebook(meta: NotebookMeta) {
                val deletingCurrent = meta.id == currentNotebook?.id
                store.deleteNotebook(meta.id)
                if (deletingCurrent) {
                    val remaining = store.listNotebooks()
                    val next = remaining.firstOrNull() ?: store.createNotebook("Product Sketch 1")
                    openNotebook(next)
                }
                directoryView.refresh(currentNotebook?.id)
                canvasView.pulseUiView(directoryView)
            }
            override fun onRenameFolder(folderPath: String) {
                showPromptOverlay("Rename folder", folderPath) { newPath ->
                    val renamed = store.renameFolder(folderPath, newPath)
                    if (renamed != null) {
                        syncCurrentNotebookFromStore()
                        overlayHost.dismiss()
                        directoryView.selectFolder(renamed, currentNotebook?.id)
                        canvasView.pulseUiView(directoryView)
                    }
                }
            }
            override fun onDeleteFolder(folderPath: String) {
                store.deleteFolder(folderPath)
                syncCurrentNotebookFromStore()
                directoryView.selectFolder(DirectoryView.FILTER_ALL, currentNotebook?.id)
                canvasView.pulseUiView(directoryView)
                Toast.makeText(this@StudioActivity, "Folder removed · sketches kept", Toast.LENGTH_SHORT).show()
            }
            override fun onPulseView(view: View) {
                canvasView.pulseUiView(view)
            }
        }).apply {
            visibility = View.GONE
            onSketchActionsRequested = { meta -> showDirectorySketchActionsOverlay(meta) }
            onFolderActionsRequested = { path -> showDirectoryFolderActionsOverlay(path) }
        }
        root.addView(directoryView, FrameLayout.LayoutParams(-1, -1))

        overlayHost = OverlayHost(this) { visible, dismissedRect ->
            if (!visible) hideKeyboard()
            if (visible) {
                canvasView.cancelTransientGestures()
                canvasView.onOverlayVisible(true)
                canvasView.pulseUiView(overlayHost)
            } else if (directoryVisible) {
                // Keep BOOX raw-ink paused while DirectoryView covers the canvas!
                canvasView.pulseUiView(directoryView)
            } else {
                canvasView.onOverlayVisible(false)
                if (dismissedRect != null) {
                    // Wipe only the dismissed popover's card region so zero border ghosting lingers on canvas.
                    val loc = IntArray(2)
                    canvasView.getLocationInWindow(loc)
                    val local = android.graphics.Rect(
                        dismissedRect.left - loc[0], dismissedRect.top - loc[1],
                        dismissedRect.right - loc[0], dismissedRect.bottom - loc[1],
                    )
                    if (local.intersect(0, 0, canvasView.width, canvasView.height)) {
                        canvasView.settleRegion(local)
                    }
                }
            }
        }
        root.addView(overlayHost, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        // Put surrounding UI chrome on fast BOOX BSR mode (replaces slow ~300 ms Regal on taps).
        canvasView.configureFastUiChrome(topBar)
        canvasView.configureFastUiChrome(leftRail)
        canvasView.configureFastUiChrome(selectionBar)
        canvasView.configureFastUiChrome(directoryView)
        canvasView.configureFastUiChrome(overlayHost)
        syncChromeInsets()

        applyInitialState()
        openLastOrCreateNotebook()
    }

    private fun assembleWorkspace() {
        workspace.removeAllViews()
        val openCenter = View(this) // Transparent non-clickable spacer letting touches reach canvasStage!
        if (railOnRight) {
            workspace.addView(openCenter, LinearLayout.LayoutParams(0, -1, 1f))
            workspace.addView(railDivider, LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), -1))
            workspace.addView(leftRail, LinearLayout.LayoutParams(dp(58), -1))
        } else {
            workspace.addView(leftRail, LinearLayout.LayoutParams(dp(58), -1))
            workspace.addView(railDivider, LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), -1))
            workspace.addView(openCenter, LinearLayout.LayoutParams(0, -1, 1f))
        }
    }

    private fun syncChromeInsets() {
        val insets = if (focusMode) {
            android.graphics.Rect(0, 0, 0, 0)
        } else {
            val railW = dp(59)
            val topH = dp(51)
            android.graphics.Rect(
                if (railOnRight) 0 else railW,
                topH,
                if (railOnRight) railW else 0,
                0,
            )
        }
        canvasView.setChromeInsets(insets)
    }

    override fun onResume() {
        super.onResume()
        canvasView.onHostResumed(true)
    }

    override fun onPause() {
        canvasView.onHostResumed(false)
        flushSaveSync()
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (overlayHost.dismiss()) return
        if (directoryVisible) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
            return
        }
        if (focusMode) { toggleFocusMode(false); return }
        if (canvasView.hasSelection) { canvasView.clearSelection(); return }
        showDirectory()
    }

    override fun onDestroy() {
        canvasView.removeCallbacks(autosaveRunnable)
        canvasView.releaseResources()
        saveExecutor.shutdown()
        store.close()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT_PNG -> exportPng(uri)
            REQ_EXPORT_SVG -> exportSvg(uri)
        }
    }

    // ── Top Chrome Bar (Polished Monochrome Vector Icons) ─────────────────────

    private fun buildTopBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(getColor(R.color.editor_paper))
        setPadding(dp(8), dp(2), dp(6), dp(2))

        val backToDirBtn = iconActionButton(R.drawable.ic_back, "Back to directory") { showDirectory() }
        addView(backToDirBtn, LinearLayout.LayoutParams(dp(40), dp(42)))

        val folderTreeBtn = iconActionButton(R.drawable.ic_folder, "Folder tree & quick switch") { showQuickFolderTreeOverlay() }
        addView(folderTreeBtn, LinearLayout.LayoutParams(dp(40), dp(42)))

        // Tapping the canvas name immediately opens the Rename dialog with soft keyboard ready.
        val titleWrap = LinearLayout(this@StudioActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.editor_action_background)
            setPadding(dp(6), dp(2), dp(8), dp(2))
            isClickable = true
            contentDescription = "Tap to rename sketch"
            setOnClickListener { renameCurrentNotebook() }
        }
        titleButton = TextView(this@StudioActivity).apply {
            text = "Sketch"
            textSize = 15f
            setTextColor(getColor(R.color.editor_ink))
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        folderSubLabel = TextView(this@StudioActivity).apply {
            text = ""
            textSize = 10.5f
            setTextColor(getColor(R.color.editor_disabled))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        titleWrap.addView(titleButton, LinearLayout.LayoutParams(-1, -2))
        titleWrap.addView(folderSubLabel, LinearLayout.LayoutParams(-1, -2))
        addView(titleWrap, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(4) })

        // Compact Zoom + Rotation HUD pill (tap toggles 100% / Fit to sketch)
        zoomHudPill = TextView(this@StudioActivity).apply {
            text = "100%"
            textSize = 12f
            setTextColor(getColor(R.color.editor_ink))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.editor_pill_background)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                if (kotlin.math.abs(canvasView.camera.scale - 1.0) > 0.02 ||
                    kotlin.math.abs(canvasView.camera.angleRad) > 0.01
                ) {
                    canvasView.resetZoomAndRotation()
                } else {
                    canvasView.fitToContent()
                }
            }
        }
        addView(zoomHudPill, LinearLayout.LayoutParams(-2, dp(32)).apply { marginEnd = dp(4) })

        addView(vSep(), LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(22)).apply { marginHorizontal(dp(3)) })

        undoBtn = iconActionButton(R.drawable.ic_undo, "Undo") { performUndo() }
        redoBtn = iconActionButton(R.drawable.ic_redo, "Redo") { performRedo() }
        addView(undoBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        addView(redoBtn, LinearLayout.LayoutParams(dp(42), dp(42)))

        addView(vSep(), LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(22)).apply { marginHorizontal(dp(3)) })

        // Layers button with count badge
        val layersWrap = FrameLayout(this@StudioActivity)
        val layersIcon = iconActionButton(R.drawable.ic_layers, "Layers") { showLayersOverlay() }
        layersBadge = TextView(this@StudioActivity).apply {
            text = "1"
            textSize = 9.5f
            setTextColor(getColor(R.color.editor_ink))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.editor_pill_background)
            setPadding(dp(4), 0, dp(4), 0)
            visibility = View.GONE
        }
        layersWrap.addView(layersIcon, FrameLayout.LayoutParams(dp(42), dp(42)))
        layersWrap.addView(layersBadge, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = dp(3); marginEnd = dp(2)
        })
        addView(layersWrap, LinearLayout.LayoutParams(dp(42), dp(42)))

        val refreshBtn = iconActionButton(R.drawable.ic_refresh, "Refresh E Ink") { canvasView.fullRefresh() }
        val focusBtn = iconActionButton(R.drawable.ic_focus, "Focus mode") { toggleFocusMode(true) }
        val moreBtn = iconActionButton(R.drawable.ic_more, "Guides, Paper & Export") { showOverflowOverlay() }
        addView(refreshBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        addView(focusBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        addView(moreBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
    }

    // ── Left Product-Sketching Rail ───────────────────────────────────────────

    private fun buildToolRail(): View = object : ScrollView(this) {
        // Eliminate Android's 100 ms ScrollView tap-timeout delay on rail brush/color clicks!
        override fun shouldDelayChildPressedState(): Boolean = false
    }.apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        setBackgroundColor(getColor(R.color.editor_paper))

        val col = LinearLayout(this@StudioActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(6), dp(4), dp(12))
        }

        val map = LinkedHashMap<ProductBrush, ImageButton>()
        for (brush in ProductBrush.entries) {
            val btn = ImageButton(this@StudioActivity).apply {
                contentDescription = "${brush.displayName}: ${brush.roleLabel}"
                setBackgroundResource(R.drawable.editor_action_background)
                stateListAnimator = null
                scaleType = ImageView.ScaleType.CENTER
                setPadding(0, 0, 0, 0)
                setOnClickListener { onBrushTapped(brush) }
            }
            map[brush] = btn
            col.addView(btn, LinearLayout.LayoutParams(dp(50), dp(46)).apply { bottomMargin = dp(2) })
        }
        brushButtons = map

        col.addView(divider(), LinearLayout.LayoutParams(dp(30), dp(1).coerceAtLeast(1)).apply {
            topMargin = dp(4); bottomMargin = dp(4)
        })

        eraserBtn = railToolButton(R.drawable.ic_eraser, "Eraser") {
            canvasView.mode = if (canvasView.mode == EditorMode.ERASER) EditorMode.DRAW else EditorMode.ERASER
            canvasView.toolState = canvasView.toolState.copy(eraserMode = canvasView.mode == EditorMode.ERASER)
            syncRailVisuals()
            canvasView.pulseUiView(leftRail)
        }
        lassoBtn = railToolButton(R.drawable.ic_lasso, "Lasso select") {
            canvasView.mode = if (canvasView.mode == EditorMode.LASSO) EditorMode.DRAW else EditorMode.LASSO
            canvasView.toolState = canvasView.toolState.copy(eraserMode = false)
            syncRailVisuals()
            canvasView.pulseUiView(leftRail)
        }
        shapeBtn = railToolButton(R.drawable.ic_line, "Shapes") {
            if (canvasView.mode == EditorMode.SHAPE) {
                showShapePickerOverlay()
            } else {
                canvasView.mode = EditorMode.SHAPE
                canvasView.toolState = canvasView.toolState.copy(eraserMode = false)
                syncRailVisuals()
                canvasView.pulseUiView(leftRail)
            }
        }
        textBtn = railToolButton(R.drawable.ic_text, "Text callout") {
            canvasView.mode = if (canvasView.mode == EditorMode.TEXT) EditorMode.DRAW else EditorMode.TEXT
            canvasView.toolState = canvasView.toolState.copy(eraserMode = false)
            syncRailVisuals()
            canvasView.pulseUiView(leftRail)
        }

        listOf(eraserBtn, lassoBtn, shapeBtn, textBtn).forEach {
            col.addView(it, LinearLayout.LayoutParams(dp(46), dp(40)).apply { bottomMargin = dp(2) })
        }

        col.addView(divider(), LinearLayout.LayoutParams(dp(30), dp(1).coerceAtLeast(1)).apply {
            topMargin = dp(4); bottomMargin = dp(6)
        })

        val quickBtns = ArrayList<ImageButton>(PaletteColor.quickDefaults.size)
        PaletteColor.quickDefaults.forEachIndexed { idx, color ->
            if (idx == 4) {
                col.addView(divider(), LinearLayout.LayoutParams(dp(24), dp(1).coerceAtLeast(1)).apply {
                    topMargin = dp(3); bottomMargin = dp(5)
                })
            }
            val btn = ImageButton(this@StudioActivity).apply {
                contentDescription = color.label
                setBackgroundResource(R.drawable.editor_action_background)
                stateListAnimator = null
                scaleType = ImageView.ScaleType.CENTER
                setPadding(0, 0, 0, 0)
                setImageDrawable(colorSwatch(color, dp(20)))
                setOnClickListener {
                    val cur = canvasView.toolState
                    if (canvasView.mode != EditorMode.ERASER && !cur.eraserMode && cur.color == color) {
                        showBrushTuneOverlay()
                    } else {
                        selectColor(color)
                    }
                }
            }
            quickBtns.add(btn)
            col.addView(btn, LinearLayout.LayoutParams(dp(42), dp(34)).apply { bottomMargin = dp(3) })
        }
        quickColorBtns = quickBtns

        addView(col, FrameLayout.LayoutParams(-1, -2))
    }

    // ── Floating Selection Bar (Anchored Near Selection with Crisp Icons) ─────

    private fun buildSelectionBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = ContextCompatPill(selected = false)
        setPadding(dp(4), dp(3), dp(4), dp(3))
        visibility = View.GONE

        fun selBtn(iconRes: Int, label: String, onClick: () -> Unit) {
            val item = LinearLayout(this@StudioActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = label
                setBackgroundResource(R.drawable.editor_action_background)
                setPadding(dp(4), dp(3), dp(4), dp(3))
                isClickable = true
                setOnClickListener { onClick() }
            }
            item.addView(ImageView(this@StudioActivity).apply {
                setImageResource(iconRes)
                setColorFilter(getColor(R.color.editor_ink))
                scaleType = ImageView.ScaleType.CENTER_INSIDE
            }, LinearLayout.LayoutParams(dp(19), dp(19)))
            item.addView(TextView(this@StudioActivity).apply {
                text = label
                textSize = 8.5f
                setTextColor(getColor(R.color.editor_ink))
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
            }, LinearLayout.LayoutParams(-2, -2))
            addView(item, LinearLayout.LayoutParams(dp(44), dp(40)))
        }

        selBtn(R.drawable.ic_sel_duplicate, "Dup") {
            val dup = canvasView.document.duplicateObjects(canvasView.selectedIds.toSet(), 24.0 / canvasView.camera.scale, 24.0 / canvasView.camera.scale)
            if (dup.isNotEmpty()) {
                canvasView.selectedIds.clear(); canvasView.selectedIds.addAll(dup)
                canvasView.notifyExternalEdit()
                syncSelectionBar()
            }
        }
        selBtn(R.drawable.ic_sel_rotate, "Rot") {
            val sb = canvasView.selectionBounds() ?: return@selBtn
            if (canvasView.document.transformObjects(canvasView.selectedIds.toSet(), 0.0, 0.0, (sb.left + sb.right) * 0.5, (sb.top + sb.bottom) * 0.5, 1.0, PI * 0.5)) {
                canvasView.notifyExternalEdit()
                syncSelectionBar()
            }
        }
        selBtn(R.drawable.ic_sel_scale_up, "Bigger") {
            val sb = canvasView.selectionBounds() ?: return@selBtn
            if (canvasView.document.transformObjects(canvasView.selectedIds.toSet(), 0.0, 0.0, (sb.left + sb.right) * 0.5, (sb.top + sb.bottom) * 0.5, 1.20, 0.0)) {
                canvasView.notifyExternalEdit()
                syncSelectionBar()
            }
        }
        selBtn(R.drawable.ic_sel_scale_down, "Smaller") {
            val sb = canvasView.selectionBounds() ?: return@selBtn
            if (canvasView.document.transformObjects(canvasView.selectedIds.toSet(), 0.0, 0.0, (sb.left + sb.right) * 0.5, (sb.top + sb.bottom) * 0.5, 0.83, 0.0)) {
                canvasView.notifyExternalEdit()
                syncSelectionBar()
            }
        }
        selBtn(R.drawable.ic_sel_color, "Color") { showRecolorSelectionOverlay() }
        selBtn(R.drawable.ic_sel_front, "Front") {
            if (canvasView.document.reorderObjects(canvasView.selectedIds.toSet(), toFront = true)) canvasView.notifyExternalEdit()
        }
        addView(vSep(), LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(24)).apply { marginHorizontal(dp(2)) })
        selBtn(R.drawable.ic_trash, "Delete") {
            val ids = canvasView.selectedIds.toSet()
            canvasView.clearSelection()
            if (canvasView.document.removeObjects(ids)) canvasView.notifyExternalEdit()
        }
        selBtn(R.drawable.ic_sel_done, "Done") { canvasView.clearSelection() }
    }

    // ── Tool & State Sync (Zero-Lag Cached Rail Updates) ──────────────────────

    private fun loadBrushPrefs() {
        for (b in ProductBrush.entries) {
            val defColor = when (b) {
                ProductBrush.PENCIL -> PaletteColor.GRAY_DARK
                ProductBrush.MARKER -> PaletteColor.GRAY_LIGHT
                else -> PaletteColor.BLACK
            }
            val defSmooth = if (b == ProductBrush.PENCIL || b == ProductBrush.CONTOUR) 0.15f else 0f
            brushColors[b] = PaletteColor.decode(prefs.getInt("col_${b.wire}", defColor.wire))
            brushScales[b] = prefs.getFloat("scale_${b.wire}", b.defaultScale).coerceIn(0.35f, 5.0f)
            brushSmooth[b] = defSmooth
            brushFlows[b] = 1.0f
        }
        stylusProfile = StylusProfile(
            minForce = prefs.getFloat("stylus_min", StylusProfile.DEFAULT_MIN_FORCE),
            midForce = prefs.getFloat("stylus_mid", StylusProfile.DEFAULT_MID_FORCE),
            maxForce = prefs.getFloat("stylus_max", StylusProfile.DEFAULT_MAX_FORCE),
        )
    }

    private fun applyInitialState() {
        val brush = ProductBrush.decode(prefs.getInt("active_brush", ProductBrush.PENCIL.wire))
        val feel = PressureFeel.decode(prefs.getInt("pressure_feel", PressureFeel.BALANCED.wire))
        val tone = PaperTone.decode(prefs.getInt("paper_tone", PaperTone.WHITE.wire))
        val pattern = PaperPattern.decode(prefs.getInt("paper_pattern", PaperPattern.NONE.wire))
        canvasView.paperPattern = pattern
        canvasView.renderer.markerFlow = brushFlows[ProductBrush.MARKER] ?: 1.0f
        canvasView.renderer.pencilDensity = brushFlows[ProductBrush.PENCIL] ?: 1.0f
        canvasView.toolState = ToolState(
            brush = brush,
            color = brushColors[brush] ?: PaletteColor.BLACK,
            widthScale = brushScales[brush] ?: 1f,
            smoothing = brushSmooth[brush] ?: 0f,
            flow = brushFlows[brush] ?: 1f,
            pressureFeel = feel,
            stylusProfile = stylusProfile,
            paperTone = tone,
        )
        syncRailVisuals()
        syncHeaderButtons()
        syncZoomHud()
    }

    private fun onBrushTapped(brush: ProductBrush) {
        val cur = canvasView.toolState
        if (canvasView.mode == EditorMode.DRAW && !cur.eraserMode && cur.brush == brush) {
            showBrushTuneOverlay()
            return
        }
        canvasView.mode = EditorMode.DRAW
        canvasView.toolState = cur.copy(
            brush = brush,
            color = brushColors[brush] ?: PaletteColor.BLACK,
            widthScale = brushScales[brush] ?: 1f,
            smoothing = brushSmooth[brush] ?: 0f,
            flow = brushFlows[brush] ?: 1f,
            eraserMode = false,
        )
        syncRailVisuals()
        canvasView.pulseUiView(leftRail)
        prefs.edit().putInt("active_brush", brush.wire).apply()
    }

    private fun selectColor(color: PaletteColor) {
        val cur = canvasView.toolState
        brushColors[cur.brush] = color
        if (canvasView.mode == EditorMode.ERASER) canvasView.mode = EditorMode.DRAW
        canvasView.toolState = cur.copy(color = color, eraserMode = false)
        syncRailVisuals()
        canvasView.pulseUiView(leftRail)
        prefs.edit().putInt("col_${cur.brush.wire}", color.wire).apply()
    }

    private fun performUndo() {
        if (canvasView.document.undo()) canvasView.notifyExternalEdit()
    }

    private fun performRedo() {
        if (canvasView.document.redo()) canvasView.notifyExternalEdit()
    }

    private fun toggleFocusMode(enable: Boolean) {
        focusMode = enable
        val vis = if (enable) View.GONE else View.VISIBLE
        topBar.visibility = vis
        topDivider.visibility = vis
        leftRail.visibility = vis
        railDivider.visibility = vis
        focusExitBtn.visibility = if (enable) View.VISIBLE else View.GONE
        syncChromeInsets()
        if (canvasView.hasSelection) syncSelectionBar()
    }

    private fun syncRailVisuals() {
        val st = canvasView.toolState
        val m = canvasView.mode
        val drawing = m == EditorMode.DRAW && !st.eraserMode
        for ((brush, btn) in brushButtons) {
            val sel = drawing && st.brush == brush
            val col = brushColors[brush] ?: PaletteColor.BLACK
            val key = BrushVisualKey(brush, col, sel)
            if (lastBrushKey[brush] != key) {
                lastBrushKey[brush] = key
                btn.isSelected = sel
                btn.isActivated = sel
                btn.setImageDrawable(cachedBrushDrawables.getOrPut(key) { buildBrushBadge(brush, col, sel) })
            }
        }
        eraserBtn.markActive(m == EditorMode.ERASER || st.eraserMode)
        lassoBtn.markActive(m == EditorMode.LASSO)
        shapeBtn.markActive(m == EditorMode.SHAPE)
        textBtn.markActive(m == EditorMode.TEXT)

        PaletteColor.quickDefaults.forEachIndexed { idx, color ->
            quickColorBtns[idx].markActive(!st.eraserMode && st.color == color)
        }
    }

    private fun syncHeaderButtons() {
        val doc = canvasView.document
        undoBtn.isEnabled = doc.canUndo
        redoBtn.isEnabled = doc.canRedo
        if (doc.layers.size > 1) {
            layersBadge.text = doc.layers.size.toString()
            layersBadge.visibility = View.VISIBLE
        } else {
            layersBadge.visibility = View.GONE
        }
    }

    private fun syncZoomHud() {
        val pct = (canvasView.camera.scale * 100.0).roundToInt()
        val deg = (((Math.toDegrees(canvasView.camera.angleRad).roundToInt()) % 360) + 360) % 360
        val next = if (deg == 0) "$pct%" else "$pct% · ${deg}°"
        if (zoomHudPill.text != next) zoomHudPill.text = next
    }

    private fun syncSelectionBar() {
        val rect = canvasView.selectionScreenRect()
        if (!canvasView.hasSelection || rect == null) {
            selectionBar.visibility = View.GONE
            return
        }
        selectionBar.visibility = View.VISIBLE
        selectionBar.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val barW = selectionBar.measuredWidth
        val barH = selectionBar.measuredHeight
        val stageW = canvasView.width.coerceAtLeast(barW + dp(20))
        val stageH = canvasView.height.coerceAtLeast(barH + dp(20))
        val ins = canvasView.chromeInsets
        val pad = dp(10).toFloat()
        val gap = dp(14).toFloat()
        val minX = ins.left + pad
        val maxX = (stageW - ins.right - barW - pad).coerceAtLeast(minX)
        val minY = ins.top + pad
        val maxY = (stageH - ins.bottom - barH - pad).coerceAtLeast(minY)
        val desiredX = (rect.centerX() - barW * 0.5f).coerceIn(minX, maxX)
        val aboveY = rect.top - barH - gap
        val belowY = rect.bottom + gap
        val desiredY = when {
            aboveY >= minY -> aboveY
            belowY + barH <= stageH - ins.bottom - pad -> belowY
            else -> minY
        }.coerceIn(minY, maxY)
        selectionBar.translationX = desiredX
        selectionBar.translationY = desiredY
        canvasView.pulseUiView(selectionBar)
    }

    // ── Root Overlay Sheets (Zero PopupWindows -> Zero Crashes!) ──────────────

    private fun showBrushTuneOverlay() {
        val st = canvasView.toolState
        val brush = st.brush
        var curScale = st.widthScale
        var curColor = st.color

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Clean header strictly for the active brush
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "${brush.displayName}  ·  ${brush.roleLabel}"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.editor_ink))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(iconActionButton(R.drawable.ic_close, "Close") { overlayHost.dismiss() }, LinearLayout.LayoutParams(dp(34), dp(34)))
        box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })

        val previewView = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY }
        val sizeLabel = sectionHint("")
        val sizePresets = listOf("Fine" to 0.5f, "Med" to 1.0f, "Bold" to 2.2f, "XL" to 3.8f)
        val presetBtns = ArrayList<TextView>(4)
        lateinit var sizeSlider: SeekBar

        // Perceptual exponential mapping (0..40 -> 0.35x..5.0x) so both fine & bold strokes feel unmistakable.
        fun progressToScale(v: Int): Float {
            val frac = (v.coerceIn(0, 40)) / 40.0
            val raw = 0.35 * Math.pow(5.0 / 0.35, frac)
            return ((raw * 20.0).roundToInt() / 20.0).toFloat().coerceIn(0.35f, 5.0f)
        }
        fun scaleToProgress(s: Float): Int {
            val clamped = s.coerceIn(0.35f, 5.0f).toDouble()
            val frac = kotlin.math.ln(clamped / 0.35) / kotlin.math.ln(5.0 / 0.35)
            return (frac * 40.0).roundToInt().coerceIn(0, 40)
        }

        fun refreshPreview() {
            val midPx = brush.widthAt(0.55f, curScale)
            sizeLabel.text = "Size: ${"%.1f".format(midPx)} px (${"%.1f".format(curScale)}×)"
            previewView.background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(if (curColor == PaletteColor.WHITE) Color.rgb(206, 206, 206) else Color.WHITE)
                setStroke(dp(1).coerceAtLeast(1), getColor(R.color.editor_divider))
            }
            previewView.setImageDrawable(SquigglePreviewDrawable(brush, curColor, curScale))
            sizePresets.forEachIndexed { i, (_, presetScale) ->
                if (i < presetBtns.size) presetBtns[i].markActive(kotlin.math.abs(curScale - presetScale) / presetScale < 0.14f)
            }
        }

        fun applyScale(nextScale: Float, syncSlider: Boolean) {
            curScale = nextScale.coerceIn(0.35f, 5.0f)
            brushScales[brush] = curScale
            prefs.edit().putFloat("scale_${brush.wire}", curScale).apply()
            canvasView.toolState = canvasView.toolState.copy(widthScale = curScale)
            if (syncSlider) {
                sizeSlider.progress = scaleToProgress(curScale)
            }
            refreshPreview()
        }

        box.addView(sizeLabel)
        box.addView(previewView, LinearLayout.LayoutParams(-1, dp(56)).apply { bottomMargin = dp(6) })

        val sizeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sizePresets.forEachIndexed { idx, (label, presetScale) ->
            val btn = chipButton(label) { applyScale(presetScale, syncSlider = true) }.apply { textSize = 12f }
            presetBtns.add(btn)
            sizeRow.addView(btn, LinearLayout.LayoutParams(0, dp(34), 1f).apply { if (idx > 0) marginStart = dp(5) })
        }
        box.addView(sizeRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

        sizeSlider = einkSlider(max = 40, progress = scaleToProgress(curScale)) { v, fromUser ->
            curScale = progressToScale(v)
            refreshPreview()
            if (fromUser) {
                brushScales[brush] = curScale
                prefs.edit().putFloat("scale_${brush.wire}", curScale).apply()
                canvasView.toolState = canvasView.toolState.copy(widthScale = curScale)
            }
        }
        box.addView(sizeSlider, LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(8) })
        refreshPreview()

        val colorHeading = sectionHint("Color: ${curColor.label}")
        box.addView(colorHeading)
        for (group in listOf(PaletteColor.grayscaleRow, PaletteColor.coolRow, PaletteColor.warmRow, PaletteColor.earthRow)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in group) {
                val sw = ImageButton(this).apply {
                    contentDescription = c.label
                    setBackgroundResource(R.drawable.editor_action_background)
                    stateListAnimator = null
                    scaleType = ImageView.ScaleType.CENTER
                    markActive(c == curColor)
                    setImageDrawable(colorSwatch(c, dp(22)))
                    setOnClickListener {
                        curColor = c
                        colorHeading.text = "Color: ${c.label}"
                        selectColor(c)
                        refreshPreview()
                        overlayHost.dismiss()
                    }
                }
                row.addView(sw, LinearLayout.LayoutParams(dp(48), dp(44)).apply { marginEnd = dp(6) })
            }
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(3) })
        }

        val grav = (if (railOnRight) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
        overlayHost.showCard(box, gravity = grav, maxWidthDp = 320, marginStartDp = if (railOnRight) 12 else 66, marginEndDp = if (railOnRight) 66 else 12)
    }

    private fun showShapePickerOverlay() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(sheetTitle("Shape Tool"))
        for (kind in ShapeKind.entries) {
            val row = chipButton(kind.label) {
                canvasView.shapeKind = kind
                canvasView.mode = EditorMode.SHAPE
                syncRailVisuals()
                overlayHost.dismiss()
            }.apply {
                markActive(canvasView.shapeKind == kind)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }
            box.addView(row, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
        }
        box.addView(chipButton(if (canvasView.angleSnap) "15° Angle snap: ON" else "15° Angle snap: OFF") {
            canvasView.angleSnap = !canvasView.angleSnap
            showShapePickerOverlay()
        }.apply { markActive(canvasView.angleSnap) }, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(4) })

        val grav = (if (railOnRight) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
        overlayHost.showCard(box, gravity = grav, maxWidthDp = 240, marginStartDp = if (railOnRight) 12 else 66, marginEndDp = if (railOnRight) 66 else 12)
    }

    private fun showOverflowOverlay() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(sheetTitle("Guides, Paper & Export"))

        box.addView(sectionHint("Drafting guides"))
        box.addView(menuRow("Hold-to-Snap Shapes", if (canvasView.shapeRecognition) "On" else "Off", canvasView.shapeRecognition) {
            canvasView.shapeRecognition = !canvasView.shapeRecognition
            prefs.edit().putBoolean("shape_recognition", canvasView.shapeRecognition).apply()
            showOverflowOverlay()
        }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(5) })

        box.addView(menuRow("Floating Ruler", if (canvasView.ruler.visible) "Active" else "Off", canvasView.ruler.visible) {
            canvasView.toggleRuler()
            overlayHost.dismiss()
        }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(5) })

        box.addView(menuRow("Symmetry Mirror", canvasView.symmetry.mode.label, canvasView.symmetry.active) {
            showSymmetryOverlay()
        }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(5) })

        box.addView(menuRow("Paper Tone & Grid", "${canvasView.toolState.paperTone.label} · ${canvasView.paperPattern.label}", false) {
            showPaperOverlay()
        }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(8) })

        box.addView(sectionHint("Export"))
        val expRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        expRow.addView(chipButton("Export PNG") {
            overlayHost.dismiss()
            launchExport(REQ_EXPORT_PNG, "image/png", "${safeFileName()}.png")
        }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
        expRow.addView(chipButton("Export SVG") {
            overlayHost.dismiss()
            launchExport(REQ_EXPORT_SVG, "image/svg+xml", "${safeFileName()}.svg")
        }, LinearLayout.LayoutParams(0, dp(40), 1f))
        box.addView(expRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        box.addView(sectionHint("Workspace"))
        box.addView(menuRow("Canvas Rotation", if (canvasView.rotationLocked) "Locked" else "Two-finger spin", !canvasView.rotationLocked) {
            canvasView.rotationLocked = !canvasView.rotationLocked
            prefs.edit().putBoolean("rotation_locked", canvasView.rotationLocked).apply()
            showOverflowOverlay()
        }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(5) })

        box.addView(menuRow("Stylus & Pressure", "${canvasView.toolState.pressureFeel.label}${if (stylusProfile.isDefault) "" else " · Custom"}", !stylusProfile.isDefault) {
            showPenCalibrationOverlay()
        }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(5) })

        box.addView(menuRow("Tool Rail Side", if (railOnRight) "Right" else "Left", false) {
            railOnRight = !railOnRight
            prefs.edit().putBoolean("rail_right", railOnRight).apply()
            assembleWorkspace()
            syncChromeInsets()
            if (canvasView.hasSelection) syncSelectionBar()
            overlayHost.dismiss()
        }, LinearLayout.LayoutParams(-1, dp(42)))

        overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 320, marginTopDp = 54, marginEndDp = 10)
    }

    private fun showPenCalibrationOverlay() {
        var candidate: StylusProfile? = null
        var curFeel = canvasView.toolState.pressureFeel
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        box.addView(sheetTitle("Stylus & Pressure"))

        box.addView(sectionHint("Pressure curve"))
        val feelRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val feelBtns = ArrayList<TextView>(3)
        fun refreshFeel() {
            PressureFeel.entries.forEachIndexed { i, f -> feelBtns[i].markActive(f == curFeel) }
        }
        PressureFeel.entries.forEachIndexed { idx, f ->
            val b = chipButton(f.label) {
                curFeel = f
                prefs.edit().putInt("pressure_feel", f.wire).apply()
                canvasView.toolState = canvasView.toolState.copy(pressureFeel = f)
                refreshFeel()
            }
            feelBtns.add(b)
            feelRow.addView(b, LinearLayout.LayoutParams(0, dp(36), 1f).apply { if (idx > 0) marginStart = dp(6) })
        }
        refreshFeel()
        box.addView(feelRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        box.addView(sectionHint("Nib calibration"))
        val readout = TextView(this).apply {
            text = "Draw one smooth line below from feather-light to firm press."
            textSize = 13f
            setTextColor(getColor(R.color.editor_disabled))
            setPadding(0, dp(2), 0, dp(10))
        }
        box.addView(readout)

        val applyBtn = chipButton("Apply") {
            val fit = candidate ?: return@chipButton
            stylusProfile = fit
            prefs.edit()
                .putFloat("stylus_min", fit.minForce)
                .putFloat("stylus_mid", fit.midForce)
                .putFloat("stylus_max", fit.maxForce)
                .apply()
            canvasView.toolState = canvasView.toolState.copy(stylusProfile = fit)
            Toast.makeText(this, "Pen calibrated for all brushes", Toast.LENGTH_SHORT).show()
            overlayHost.dismiss()
        }.apply { isEnabled = false; markActive(true) }

        val pad = object : View(this) {
            private val xs = ArrayList<Float>(128)
            private val ys = ArrayList<Float>(128)
            private val ps = ArrayList<Float>(128)
            private var lastPadDrawMs = 0L
            private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = dp(1).toFloat()
                color = getColor(R.color.editor_divider)
            }
            private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = dp(11).toFloat()
                color = getColor(R.color.editor_disabled)
            }
            private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                color = getColor(R.color.editor_ink)
            }

            override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        xs.clear(); ys.clear(); ps.clear()
                        xs.add(event.x); ys.add(event.y); ps.add(event.pressure.coerceIn(0f, 1f))
                        lastPadDrawMs = android.os.SystemClock.uptimeMillis()
                        invalidate()
                        return true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        for (h in 0 until event.historySize) {
                            xs.add(event.getHistoricalX(h)); ys.add(event.getHistoricalY(h))
                            ps.add(event.getHistoricalPressure(h).coerceIn(0f, 1f))
                        }
                        xs.add(event.x); ys.add(event.y); ps.add(event.pressure.coerceIn(0f, 1f))
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastPadDrawMs >= 32L) {
                            lastPadDrawMs = now
                            invalidate()
                        }
                        return true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        xs.add(event.x); ys.add(event.y); ps.add(event.pressure.coerceIn(0f, 1f))
                        val fitted = StylusProfile.fitFromSamples(ps.toFloatArray())
                        candidate = fitted
                        if (fitted != null) {
                            readout.text = "Measured range: Feather ${(fitted.minForce * 100).roundToInt()}% · Mid ${(fitted.midForce * 100).roundToInt()}% · Firm ${(fitted.maxForce * 100).roundToInt()}%"
                            applyBtn.isEnabled = true
                        } else {
                            readout.text = "Sweep a bit longer from very soft to firm so we capture full range."
                            applyBtn.isEnabled = false
                        }
                        invalidate()
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }

            override fun onDraw(canvas: Canvas) {
                canvas.drawColor(Color.WHITE)
                canvas.drawRect(1f, 1f, width - 1f, height - 1f, borderPaint)
                canvas.drawText("LIGHT", dp(10).toFloat(), dp(18).toFloat(), guidePaint)
                canvas.drawText("FIRM", width - dp(38).toFloat(), dp(18).toFloat(), guidePaint)
                for (i in 1 until xs.size) {
                    val p = candidate?.let { PressureFeel.BALANCED.calibrate(ps[i], it) }
                        ?: PressureFeel.BALANCED.calibrate(ps[i])
                    inkPaint.strokeWidth = (1.5f + p * 14f) * resources.displayMetrics.density * 0.5f
                    canvas.drawLine(xs[i - 1], ys[i - 1], xs[i], ys[i], inkPaint)
                }
            }
        }
        box.addView(pad, LinearLayout.LayoutParams(-1, dp(130)).apply { bottomMargin = dp(10) })

        val btns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(chipButton("Reset Default") {
            stylusProfile = StylusProfile.DEFAULT
            prefs.edit().remove("stylus_min").remove("stylus_mid").remove("stylus_max").apply()
            canvasView.toolState = canvasView.toolState.copy(stylusProfile = StylusProfile.DEFAULT)
            Toast.makeText(this, "Reset to default EMR calibration", Toast.LENGTH_SHORT).show()
            overlayHost.dismiss()
        }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
        btns.addView(applyBtn, LinearLayout.LayoutParams(0, dp(40), 1f))
        box.addView(btns, LinearLayout.LayoutParams(-1, -2))

        overlayHost.showCard(box, gravity = Gravity.CENTER, maxWidthDp = 420)
    }

    private fun showSymmetryOverlay() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(sheetTitle("Symmetry Mirror"))
        for (m in SymmetryGuide.Mode.entries) {
            box.addView(chipButton(m.label) {
                canvasView.setSymmetryMode(m)
                overlayHost.dismiss()
            }.apply { markActive(canvasView.symmetry.mode == m) }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
        }
        overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 260, marginTopDp = 54, marginEndDp = 10)
    }

    private fun showRecolorSelectionOverlay() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(sheetTitle("Recolor Selection"))
        for (group in listOf(PaletteColor.grayscaleRow, PaletteColor.coolRow, PaletteColor.warmRow, PaletteColor.earthRow)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in group) {
                val sw = ImageButton(this).apply {
                    setBackgroundResource(R.drawable.editor_action_background)
                    stateListAnimator = null
                    setImageDrawable(colorSwatch(c, dp(22)))
                    setOnClickListener {
                        if (canvasView.document.recolorObjects(canvasView.selectedIds.toSet(), c)) {
                            canvasView.notifyExternalEdit()
                        }
                        overlayHost.dismiss()
                    }
                }
                row.addView(sw, LinearLayout.LayoutParams(dp(48), dp(46)).apply { marginEnd = dp(6) })
            }
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
        val selRect = canvasView.selectionScreenRect()
        val loc = IntArray(2)
        canvasView.getLocationInWindow(loc)
        val marginTop = if (selRect != null) {
            ((loc[1] + selRect.top) / resources.displayMetrics.density).roundToInt().coerceIn(58, 520)
        } else 64
        overlayHost.showCard(box, gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL, maxWidthDp = 250, marginTopDp = marginTop)
    }

    private fun showLayersOverlay() {
        val doc = canvasView.document
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(sheetTitle("Layers"), LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(iconActionButton(R.drawable.ic_close, "Close") { overlayHost.dismiss() }, LinearLayout.LayoutParams(dp(38), dp(38)))
        box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        for (layer in doc.layers.reversed()) {
            val isActive = layer.id == doc.activeLayerId
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.editor_pill_background)
                markActive(isActive)
                setPadding(dp(10), dp(4), dp(4), dp(4))
                setOnClickListener {
                    doc.selectLayer(layer.id)
                    canvasView.syncFastInk()
                    showLayersOverlay()
                }
            }
            val label = TextView(this).apply {
                text = buildString {
                    append(layer.name)
                    if (layer.opacity < 0.99f) append(" · ${(layer.opacity * 100).roundToInt()}%")
                }
                textSize = 14f
                typeface = if (isActive) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(getColor(if (layer.visible) R.color.editor_ink else R.color.editor_disabled))
            }
            row.addView(label, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(iconActionButton(if (layer.visible) R.drawable.ic_eye else R.drawable.ic_eye_off, "Visibility") {
                if (doc.setLayerVisible(layer.id, !layer.visible)) { canvasView.notifyExternalEdit(); showLayersOverlay() }
            }, LinearLayout.LayoutParams(dp(38), dp(38)))
            row.addView(iconActionButton(if (layer.locked) R.drawable.ic_lock else R.drawable.ic_unlock, "Lock") {
                if (doc.setLayerLocked(layer.id, !layer.locked)) { canvasView.notifyExternalEdit(); showLayersOverlay() }
            }, LinearLayout.LayoutParams(dp(38), dp(38)))
            row.addView(iconActionButton(R.drawable.ic_more, "Layer actions") { showLayerActionsOverlay(layer) }, LinearLayout.LayoutParams(dp(38), dp(38)))
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }

        val active = doc.activeLayer
        val opLabel = sectionHint("${active.name} opacity: ${(active.opacity * 100f).roundToInt()}%")
        box.addView(opLabel)
        box.addView(einkSlider(max = 90, progress = ((active.opacity * 100f).roundToInt() - 10).coerceIn(0, 90), enabled = !active.locked) { v, fromUser ->
            val pct = 10 + v
            opLabel.text = "${active.name} opacity: $pct%"
            if (fromUser && doc.setLayerOpacity(active.id, pct / 100f)) canvasView.notifyExternalEdit()
        }, LinearLayout.LayoutParams(-1, dp(38)).apply { bottomMargin = dp(8) })

        val footer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        footer.addView(chipButton("+ New layer") {
            if (doc.addLayer("Layer ${doc.layers.size + 1}") != null) { canvasView.notifyExternalEdit(); showLayersOverlay() }
        }.apply { isEnabled = doc.layers.size < Layer.LIMIT; typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) })
        footer.addView(chipButton("Clear layer") {
            if (doc.clearLayer(active.id)) { canvasView.notifyExternalEdit(); showLayersOverlay() }
        }.apply { isEnabled = !active.locked }, LinearLayout.LayoutParams(-2, dp(42)))
        box.addView(footer, LinearLayout.LayoutParams(-1, -2))

        overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 360, marginTopDp = 54, marginEndDp = 10)
    }

    private fun showLayerActionsOverlay(layer: Layer) {
        val doc = canvasView.document
        val idx = doc.layers.indexOfFirst { it.id == layer.id }
        if (idx < 0) return

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(iconActionButton(R.drawable.ic_back, "Back") { showLayersOverlay() }, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(6) })
        header.addView(sheetTitle(layer.name), LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        fun item(title: String, enabled: Boolean = true, onClick: () -> Unit) {
            val btn = chipButton(title) { onClick() }.apply {
                isEnabled = enabled; alpha = if (enabled) 1f else 0.38f
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }
            box.addView(btn, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
        }
        item("Clear layer", !layer.locked) { if (doc.clearLayer(layer.id)) canvasView.notifyExternalEdit(); showLayersOverlay() }
        item("Duplicate layer", doc.layers.size < Layer.LIMIT) { if (doc.duplicateLayer(layer.id) != null) canvasView.notifyExternalEdit(); showLayersOverlay() }
        item("Merge down", idx > 0 && !layer.locked && !doc.layers[idx - 1].locked) { if (doc.mergeLayerDown(layer.id)) canvasView.notifyExternalEdit(); showLayersOverlay() }
        item("Move up", idx < doc.layers.lastIndex) { if (doc.moveLayer(layer.id, +1)) canvasView.notifyExternalEdit(); showLayersOverlay() }
        item("Move down", idx > 0) { if (doc.moveLayer(layer.id, -1)) canvasView.notifyExternalEdit(); showLayersOverlay() }
        item("Rename layer") { showPromptOverlay("Rename layer", layer.name) { n -> if (doc.renameLayer(layer.id, n)) canvasView.notifyExternalEdit(); showLayersOverlay() } }
        item("Delete layer", !layer.locked && doc.layers.size > 1) { if (doc.deleteLayer(layer.id)) canvasView.notifyExternalEdit(); showLayersOverlay() }

        overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 290, marginTopDp = 54, marginEndDp = 10)
    }

    private fun showPaperOverlay() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(sheetTitle("Paper Tone & Drafting Grid"))
        box.addView(sectionHint("Surface tone"))
        val curTone = canvasView.toolState.paperTone
        for (tone in PaperTone.entries) {
            box.addView(chipButton(tone.label) {
                prefs.edit().putInt("paper_tone", tone.wire).apply()
                canvasView.toolState = canvasView.toolState.copy(paperTone = tone)
                overlayHost.dismiss()
            }.apply { markActive(tone == curTone) }, LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(5) })
        }
        box.addView(sectionHint("Drafting pattern"))
        val curPat = canvasView.paperPattern
        for (pat in PaperPattern.entries) {
            box.addView(chipButton(pat.label) {
                prefs.edit().putInt("paper_pattern", pat.wire).apply()
                canvasView.paperPattern = pat
                overlayHost.dismiss()
            }.apply { markActive(pat == curPat) }, LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(5) })
        }
        overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 280, marginTopDp = 54, marginEndDp = 10)
    }

    private fun showDirectory() {
        flushSaveSync()
        saveThumbnailForCurrent()
        overlayHost.dismiss()
        if (canvasView.hasSelection) canvasView.clearSelection()
        canvasView.cancelTransientGestures()
        directoryVisible = true
        canvasView.onOverlayVisible(true)
        directoryView.refresh(currentNotebook?.id)
        directoryView.visibility = View.VISIBLE
        directoryView.bringToFront()
        overlayHost.bringToFront()
        canvasView.pulseUiView(directoryView)
    }

    private fun hideDirectory() {
        if (!directoryVisible) return
        directoryVisible = false
        directoryView.visibility = View.GONE
        canvasView.onOverlayVisible(false)
        canvasView.settleRegion(null)
    }

    private fun renameCurrentNotebook() {
        val cur = currentNotebook ?: return
        showPromptOverlay("Rename sketch", cur.title) { newName ->
            store.renameNotebook(cur.id, newName)
            currentNotebook = cur.copy(title = newName)
            syncTitleDisplay()
            overlayHost.dismiss()
        }
    }

    private fun syncTitleDisplay() {
        val meta = currentNotebook
        titleButton.text = meta?.title ?: "Sketch"
        val folder = meta?.folder.orEmpty()
        if (folder.isNotEmpty()) {
            folderSubLabel.text = folder
            folderSubLabel.visibility = View.VISIBLE
        } else {
            folderSubLabel.text = ""
            folderSubLabel.visibility = View.GONE
        }
    }

    private fun syncCurrentNotebookFromStore() {
        val curId = currentNotebook?.id ?: return
        val fresh = store.listNotebooks().firstOrNull { it.id == curId }
        if (fresh != null) {
            currentNotebook = fresh
            syncTitleDisplay()
        }
    }

    private fun saveThumbnailForCurrent() {
        val id = currentNotebook?.id ?: return
        val thumbFile = store.thumbnailFile(id)
        if (canvasView.document.objects.isEmpty()) {
            runCatching { if (thumbFile.exists()) thumbFile.delete() }
            return
        }
        runCatching {
            val bmp = canvasView.renderExportBitmap(maxDim = 360)
            try {
                thumbFile.parentFile?.mkdirs()
                FileOutputStream(thumbFile).use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 92, out)
                }
            } finally {
                bmp.recycle()
            }
        }
    }

    private fun showQuickFolderTreeOverlay() {
        flushSaveSync()
        val cur = currentNotebook
        val allNotebooks = store.listNotebooks()
        val folders = store.listFolders()

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        // Header with 1-tap Full Directory jump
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

        // Current sketch location & quick actions row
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
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            locRow.addView(chipButton("Move…") {
                showMoveToFolderOverlay(cur) { showQuickFolderTreeOverlay() }
            }.apply { textSize = 12f }, LinearLayout.LayoutParams(-2, dp(30)))
            box.addView(locRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }

        // Quick create actions
        val createRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        createRow.addView(chipButton("+ New sketch") {
            val targetFolder = cur?.folder.orEmpty()
            showPromptOverlay("New sketch", "Product Study ${allNotebooks.size + 1}") { name ->
                saveThumbnailForCurrent()
                openNotebook(store.createNotebook(name, targetFolder))
                overlayHost.dismiss()
            }
        }.apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(6) })
        createRow.addView(chipButton("+ New folder") {
            showPromptOverlay("New folder", "", selectAll = false) { name ->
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
                    if (!active) {
                        saveThumbnailForCurrent()
                        openNotebook(nb)
                    }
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
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            labelCol.addView(TextView(this).apply {
                text = if (nb.strokeCount == 1) "1 stroke" else "${nb.strokeCount} strokes"
                textSize = 10.5f
                setTextColor(getColor(R.color.editor_disabled))
            })
            row.addView(labelCol, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(iconActionButton(R.drawable.ic_folder, "Move to folder") {
                showMoveToFolderOverlay(nb) { showQuickFolderTreeOverlay() }
            }, LinearLayout.LayoutParams(dp(34), dp(34)))
            row.addView(iconActionButton(R.drawable.ic_edit, "Rename") {
                showPromptOverlay("Rename sketch", nb.title) { newName ->
                    store.renameNotebook(nb.id, newName)
                    if (active) {
                        currentNotebook = nb.copy(title = newName)
                        syncTitleDisplay()
                    }
                    showQuickFolderTreeOverlay()
                }
            }, LinearLayout.LayoutParams(dp(34), dp(34)))
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(5) })
        }

        // Folder tree sections (each folder + its sketches)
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
                textSize = 12f
                setTextColor(getColor(R.color.editor_disabled))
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
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, -2, 1f))
            folderRow.addView(iconActionButton(R.drawable.ic_add, "New sketch in $folder") {
                showPromptOverlay("New sketch in ${parts.last()}", "Product Study ${allNotebooks.size + 1}") { name ->
                    saveThumbnailForCurrent()
                    openNotebook(store.createNotebook(name, folder))
                    overlayHost.dismiss()
                }
            }, LinearLayout.LayoutParams(dp(30), dp(30)))
            folderRow.addView(iconActionButton(R.drawable.ic_more, "Folder actions") {
                showQuickFolderActionsOverlay(folder)
            }, LinearLayout.LayoutParams(dp(30), dp(30)))
            box.addView(folderRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2); bottomMargin = dp(3) })

            if (!collapsed) {
                for (nb in items) addSketchTreeRow(nb, indentDp = 12 + depth * 10)
            }
        }

        // Unfiled sketches
        val unfiled = allNotebooks.filter { it.folder.isEmpty() }
        if (unfiled.isNotEmpty() || folders.isEmpty()) {
            box.addView(sectionHint("Unfiled (${unfiled.size})"))
            for (nb in unfiled) addSketchTreeRow(nb, indentDp = 0)
        }

        overlayHost.showCard(box, gravity = Gravity.START or Gravity.TOP, maxWidthDp = 390, marginStartDp = 10, marginTopDp = 54)
    }

    private fun showQuickFolderActionsOverlay(folderPath: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(iconActionButton(R.drawable.ic_back, "Back") { showQuickFolderTreeOverlay() }, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(6) })
        header.addView(sheetTitle(folderPath), LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        fun item(label: String, onClick: () -> Unit) {
            box.addView(chipButton(label) { onClick() }.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
        }
        item("Open in Full Directory") {
            overlayHost.dismiss()
            directoryView.selectFolder(folderPath, currentNotebook?.id)
            showDirectory()
        }
        item("New subfolder") {
            showPromptOverlay("Subfolder in $folderPath", "", selectAll = false) { leaf ->
                val clean = leaf.replace("/", " ").trim()
                if (clean.isNotEmpty()) store.createFolder("$folderPath/$clean")
                showQuickFolderTreeOverlay()
            }
        }
        item("Rename folder") {
            showPromptOverlay("Rename folder", folderPath) { next ->
                store.renameFolder(folderPath, next)
                syncCurrentNotebookFromStore()
                showQuickFolderTreeOverlay()
            }
        }
        item("Delete folder (keep sketches)") {
            store.deleteFolder(folderPath)
            syncCurrentNotebookFromStore()
            Toast.makeText(this, "Folder removed · sketches kept", Toast.LENGTH_SHORT).show()
            showQuickFolderTreeOverlay()
        }
        overlayHost.showCard(box, gravity = Gravity.START or Gravity.TOP, maxWidthDp = 310, marginStartDp = 10, marginTopDp = 54)
    }

    private fun showMoveToFolderOverlay(meta: NotebookMeta, onMoved: () -> Unit) {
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

        box.addView(chipButton("Unfiled (Root)") { applyMove("") }.apply {
            markActive(meta.folder.isEmpty())
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })

        for (folder in folders) {
            box.addView(chipButton(folder) { applyMove(folder) }.apply {
                markActive(meta.folder == folder)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
        }

        box.addView(chipButton("+ New folder & move here") {
            showPromptOverlay("New folder", "", selectAll = false) { name ->
                val created = store.createFolder(name)
                if (created != null) applyMove(created)
            }
        }.apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(4) })

        overlayHost.showCard(box, gravity = Gravity.CENTER, maxWidthDp = 340)
    }

    private fun showDirectorySketchActionsOverlay(meta: NotebookMeta) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(sheetTitle(meta.title))
        box.addView(sectionHint(if (meta.folder.isEmpty()) "Unfiled" else meta.folder))

        fun item(label: String, onClick: () -> Unit) {
            box.addView(chipButton(label) { onClick() }.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
        }
        item("Open canvas") {
            overlayHost.dismiss()
            if (meta.id != currentNotebook?.id) {
                flushSaveSync()
                saveThumbnailForCurrent()
                openNotebook(meta)
            }
            hideDirectory()
        }
        item("Rename sketch") {
            showPromptOverlay("Rename sketch", meta.title) { newName ->
                store.renameNotebook(meta.id, newName)
                if (meta.id == currentNotebook?.id) {
                    currentNotebook = currentNotebook?.copy(title = newName)
                    syncTitleDisplay()
                }
                overlayHost.dismiss()
                directoryView.refresh(currentNotebook?.id)
            }
        }
        item("Move to folder…") {
            showMoveToFolderOverlay(meta) {
                directoryView.refresh(currentNotebook?.id)
            }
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
                val remaining = store.listNotebooks()
                val next = remaining.firstOrNull() ?: store.createNotebook("Product Sketch 1")
                openNotebook(next)
            }
            directoryView.refresh(currentNotebook?.id)
        }
        overlayHost.showCard(box, gravity = Gravity.CENTER, maxWidthDp = 310)
    }

    private fun showDirectoryFolderActionsOverlay(folderPath: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(sheetTitle(folderPath))
        fun item(label: String, onClick: () -> Unit) {
            box.addView(chipButton(label) { onClick() }.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
            }, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
        }
        item("+ New sketch in folder") {
            val count = store.listNotebooks().size
            showPromptOverlay("New sketch", "Product Study ${count + 1}") { name ->
                flushSaveSync()
                saveThumbnailForCurrent()
                val created = store.createNotebook(name, folderPath)
                openNotebook(created)
                overlayHost.dismiss()
                hideDirectory()
            }
        }
        item("+ New subfolder") {
            showPromptOverlay("Subfolder in $folderPath", "", selectAll = false) { leaf ->
                val clean = leaf.replace("/", " ").trim()
                if (clean.isNotEmpty()) {
                    val created = store.createFolder("$folderPath/$clean")
                    overlayHost.dismiss()
                    if (created != null) directoryView.selectFolder(created, currentNotebook?.id)
                }
            }
        }
        item("Rename folder") {
            showPromptOverlay("Rename folder", folderPath) { next ->
                val renamed = store.renameFolder(folderPath, next)
                if (renamed != null) {
                    syncCurrentNotebookFromStore()
                    overlayHost.dismiss()
                    directoryView.selectFolder(renamed, currentNotebook?.id)
                }
            }
        }
        item("Delete folder (keep sketches)") {
            overlayHost.dismiss()
            store.deleteFolder(folderPath)
            syncCurrentNotebookFromStore()
            directoryView.selectFolder(DirectoryView.FILTER_ALL, currentNotebook?.id)
            Toast.makeText(this, "Folder removed · sketches kept", Toast.LENGTH_SHORT).show()
        }
        overlayHost.showCard(box, gravity = Gravity.CENTER, maxWidthDp = 310)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val token = currentFocus?.windowToken ?: window.decorView.windowToken
        imm.hideSoftInputFromWindow(token, 0)
    }

    private fun showPromptOverlay(
        title: String,
        initial: String,
        autoShowKeyboard: Boolean = true,
        selectAll: Boolean = true,
        onAccept: (String) -> Unit,
    ) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        box.addView(sheetTitle(title))
        lateinit var input: EditText
        fun submit() {
            val clean = input.text.toString().trim()
            if (clean.isNotEmpty()) {
                hideKeyboard()
                onAccept(clean)
            }
        }
        input = EditText(this).apply {
            setText(initial)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_DONE
            isSingleLine = true
            setTextColor(getColor(R.color.editor_ink))
            setBackgroundResource(R.drawable.eink_input_background)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO) {
                    submit()
                    true
                } else false
            }
        }
        box.addView(input, LinearLayout.LayoutParams(-1, dp(44)).apply { topMargin = dp(8); bottomMargin = dp(12) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(chipButton("Cancel") { hideKeyboard(); overlayHost.dismiss() }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) })
        row.addView(chipButton("Save") { submit() }.apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, dp(42), 1f))
        box.addView(row, LinearLayout.LayoutParams(-1, -2))
        overlayHost.showCard(box, gravity = Gravity.CENTER, maxWidthDp = 340)

        if (autoShowKeyboard) {
            input.post {
                input.requestFocus()
                if (selectAll && initial.isNotEmpty()) input.selectAll() else input.setSelection(input.text.length)
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    // ── Export & Persistence ──────────────────────────────────────────────────

    private fun safeFileName(): String =
        (currentNotebook?.title ?: "sketch").replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').ifEmpty { "sketch" }

    private fun launchExport(req: Int, mime: String, fileName: String) {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, req)
    }

    private fun exportPng(uri: Uri) {
        runCatching {
            val bmp = canvasView.renderExportBitmap()
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            } finally { bmp.recycle() }
            Toast.makeText(this, "Exported PNG", Toast.LENGTH_SHORT).show()
        }.onFailure { Toast.makeText(this, "PNG export failed", Toast.LENGTH_SHORT).show() }
    }

    private fun exportSvg(uri: Uri) {
        runCatching {
            contentResolver.openOutputStream(uri)?.use { out ->
                OutputStreamWriter(out, Charsets.UTF_8).use { w ->
                    V2SvgExport.write(canvasView.document.snapshot(), canvasView.toolState.paperTone, w)
                }
            }
            Toast.makeText(this, "Exported SVG", Toast.LENGTH_SHORT).show()
        }.onFailure { Toast.makeText(this, "SVG export failed", Toast.LENGTH_SHORT).show() }
    }

    private fun openLastOrCreateNotebook() {
        val list = store.listNotebooks()
        val lastId = prefs.getString("last_notebook_id", null)
        val target = list.firstOrNull { it.id == lastId } ?: list.firstOrNull() ?: store.createNotebook("Product Sketch 1")
        openNotebook(target)
    }

    private fun openNotebook(meta: NotebookMeta) {
        currentNotebook = meta
        prefs.edit().putString("last_notebook_id", meta.id).apply()
        syncTitleDisplay()
        canvasView.document = store.loadDocument(meta.id)
        canvasView.fitToContent()
        syncHeaderButtons()
    }

    private fun scheduleAutosave() {
        // Coalesce rapid consecutive strokes into one background SQLite write after 1.2s pause.
        canvasView.removeCallbacks(autosaveRunnable)
        autosaveQueued = true
        canvasView.postDelayed(autosaveRunnable, 1200L)
    }

    private fun flushSaveSync() {
        if (autosaveQueued) {
            canvasView.removeCallbacks(autosaveRunnable)
            autosaveQueued = false
        }
        val id = currentNotebook?.id ?: return
        val snap = canvasView.document.snapshot()
        runCatching { store.saveSnapshot(id, snap) }
    }

    // ── Polished E Ink Component Helpers ──────────────────────────────────────

    private fun View.markActive(active: Boolean) {
        isSelected = active
        isActivated = active
    }

    private fun LinearLayout.LayoutParams.marginHorizontal(px: Int) {
        marginStart = px; marginEnd = px
    }

    private fun iconActionButton(iconRes: Int, desc: String, onClick: () -> Unit): ImageButton = ImageButton(this).apply {
        setImageResource(iconRes)
        imageTintList = getColorStateList(R.color.editor_icon)
        contentDescription = desc
        tooltipText = desc
        setBackgroundResource(R.drawable.editor_action_background)
        stateListAnimator = null
        scaleType = ImageView.ScaleType.CENTER
        setPadding(0, 0, 0, 0)
        setOnClickListener { onClick() }
    }

    private fun railToolButton(iconRes: Int, desc: String, onClick: () -> Unit): ImageButton = iconActionButton(iconRes, desc, onClick)

    private fun chipButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        setTextColor(getColor(R.color.editor_ink))
        gravity = Gravity.CENTER
        setBackgroundResource(R.drawable.editor_pill_background)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener { onClick() }
    }

    private fun menuRow(title: String, detail: String, active: Boolean, onClick: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundResource(R.drawable.editor_pill_background)
        markActive(active)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        addView(TextView(this@StudioActivity).apply {
            text = title; textSize = 13.5f; setTextColor(getColor(R.color.editor_ink))
            typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(TextView(this@StudioActivity).apply {
            text = detail; textSize = 12f; setTextColor(getColor(R.color.editor_disabled))
        })
        setOnClickListener { onClick() }
    }

    private fun sheetTitle(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 16f; typeface = Typeface.DEFAULT_BOLD
        setTextColor(getColor(R.color.editor_ink))
    }

    private fun sectionHint(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 12f; setTextColor(getColor(R.color.editor_disabled))
        setPadding(0, dp(6), 0, dp(3))
    }

    private fun einkSlider(max: Int, progress: Int, enabled: Boolean = true, onChange: (Int, Boolean) -> Unit): SeekBar = SeekBar(this).apply {
        this.max = max; this.progress = progress; isEnabled = enabled
        progressDrawable = getDrawable(R.drawable.eink_slider_track)
        thumb = getDrawable(R.drawable.eink_slider_thumb)
        thumbOffset = dp(10)
        splitTrack = false
        var lastEmitMs = 0L
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) {
                    onChange(value, false)
                    return
                }
                // Pace E Ink slider drags to ~20 Hz (48 ms) so dragging opacity/size never floods EPD.
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastEmitMs >= 48L) {
                    lastEmitMs = now
                    onChange(value, true)
                }
            }
            override fun onStartTrackingTouch(bar: SeekBar) { lastEmitMs = 0L }
            override fun onStopTrackingTouch(bar: SeekBar) { onChange(bar.progress, true) }
        })
    }

    private fun ContextCompatPill(selected: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(9).toFloat()
        setColor(getColor(if (selected) R.color.editor_active_fill else R.color.editor_paper))
        setStroke(dp(1.2f).coerceAtLeast(1), getColor(R.color.editor_ink))
    }

    private fun divider(): View = View(this).apply { setBackgroundColor(getColor(R.color.editor_divider)) }
    private fun vSep(): View = View(this).apply { setBackgroundColor(getColor(R.color.editor_divider)) }

    private fun colorSwatch(color: PaletteColor, sizePx: Int): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setSize(sizePx, sizePx)
        setColor(color.argb)
        setStroke(dp(1.2f).coerceAtLeast(1), getColor(R.color.editor_ink))
    }

    private fun buildBrushBadge(brush: ProductBrush, color: PaletteColor, selected: Boolean): Drawable {
        val iconRes = when (brush) {
            ProductBrush.PENCIL -> R.drawable.ic_pencil
            ProductBrush.FINELINER -> R.drawable.ic_fineliner
            ProductBrush.CONTOUR -> R.drawable.ic_pen
            ProductBrush.MARKER -> R.drawable.ic_highlighter
            ProductBrush.BRUSH -> R.drawable.ic_brush
        }
        val base = getDrawable(iconRes)!!.mutate()
        val ink = getColor(R.color.editor_ink)
        base.setTint(ink)
        val d = resources.displayMetrics.density
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = ink; textSize = 8.5f * d; textAlign = Paint.Align.CENTER; isFakeBoldText = selected
        }
        val dotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = color.argb }
        val dotRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.2f * d
            this.color = if (color == PaletteColor.WHITE) ink else Color.WHITE
        }
        val iconSize = dp(21)
        return object : Drawable() {
            override fun getIntrinsicWidth(): Int = dp(46)
            override fun getIntrinsicHeight(): Int = dp(42)
            override fun draw(canvas: Canvas) {
                val b = bounds; val cx = b.exactCenterX()
                val left = (cx - iconSize * 0.5f).toInt()
                val top = b.top + dp(3)
                base.setBounds(left, top, left + iconSize, top + iconSize)
                base.draw(canvas)
                canvas.drawCircle(left + iconSize + 1f * d, top + 4f * d, 3.5f * d, dotFill)
                canvas.drawCircle(left + iconSize + 1f * d, top + 4f * d, 3.5f * d, dotRing)
                canvas.drawText(brush.shortLabel, cx, b.bottom - 3f * d, textPaint)
            }
            override fun setAlpha(alpha: Int) { base.alpha = alpha }
            override fun setColorFilter(cf: ColorFilter?) { base.colorFilter = cf }
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private inner class SquigglePreviewDrawable(
        private val brush: ProductBrush,
        private val color: PaletteColor,
        private val scale: Float,
    ) : Drawable() {
        private val d = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = if (brush == ProductBrush.MARKER) Paint.Cap.SQUARE else Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            val padX = 16f * d
            val x0 = b.left + padX; val x1 = b.right - padX; val cy = b.exactCenterY()
            val amp = minOf(10f * d, b.height() * 0.25f)
            val maxW = (b.height() - 10f * d).coerceAtLeast(2f)
            val steps = 28
            var px = x0; var py = cy
            for (i in 1..steps) {
                val t = i.toFloat() / steps
                val x = x0 + (x1 - x0) * t
                val y = cy - amp * sin(2.0 * PI * t).toFloat()
                val p = (0.20f + 0.75f * sin(PI * ((i - 0.5f) / steps)).toFloat()).coerceIn(0.15f, 1f)
                paint.strokeWidth = (brush.widthAt(p, scale) * d).coerceIn(1.2f * d, maxW)
                val a = when {
                    brush == ProductBrush.MARKER && color == PaletteColor.WHITE -> StylusCalibration.WHITE_MARKER_ALPHA
                    brush == ProductBrush.MARKER -> StylusCalibration.MARKER_ALPHA
                    brush == ProductBrush.PENCIL -> StylusCalibration.pencilAlpha(p)
                    else -> 255
                }
                paint.color = (a shl 24) or color.rgb
                canvas.drawLine(px, py, x, y, paint)
                px = x; py = y
            }
        }
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(cf: ColorFilter?) = Unit
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val REQ_EXPORT_PNG = 101
        private const val REQ_EXPORT_SVG = 102
    }
}
