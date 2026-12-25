package org.sketchfield.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import org.sketchfield.platform.android.NotebookMeta
import org.sketchfield.platform.android.SqliteNotebookStore
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.export.V2SvgExport
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.PressureFeel
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusProfile
import org.sketchfield.v2.tools.ToolState

/**
 * Sketchfield Product Sketching Studio (v2).
 * Hosts the full-bleed GPU canvas, monochrome E Ink chrome, zero-lag cached tool rail,
 * full-screen [DirectoryView], and root-level [OverlayHost] sheets.
 */
class StudioActivity : Activity() {

    internal lateinit var store: SqliteNotebookStore
    internal lateinit var canvasView: SketchCanvasView
    internal lateinit var directoryView: DirectoryView
    internal lateinit var overlayHost: OverlayHost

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
    private lateinit var fillBtn: ImageButton
    private lateinit var quickColorBtns: List<ImageButton>

    private sealed interface ScreenState {
        data class Canvas(val focusMode: Boolean = false) : ScreenState
        data object Directory : ScreenState
    }

    private sealed interface AutosaveState {
        data object Clean : AutosaveState
        data class Debouncing(val notebookId: String) : AutosaveState
    }

    private val saveExecutor = Executors.newSingleThreadExecutor()
    internal val prefs: SharedPreferences by lazy { getSharedPreferences("sketchfield-v2", Context.MODE_PRIVATE) }
    private var autosaveState: AutosaveState = AutosaveState.Clean
    private val autosaveRunnable = Runnable {
        val pending = autosaveState as? AutosaveState.Debouncing ?: return@Runnable
        autosaveState = AutosaveState.Clean
        val cur = currentNotebook ?: return@Runnable
        if (cur.id != pending.notebookId) return@Runnable
        val snap = canvasView.document.snapshot()
        saveExecutor.execute { runCatching { store.saveSnapshot(cur.id, snap) } }
    }

