package org.sketchfield.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.OutputStreamWriter
import kotlin.math.roundToInt
import org.sketchfield.platform.android.NotebookMeta
import org.sketchfield.platform.android.SqliteNotebookStore
import org.sketchfield.v2.export.V2SvgExport
import org.sketchfield.v2.ink.PaletteColor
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
    private lateinit var sessionController: NotebookSessionController
    private val debugHarness by lazy { DebugHarnessController(this) }

    private lateinit var topBar: LinearLayout
    private lateinit var topDivider: View
    private lateinit var workspace: LinearLayout
    private lateinit var leftRail: View
    private lateinit var railDivider: View
    private lateinit var focusExitBtn: ImageButton
    private lateinit var selectionBar: LinearLayout
    internal lateinit var titleButton: TextView
    internal lateinit var folderSubLabel: TextView
    private lateinit var zoomHudPill: TextView
    private lateinit var undoBtn: ImageButton
    private lateinit var redoBtn: ImageButton
    private lateinit var layersBadge: TextView
    internal lateinit var brushButtons: Map<ProductBrush, ImageButton>
    internal lateinit var eraserBtn: ImageButton
    private lateinit var lassoBtn: ImageButton
    internal lateinit var shapeBtn: ImageButton
    private lateinit var textBtn: ImageButton
    private lateinit var fillBtn: ImageButton
    private lateinit var quickColorBtns: List<ImageButton>

    private sealed interface ScreenState {
        data class Canvas(val focusMode: Boolean = false) : ScreenState
        data object Directory : ScreenState
    }

    internal val studioPrefs: StudioPreferences by lazy {
        StudioPreferences(getSharedPreferences("sketchfield-v2", Context.MODE_PRIVATE))
    }

    internal var currentNotebook: NotebookMeta? = null
    private var screenState: ScreenState = ScreenState.Canvas(focusMode = false)
    internal var railOnRight = false
    internal val collapsedTreeFolders = HashSet<String>()
    private val brushColors = HashMap<ProductBrush, PaletteColor>()
    internal val brushScales = HashMap<ProductBrush, Float>()
    internal var stylusProfile: StylusProfile = StylusProfile.DEFAULT

    // Cached rail button state so tapping a brush never rebuilds unchanged drawables (zero UI lag!).
    private data class BrushVisualKey(
        val brush: ProductBrush,
        val color: PaletteColor,
        val selected: Boolean,
        val sizeBucket: Int,
    )
    private data class ShapeVisualKey(val kind: org.sketchfield.v2.tools.ShapeKind, val style: org.sketchfield.v2.tools.LineStyle)
    private val lastBrushKey = HashMap<ProductBrush, BrushVisualKey>()
    private val cachedBrushDrawables = HashMap<BrushVisualKey, Drawable>()
    private var lastShapeKey: ShapeVisualKey? = null
    private val cachedShapeDrawables = HashMap<ShapeVisualKey, Drawable>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SqliteNotebookStore(this)
        loadBrushPrefs()
        railOnRight = studioPrefs.railOnRight

        val root = FrameLayout(this)

        // Full-bleed canvas fills 100% behind floating toolbars so toggling Focus mode or swapping
        // rail sides NEVER shifts or resizes the canvas — it simply uncovers the area behind chrome.
        val canvasStage = FrameLayout(this)
        canvasView = SketchCanvasView(this, createFastInkBridge()).apply {
            rotationLocked = studioPrefs.rotationLocked
            shapeRecognition = studioPrefs.shapeRecognition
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
        sessionController = NotebookSessionController(
            store = store,
            canvasView = canvasView,
            currentNotebookId = { currentNotebook?.id },
            onThumbnailSaved = {
                if (screenState is ScreenState.Directory) {
                    directoryView.refresh(currentNotebook?.id)
                }
            },
        )

        val chrome = StudioChromeBuilder.build(this)
        topBar = chrome.topBar.apply { isClickable = true }
        leftRail = chrome.leftRail.apply { isClickable = true }
        selectionBar = chrome.selectionBar
        titleButton = chrome.titleButton
        folderSubLabel = chrome.folderSubLabel
        zoomHudPill = chrome.zoomHudPill
        undoBtn = chrome.undoBtn
        redoBtn = chrome.redoBtn
        layersBadge = chrome.layersBadge
        brushButtons = chrome.brushButtons
        eraserBtn = chrome.eraserBtn
        lassoBtn = chrome.lassoBtn
        shapeBtn = chrome.shapeBtn
        textBtn = chrome.textBtn
        fillBtn = chrome.fillBtn
        quickColorBtns = chrome.quickColorBtns

        canvasStage.addView(selectionBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        root.addView(canvasStage, FrameLayout.LayoutParams(-1, -1))

        // Floating chrome overlay (top bar + side tool rail; transparent non-clickable open center)
        val chromeShell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        topDivider = einkDivider()
        chromeShell.addView(topBar, LinearLayout.LayoutParams(-1, dp(50)))
        chromeShell.addView(topDivider, LinearLayout.LayoutParams(-1, dp(1.5f).coerceAtLeast(2)))

        workspace = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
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
        window.setBackgroundDrawable(null)

        // Put surrounding UI chrome on fast BOOX BSR mode (replaces slow ~300 ms Regal on taps).
        canvasView.configureFastUiChrome(topBar)
        canvasView.configureFastUiChrome(leftRail)
        canvasView.configureFastUiChrome(selectionBar)
        canvasView.configureFastUiChrome(directoryView)
        canvasView.configureFastUiChrome(overlayHost)
        syncChromeInsets()

        applyInitialState()
        val isDebuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        when {
            isDebuggable && intent.getBooleanExtra(EXTRA_BENCH_HEAVY, false) -> debugHarness.openBenchHeavyFixture()
            isDebuggable && intent.getBooleanExtra(EXTRA_DEMO_SHOWCASE, false) -> debugHarness.openDemoShowcaseFixture()
            isDebuggable && intent.getBooleanExtra(EXTRA_BENCH_BLANK, false) -> debugHarness.openBlankParityFixture()
            else -> openLastOrCreateNotebook()
        }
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
        studioPrefs.railOnRight = railOnRight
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

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            if (::canvasView.isInitialized) canvasView.trimMemory(hidden = true)
            if (::directoryView.isInitialized) directoryView.clearThumbnailCache()
        } else if (level >= TRIM_MEMORY_RUNNING_LOW) {
            if (::canvasView.isInitialized) canvasView.trimMemory(hidden = false)
        }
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
        debugHarness.unregister()
        directoryView.clearThumbnailCache()
        canvasView.releaseResources()
        sessionController.shutdown()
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

    internal fun toggleEditorMode(target: EditorMode) {
        setEditorMode(if (canvasView.mode == target) EditorMode.DRAW else target)
    }

    internal fun setEditorMode(target: EditorMode) {
        canvasView.mode = target
        syncRailVisuals()
        canvasView.pulseUiView(leftRail)
    }

    internal fun transformSelection(scale: Double, rotateRad: Double) {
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
            brushColors[b] = studioPrefs.brushColor(b, defColor)
            brushScales[b] = studioPrefs.brushScale(b)
        }
        stylusProfile = studioPrefs.stylusProfile
    }

    private fun applyInitialState() {
        val brush = studioPrefs.activeBrush
        canvasView.lineStyle = studioPrefs.lineStyle
        canvasView.paperPattern = studioPrefs.paperPattern
        canvasView.toolState = ToolState(
            brush = brush,
            color = brushColors[brush] ?: PaletteColor.BLACK,
            widthScale = brushScales[brush] ?: 1f,
            smoothing = defaultSmoothingFor(brush),
            flow = 1.0f,
            pressureFeel = studioPrefs.pressureFeel,
            stylusProfile = stylusProfile,
            eraserStyle = studioPrefs.eraserStyle,
            eraserRadiusPx = studioPrefs.eraserRadiusPx,
            paperTone = studioPrefs.paperTone,
        )
        syncRailVisuals()
        syncHeaderButtons()
        syncZoomHud()
    }

    internal fun onBrushTapped(brush: ProductBrush) {
        val cur = canvasView.toolState
        if (canvasView.mode == EditorMode.DRAW && !cur.eraserMode && cur.brush == brush) {
            showBrushTuneOverlay(anchorView = brushButtons[brush])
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
        studioPrefs.activeBrush = brush
    }

    internal fun selectColor(color: PaletteColor) {
        val cur = canvasView.toolState
        brushColors[cur.brush] = color
        if (canvasView.mode == EditorMode.ERASER) canvasView.mode = EditorMode.DRAW
        canvasView.toolState = cur.copy(color = color, eraserMode = false)
        syncRailVisuals()
        canvasView.pulseUiView(leftRail)
        studioPrefs.setBrushColor(cur.brush, color)
    }

    internal fun performUndo() {
        if (canvasView.document.undo()) canvasView.notifyExternalEdit()
    }

    internal fun performRedo() {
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

    internal fun toggleFocusMode(enable: Boolean) {
        applyScreenState(ScreenState.Canvas(focusMode = enable))
    }

    internal fun syncRailVisuals() {
        val st = canvasView.toolState
        val m = canvasView.mode
        val drawing = m == EditorMode.DRAW && !st.eraserMode
        for ((brush, btn) in brushButtons) {
            val sel = drawing && st.brush == brush
            val col = brushColors[brush] ?: PaletteColor.BLACK
            val scale = brushScales[brush] ?: brush.defaultScale
            val bucket = brush.sizeBucket(scale)
            val key = BrushVisualKey(brush, col, sel, bucket)
            if (lastBrushKey[brush] != key) {
                lastBrushKey[brush] = key
                btn.markActive(sel)
                btn.setImageDrawable(cachedBrushDrawables.getOrPut(key) { buildBrushBadge(brush, col, sel, bucket) })
            }
        }
        eraserBtn.markActive(m == EditorMode.ERASER || st.eraserMode)
        lassoBtn.markActive(m == EditorMode.LASSO)
        shapeBtn.markActive(m == EditorMode.SHAPE)
        val shapeKey = ShapeVisualKey(canvasView.shapeKind, canvasView.lineStyle)
        if (lastShapeKey != shapeKey) {
            lastShapeKey = shapeKey
            shapeBtn.imageTintList = null
            shapeBtn.setImageDrawable(cachedShapeDrawables.getOrPut(shapeKey) { buildShapeBadge(shapeKey.kind, shapeKey.style) })
        }
        textBtn.markActive(m == EditorMode.TEXT)
        fillBtn.markActive(m == EditorMode.FILL)

        PaletteColor.quickDefaults.forEachIndexed { idx, color ->
            quickColorBtns[idx].markActive(!st.eraserMode && st.color == color)
        }
    }

    internal fun syncHeaderButtons() {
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

    internal fun syncSelectionBar() {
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

    internal fun renameCurrentNotebook() {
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

    internal fun saveThumbnailForCurrent() = sessionController.saveThumbnailAsync()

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
        val lastId = studioPrefs.lastNotebookId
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
        studioPrefs.lastNotebookId = meta.id
        syncTitleDisplay()
        canvasView.document = store.loadDocument(meta.id)
        canvasView.fitToContent()
        syncHeaderButtons()
    }

    private fun scheduleAutosave() = sessionController.scheduleAutosave()

    internal fun flushSaveSync() = sessionController.flushSaveSync()

    companion object {
        internal const val REQ_EXPORT_PNG = 101
        internal const val REQ_EXPORT_SVG = 102
        internal const val EXTRA_BENCH_HEAVY = "sketchfield.bench_heavy"
        internal const val EXTRA_DEMO_SHOWCASE = "sketchfield.demo_showcase"
        internal const val EXTRA_BENCH_BLANK = "sketchfield.bench_blank"
        internal const val ACTION_BENCH_CMD = "org.sketchfield.BENCH_CMD"
    }
}