    internal var currentNotebook: NotebookMeta? = null
    private var screenState: ScreenState = ScreenState.Canvas(focusMode = false)
    internal var railOnRight = false
    internal val collapsedTreeFolders = HashSet<String>()
    private val brushColors = HashMap<ProductBrush, PaletteColor>()
    internal val brushScales = HashMap<ProductBrush, Float>()
    internal var stylusProfile: StylusProfile = StylusProfile.DEFAULT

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
        // rail sides NEVER shifts or resizes the canvas — it simply uncovers the area behind chrome.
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
            onNavigationActiveChanged = { navigating ->
                if (navigating) {
                    selectionBar.visibility = View.GONE
                } else if (hasSelection) {
                    syncSelectionBar()
                }
            }
            onSelectionChanged = { syncSelectionBar() }
            onTwoFingerUndo = { performUndo() }
            onThreeFingerRedo = { performRedo() }
            onTextTap = { wx, wy ->
                showPromptOverlay(overlayHost, "Add annotation", "") { body ->
                    val worldFont = (22.0 / camera.scale.coerceAtLeast(0.05)).toFloat().coerceIn(2f, 400f)
                    if (document.addText(wx, wy, body, worldFont, toolState.color) != null) {
                        notifyExternalEdit()
                    }
                    overlayHost.dismiss()
                }
            }
            onFillUnenclosed = {
                Toast.makeText(this@StudioActivity, "Area isn't enclosed", Toast.LENGTH_SHORT).show()
            }
        }
        canvasStage.addView(canvasView, FrameLayout.LayoutParams(-1, -1))

        selectionBar = buildSelectionBar()
        canvasStage.addView(selectionBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        root.addView(canvasStage, FrameLayout.LayoutParams(-1, -1))

        // Floating chrome overlay (top bar + side tool rail; transparent non-clickable open center)
        val chromeShell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        topBar = buildTopBar().apply { isClickable = true }
        topDivider = einkDivider()
        chromeShell.addView(topBar, LinearLayout.LayoutParams(-1, dp(50)))
        chromeShell.addView(topDivider, LinearLayout.LayoutParams(-1, dp(1.5f).coerceAtLeast(2)))

        workspace = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        leftRail = buildToolRail().apply { isClickable = true }
        railDivider = einkDivider()
        assembleWorkspace()
        chromeShell.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(chromeShell, FrameLayout.LayoutParams(-1, -1))

        focusExitBtn = iconActionButton(R.drawable.ic_focus_exit, "Exit focus mode") { toggleFocusMode(false) }.apply {
            background = einkCardPill(selected = false)
            visibility = View.GONE
        }
        root.addView(focusExitBtn, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(10); marginEnd = dp(10)
        })

        // Full-screen Sketchbook Directory & Folder Browser (zero window-transition flash!)
        directoryView = DirectoryView(this, store, object : DirectoryView.Callbacks {
            override fun onOpenNotebook(meta: NotebookMeta) {
                switchToNotebook(meta)
                hideDirectory()
            }
            override fun onResumeCurrent() = hideDirectory()
            override fun onCreateNotebook(folder: String) {
                promptCreateSketch(folder, store.listNotebooks().size, closeDirectory = true)
            }
            override fun onCreateFolder(parentFolder: String) {
                promptCreateSubfolder(parentFolder) { created ->
                    overlayHost.dismiss()
                    if (created != null) {
                        directoryView.selectFolder(DirectoryView.Filter.Folder(created), currentNotebook?.id)
                        canvasView.pulseUiView(directoryView)
                    }
                }
            }
            override fun onSketchActionsRequested(meta: NotebookMeta) = showDirectorySketchActionsOverlay(meta)
            override fun onFolderActionsRequested(folderPath: String) = showDirectoryFolderActionsOverlay(folderPath)
            override fun onPulseView(view: View) = canvasView.pulseUiView(view)
        }).apply { visibility = View.GONE }
        root.addView(directoryView, FrameLayout.LayoutParams(-1, -1))

        overlayHost = OverlayHost(this) { visible, dismissedRect ->
            if (!visible) hideKeyboard()
            if (visible) {
                canvasView.cancelTransientGestures()
                canvasView.onOverlayVisible(true)
                canvasView.pulseUiView(overlayHost)
            } else if (screenState is ScreenState.Directory) {
                // Keep BOOX raw-ink paused while DirectoryView covers the canvas.
                canvasView.pulseUiView(directoryView)
            } else {
                canvasView.onOverlayVisible(false)
                if (dismissedRect != null) {
                    val loc = IntArray(2)
                    canvasView.getLocationInWindow(loc)
                    val local = Rect(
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
        val openCenter = View(this) // Transparent non-clickable spacer letting touches reach canvasStage
        if (railOnRight) {
            workspace.addView(openCenter, LinearLayout.LayoutParams(0, -1, 1f))
            workspace.addView(railDivider, LinearLayout.LayoutParams(dp(1.5f).coerceAtLeast(2), -1))
            workspace.addView(leftRail, LinearLayout.LayoutParams(dp(58), -1))
        } else {
            workspace.addView(leftRail, LinearLayout.LayoutParams(dp(58), -1))
            workspace.addView(railDivider, LinearLayout.LayoutParams(dp(1.5f).coerceAtLeast(2), -1))
            workspace.addView(openCenter, LinearLayout.LayoutParams(0, -1, 1f))
        }
    }

    internal fun toggleRailSide() {
        railOnRight = !railOnRight
        prefs.edit().putBoolean("rail_right", railOnRight).apply()
        assembleWorkspace()
        syncChromeInsets()
        if (canvasView.hasSelection) syncSelectionBar()
    }

    private fun syncChromeInsets() {
        val isFocus = (screenState as? ScreenState.Canvas)?.focusMode == true
        val insets = if (isFocus) {
            Rect(0, 0, 0, 0)
        } else {
            val railW = dp(59)
            val topH = dp(51)
            Rect(if (railOnRight) 0 else railW, topH, if (railOnRight) railW else 0, 0)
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
        when (val s = screenState) {
            ScreenState.Directory -> {
                @Suppress("DEPRECATION")
                super.onBackPressed()
            }
            is ScreenState.Canvas -> {
                if (s.focusMode) {
                    toggleFocusMode(false)
                } else if (canvasView.hasSelection) {
                    canvasView.clearSelection()
                } else {
                    showDirectory()
                }
            }
        }
    }

    override fun onDestroy() {
        canvasView.removeCallbacks(autosaveRunnable)
        directoryView.clearThumbnailCache()
        canvasView.releaseResources()
        saveExecutor.shutdown()
        runCatching { saveExecutor.awaitTermination(2L, TimeUnit.SECONDS) }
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

    // ── Top Chrome Bar ────────────────────────────────────────────────────────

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
            ellipsize = TextUtils.TruncateAt.END
        }
        folderSubLabel = TextView(this@StudioActivity).apply {
            text = ""
            textSize = 10.5f
            setTextColor(getColor(R.color.editor_secondary))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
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
                if (abs(canvasView.camera.scale - 1.0) > 0.02 || abs(canvasView.camera.angleRad) > 0.01) {
                    canvasView.resetZoomAndRotation()
                } else {
                    canvasView.fitToContent()
                }
            }
        }
        addView(zoomHudPill, LinearLayout.LayoutParams(-2, dp(32)).apply { marginEnd = dp(4) })

        addView(einkDivider(), LinearLayout.LayoutParams(dp(1.5f).coerceAtLeast(2), dp(22)).apply { marginHorizontal(dp(3)) })

        undoBtn = iconActionButton(R.drawable.ic_undo, "Undo") { performUndo() }
        redoBtn = iconActionButton(R.drawable.ic_redo, "Redo") { performRedo() }
        addView(undoBtn, LinearLayout.LayoutParams(dp(42), dp(42)))
        addView(redoBtn, LinearLayout.LayoutParams(dp(42), dp(42)))

        addView(einkDivider(), LinearLayout.LayoutParams(dp(1.5f).coerceAtLeast(2), dp(22)).apply { marginHorizontal(dp(3)) })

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

        addView(iconActionButton(R.drawable.ic_refresh, "Refresh E Ink") { canvasView.fullRefresh() }, LinearLayout.LayoutParams(dp(42), dp(42)))
        addView(iconActionButton(R.drawable.ic_focus, "Focus mode") { toggleFocusMode(true) }, LinearLayout.LayoutParams(dp(42), dp(42)))
        addView(iconActionButton(R.drawable.ic_more, "Guides, Paper & Export") { showOverflowOverlay() }, LinearLayout.LayoutParams(dp(42), dp(42)))
    }

    // ── Left Product-Sketching Rail ───────────────────────────────────────────

    private fun buildToolRail(): View = object : ScrollView(this) {
        // Eliminate Android's 100 ms ScrollView tap-timeout delay on rail brush/color clicks.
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

        col.addView(einkDivider(), LinearLayout.LayoutParams(dp(30), dp(1.5f).coerceAtLeast(2)).apply {
            topMargin = dp(4); bottomMargin = dp(4)
        })

        eraserBtn = iconActionButton(R.drawable.ic_eraser, "Eraser") {
            canvasView.mode = if (canvasView.mode == EditorMode.ERASER) EditorMode.DRAW else EditorMode.ERASER
            syncRailVisuals()
            canvasView.pulseUiView(leftRail)
        }
        lassoBtn = iconActionButton(R.drawable.ic_lasso, "Lasso select") {
            canvasView.mode = if (canvasView.mode == EditorMode.LASSO) EditorMode.DRAW else EditorMode.LASSO
            syncRailVisuals()
            canvasView.pulseUiView(leftRail)
        }
        shapeBtn = iconActionButton(R.drawable.ic_line, "Shapes") {
            if (canvasView.mode == EditorMode.SHAPE) {
                showShapePickerOverlay()
            } else {
                canvasView.mode = EditorMode.SHAPE
                syncRailVisuals()
                canvasView.pulseUiView(leftRail)
            }
        }
        textBtn = iconActionButton(R.drawable.ic_text, "Text callout") {
            canvasView.mode = if (canvasView.mode == EditorMode.TEXT) EditorMode.DRAW else EditorMode.TEXT
            syncRailVisuals()
            canvasView.pulseUiView(leftRail)
        }
        fillBtn = iconActionButton(R.drawable.ic_fill, "Fill bucket") {
            canvasView.mode = if (canvasView.mode == EditorMode.FILL) EditorMode.DRAW else EditorMode.FILL
            syncRailVisuals()
            canvasView.pulseUiView(leftRail)
        }
        listOf(eraserBtn, lassoBtn, shapeBtn, textBtn, fillBtn).forEach {
            col.addView(it, LinearLayout.LayoutParams(dp(46), dp(40)).apply { bottomMargin = dp(2) })
        }

        col.addView(einkDivider(), LinearLayout.LayoutParams(dp(30), dp(1.5f).coerceAtLeast(2)).apply {
            topMargin = dp(4); bottomMargin = dp(6)
        })

        val quickBtns = ArrayList<ImageButton>(PaletteColor.quickDefaults.size)
        PaletteColor.quickDefaults.forEachIndexed { idx, color ->
            if (idx == 4) {
                col.addView(einkDivider(), LinearLayout.LayoutParams(dp(26), dp(1.5f).coerceAtLeast(2)).apply {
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

    // ── Floating Selection Bar (Anchored Near Selected Strokes) ───────────────

    private fun buildSelectionBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = einkCardPill(selected = false)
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
            val off = 24.0 / canvasView.camera.scale
            val dup = canvasView.document.duplicateObjects(canvasView.selectedIds.toSet(), off, off)
            if (dup.isNotEmpty()) {
                canvasView.selectedIds.clear()
                canvasView.selectedIds.addAll(dup)
                canvasView.notifyExternalEdit()
                syncSelectionBar()
            }
        }
        selBtn(R.drawable.ic_sel_rotate, "Rot") { transformSelection(scale = 1.0, rotateRad = PI * 0.5) }
        selBtn(R.drawable.ic_sel_scale_up, "Bigger") { transformSelection(scale = 1.20, rotateRad = 0.0) }
        selBtn(R.drawable.ic_sel_scale_down, "Smaller") { transformSelection(scale = 0.83, rotateRad = 0.0) }
        selBtn(R.drawable.ic_sel_color, "Color") { showRecolorSelectionOverlay() }
        selBtn(R.drawable.ic_sel_front, "Front") {
            if (canvasView.document.reorderObjects(canvasView.selectedIds.toSet(), toFront = true)) {
                canvasView.notifyExternalEdit()
            }
        }
        addView(einkDivider(), LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), dp(24)).apply { marginHorizontal(dp(2)) })
        selBtn(R.drawable.ic_trash, "Delete") {
            val ids = canvasView.selectedIds.toSet()
            canvasView.clearSelection()
            if (canvasView.document.removeObjects(ids)) canvasView.notifyExternalEdit()
        }
        selBtn(R.drawable.ic_sel_done, "Done") { canvasView.clearSelection() }
    }

    private fun transformSelection(scale: Double, rotateRad: Double) {
        val sb = canvasView.selectionBounds() ?: return
        val cx = (sb.left + sb.right) * 0.5
        val cy = (sb.top + sb.bottom) * 0.5
        if (canvasView.document.transformObjects(canvasView.selectedIds.toSet(), 0.0, 0.0, cx, cy, scale, rotateRad)) {
            canvasView.notifyExternalEdit()
            syncSelectionBar()
        }
    }

    // ── Tool & State Sync (Zero-Lag Cached Rail Updates) ──────────────────────

    private fun defaultSmoothingFor(brush: ProductBrush): Float =
        if (brush == ProductBrush.PENCIL || brush == ProductBrush.CONTOUR) 0.15f else 0f

    private fun loadBrushPrefs() {
        for (b in ProductBrush.entries) {
            val defColor = when (b) {
                ProductBrush.PENCIL -> PaletteColor.GRAY_DARK
                ProductBrush.MARKER -> PaletteColor.GRAY_LIGHT
                else -> PaletteColor.BLACK
            }
            brushColors[b] = PaletteColor.decode(prefs.getInt("col_${b.wire}", defColor.wire))
            brushScales[b] = prefs.getFloat("scale_${b.wire}", b.defaultScale).coerceIn(0.35f, 5.0f)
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
        canvasView.toolState = ToolState(
            brush = brush,
            color = brushColors[brush] ?: PaletteColor.BLACK,
            widthScale = brushScales[brush] ?: 1f,
            smoothing = defaultSmoothingFor(brush),
            flow = 1.0f,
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
            smoothing = defaultSmoothingFor(brush),
            flow = 1.0f,
            eraserMode = false,
        )
        syncRailVisuals()
        canvasView.pulseUiView(leftRail)
        prefs.edit().putInt("active_brush", brush.wire).apply()
    }

    internal fun selectColor(color: PaletteColor) {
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

    private fun applyScreenState(next: ScreenState) {
        val prev = screenState
        screenState = next
        when (next) {
            is ScreenState.Canvas -> {
                val chromeVis = if (next.focusMode) View.GONE else View.VISIBLE
                topBar.visibility = chromeVis
                topDivider.visibility = chromeVis
                leftRail.visibility = chromeVis
                railDivider.visibility = chromeVis
                focusExitBtn.visibility = if (next.focusMode) View.VISIBLE else View.GONE
                directoryView.visibility = View.GONE
                syncChromeInsets()
                if (prev is ScreenState.Directory) {
                    canvasView.onOverlayVisible(false)
                    canvasView.settleRegion(null)
                }
                if (canvasView.hasSelection) syncSelectionBar()
            }
            ScreenState.Directory -> {
                canvasView.onOverlayVisible(true)
                directoryView.refresh(currentNotebook?.id)
                directoryView.visibility = View.VISIBLE
                directoryView.bringToFront()
                overlayHost.bringToFront()
                canvasView.pulseUiView(directoryView)
            }
        }
    }

    private fun toggleFocusMode(enable: Boolean) {
        applyScreenState(ScreenState.Canvas(focusMode = enable))
    }

    internal fun syncRailVisuals() {
        val st = canvasView.toolState
        val m = canvasView.mode
        val drawing = m == EditorMode.DRAW && !st.eraserMode
        for ((brush, btn) in brushButtons) {
            val sel = drawing && st.brush == brush
            val col = brushColors[brush] ?: PaletteColor.BLACK
            val key = BrushVisualKey(brush, col, sel)
            if (lastBrushKey[brush] != key) {
                lastBrushKey[brush] = key
                btn.markActive(sel)
                btn.setImageDrawable(cachedBrushDrawables.getOrPut(key) { buildBrushBadge(brush, col, sel) })
            }
        }
        eraserBtn.markActive(m == EditorMode.ERASER || st.eraserMode)
        lassoBtn.markActive(m == EditorMode.LASSO)
        shapeBtn.markActive(m == EditorMode.SHAPE)
        textBtn.markActive(m == EditorMode.TEXT)
        fillBtn.markActive(m == EditorMode.FILL)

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

    // ── Directory Navigation, Title & Thumbnails ──────────────────────────────

    internal fun showDirectory() {
        flushSaveSync()
        saveThumbnailForCurrent()
        overlayHost.dismiss()
        if (canvasView.hasSelection) canvasView.clearSelection()
        canvasView.cancelTransientGestures()
        applyScreenState(ScreenState.Directory)
    }

    internal fun hideDirectory() {
        if (screenState !is ScreenState.Directory) return
        applyScreenState(ScreenState.Canvas(focusMode = false))
    }

    private fun renameCurrentNotebook() {
        val cur = currentNotebook ?: return
        showPromptOverlay(overlayHost, "Rename sketch", cur.title) { newName ->
            store.renameNotebook(cur.id, newName)
            currentNotebook = cur.copy(title = newName)
            syncTitleDisplay()
            overlayHost.dismiss()
        }
    }

    internal fun syncTitleDisplay() {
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

    internal fun syncCurrentNotebookFromStore() {
        val curId = currentNotebook?.id ?: return
        val fresh = store.listNotebooks().firstOrNull { it.id == curId }
        if (fresh != null) {
            currentNotebook = fresh
            syncTitleDisplay()
        }
    }

    internal fun saveThumbnailForCurrent() {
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

    // ── Export & Persistence ──────────────────────────────────────────────────

    internal fun safeFileName(): String =
        (currentNotebook?.title ?: "sketch").replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').ifEmpty { "sketch" }

    internal fun launchExport(req: Int, mime: String, fileName: String) {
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

    internal fun switchToNotebook(meta: NotebookMeta) {
        if (meta.id == currentNotebook?.id) return
        flushSaveSync()
        saveThumbnailForCurrent()
        openNotebook(meta)
    }

    internal fun openNotebook(meta: NotebookMeta) {
        currentNotebook = meta
        prefs.edit().putString("last_notebook_id", meta.id).apply()
        syncTitleDisplay()
        canvasView.document = store.loadDocument(meta.id)
        canvasView.fitToContent()
        syncHeaderButtons()
    }

    private fun scheduleAutosave() {
        val id = currentNotebook?.id ?: return
        // Coalesce rapid consecutive strokes into one background SQLite write after 1.2s pause.
        canvasView.removeCallbacks(autosaveRunnable)
        autosaveState = AutosaveState.Debouncing(id)
        canvasView.postDelayed(autosaveRunnable, 1200L)
    }

    internal fun flushSaveSync() {
        if (autosaveState is AutosaveState.Debouncing) {
            canvasView.removeCallbacks(autosaveRunnable)
            autosaveState = AutosaveState.Clean
        }
        val id = currentNotebook?.id ?: return
        val snap = canvasView.document.snapshot()
        // Submit onto the single-threaded FIFO saveExecutor and await completion so any older
        // queued async write finishes BEFORE this latest snapshot commits (zero stale overwrite).
        runCatching {
            saveExecutor.submit { runCatching { store.saveSnapshot(id, snap) } }.get()
        }.onFailure {
            runCatching { store.saveSnapshot(id, snap) }
        }
    }

    companion object {
        internal const val REQ_EXPORT_PNG = 101
        internal const val REQ_EXPORT_SVG = 102
    }
}
