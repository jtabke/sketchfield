package org.sketchfield.app

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.sketchfield.platform.android.NotebookMeta
import org.sketchfield.platform.android.SqliteNotebookStore
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.Layer
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.PressureFeel
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusCalibration
import org.sketchfield.v2.tools.ToolState

/**
 * Sketchfield v2 Product Sketching Studio.
 * Single-Activity, E Ink-first UI with zero nested PopupWindows, micro-labeled Product Sketching
 * left rail, Copic grayscale + White highlight swatches, 1-tap Clear Layer, Isometric 30° paper,
 * and zero-flash BOOX raw ink + O(1) tiled WYSIWYG rendering.
 */
class StudioActivity : Activity() {

    private lateinit var store: SqliteNotebookStore
    private lateinit var canvasView: SketchCanvasView
    private lateinit var overlayHost: OverlayHost
    private lateinit var titleButton: TextView
    private lateinit var undoBtn: TextView
    private lateinit var redoBtn: TextView
    private lateinit var zoomBtn: TextView
    private lateinit var layersBtn: TextView
    private lateinit var paperBtn: TextView
    private lateinit var brushButtons: Map<ProductBrush, ImageButton>
    private lateinit var eraserBtn: ImageButton
    private lateinit var quickColorBtns: List<ImageButton>
    private lateinit var tuneBtn: TextView

    private val saveExecutor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("sketchfield-v2", Context.MODE_PRIVATE) }

    private var currentNotebook: NotebookMeta? = null
    private val brushColors = HashMap<ProductBrush, PaletteColor>()
    private val brushScales = HashMap<ProductBrush, Float>()
    private val brushSmooth = HashMap<ProductBrush, Float>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SqliteNotebookStore(this)
        loadBrushPrefs()

        val root = FrameLayout(this).apply { setBackgroundColor(Color.WHITE) }
        val shell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(shell, FrameLayout.LayoutParams(-1, -1))

        shell.addView(buildTopBar(), LinearLayout.LayoutParams(-1, dp(48)))
        shell.addView(divider(horizontal = true), LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)))

        val workspace = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        workspace.addView(buildLeftRail(), LinearLayout.LayoutParams(dp(58), -1))
        workspace.addView(divider(horizontal = false), LinearLayout.LayoutParams(dp(1).coerceAtLeast(1), -1))

        canvasView = SketchCanvasView(this, createFastInkBridge()).apply {
            onDocumentMutated = {
                syncHeaderButtons()
                scheduleAutosave()
            }
            onCameraChanged = { syncZoomLabel() }
            onTwoFingerUndo = { performUndo() }
            onThreeFingerRedo = { performRedo() }
        }
        workspace.addView(canvasView, LinearLayout.LayoutParams(0, -1, 1f))
        shell.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))

        overlayHost = OverlayHost(this) { visible ->
            canvasView.onOverlayVisible(visible)
        }
        root.addView(overlayHost, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        applyInitialState()
        openLastOrCreateNotebook()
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
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        saveExecutor.shutdown()
        super.onDestroy()
    }

    // ── Top Bar ───────────────────────────────────────────────────────────────

    private fun buildTopBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.WHITE)
        setPadding(dp(8), dp(4), dp(8), dp(4))

        titleButton = chipButton("Sketch") { showNotebooksOverlay() }.apply {
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        addView(titleButton, LinearLayout.LayoutParams(-2, dp(36)))

        addView(View(this@StudioActivity), LinearLayout.LayoutParams(0, 1, 1f))

        undoBtn = chipButton("Undo") { performUndo() }
        redoBtn = chipButton("Redo") { performRedo() }
        zoomBtn = chipButton("100%") { canvasView.resetZoom() }
        val fitBtn = chipButton("Fit") { canvasView.fitToContent() }
        layersBtn = chipButton("Layers") { showLayersOverlay() }
        paperBtn = chipButton("Paper") { showPaperOverlay() }
        val refreshBtn = chipButton("Refresh") { canvasView.fullRefresh() }

        listOf(undoBtn, redoBtn, fitBtn, zoomBtn, layersBtn, paperBtn, refreshBtn).forEach { btn ->
            addView(btn, LinearLayout.LayoutParams(-2, dp(36)).apply { marginStart = dp(6) })
        }
    }

    // ── Left Product-Sketching Rail ───────────────────────────────────────────

    private fun buildLeftRail(): View = ScrollView(this).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        setBackgroundColor(Color.WHITE)

        val col = LinearLayout(this@StudioActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(6), dp(4), dp(10))
        }

        val map = LinkedHashMap<ProductBrush, ImageButton>()
        for (brush in ProductBrush.entries) {
            val btn = ImageButton(this@StudioActivity).apply {
                contentDescription = "${brush.displayName}: ${brush.roleLabel}"
                scaleType = android.widget.ImageView.ScaleType.CENTER
                setPadding(0, 0, 0, 0)
                setOnClickListener { onBrushTapped(brush) }
            }
            map[brush] = btn
            col.addView(btn, LinearLayout.LayoutParams(dp(50), dp(48)).apply { bottomMargin = dp(4) })
        }
        brushButtons = map

        col.addView(divider(horizontal = true), LinearLayout.LayoutParams(dp(34), dp(1).coerceAtLeast(1)).apply {
            topMargin = dp(4); bottomMargin = dp(6)
        })

        eraserBtn = ImageButton(this@StudioActivity).apply {
            contentDescription = "Eraser"
            scaleType = android.widget.ImageView.ScaleType.CENTER
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                val cur = canvasView.toolState
                canvasView.toolState = cur.copy(eraserMode = !cur.eraserMode)
                syncRailVisuals()
            }
        }
        col.addView(eraserBtn, LinearLayout.LayoutParams(dp(50), dp(44)).apply { bottomMargin = dp(6) })

        col.addView(divider(horizontal = true), LinearLayout.LayoutParams(dp(34), dp(1).coerceAtLeast(1)).apply {
            bottomMargin = dp(6)
        })

        // 4 Quick Color Swatches: Black, Cool Gray 7, Cool Gray 2, White Gelly Roll
        val quickBtns = ArrayList<ImageButton>(4)
        for (color in PaletteColor.quickDefaults) {
            val btn = ImageButton(this@StudioActivity).apply {
                contentDescription = color.label
                scaleType = android.widget.ImageView.ScaleType.CENTER
                setPadding(0, 0, 0, 0)
                setOnClickListener { selectColor(color) }
            }
            quickBtns.add(btn)
            col.addView(btn, LinearLayout.LayoutParams(dp(42), dp(34)).apply { bottomMargin = dp(4) })
        }
        quickColorBtns = quickBtns

        tuneBtn = chipButton("Tune") { showBrushTuneOverlay() }.apply {
            textSize = 11f
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        col.addView(tuneBtn, LinearLayout.LayoutParams(dp(48), dp(34)).apply { topMargin = dp(4) })

        addView(col, FrameLayout.LayoutParams(-1, -2))
    }

    // ── Tool & Brush State ────────────────────────────────────────────────────

    private fun loadBrushPrefs() {
        for (b in ProductBrush.entries) {
            val defColor = when (b) {
                ProductBrush.PENCIL -> PaletteColor.GRAY_DARK
                ProductBrush.MARKER -> PaletteColor.GRAY_LIGHT
                else -> PaletteColor.BLACK
            }
            val defSmooth = if (b == ProductBrush.PENCIL || b == ProductBrush.CONTOUR) 0.15f else 0f
            brushColors[b] = PaletteColor.decode(prefs.getInt("col_${b.wire}", defColor.wire))
            brushScales[b] = prefs.getFloat("scale_${b.wire}", b.defaultScale).coerceIn(0.4f, 3.0f)
            brushSmooth[b] = prefs.getFloat("smooth_${b.wire}", defSmooth).coerceIn(0f, 1f)
        }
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
            smoothing = brushSmooth[brush] ?: 0f,
            pressureFeel = feel,
            paperTone = tone,
        )
        syncRailVisuals()
        syncHeaderButtons()
        syncZoomLabel()
    }

    private fun onBrushTapped(brush: ProductBrush) {
        val cur = canvasView.toolState
        if (!cur.eraserMode && cur.brush == brush) {
            showBrushTuneOverlay()
            return
        }
        prefs.edit().putInt("active_brush", brush.wire).apply()
        canvasView.toolState = cur.copy(
            brush = brush,
            color = brushColors[brush] ?: PaletteColor.BLACK,
            widthScale = brushScales[brush] ?: 1f,
            smoothing = brushSmooth[brush] ?: 0f,
            eraserMode = false,
        )
        syncRailVisuals()
    }

    private fun selectColor(color: PaletteColor) {
        val cur = canvasView.toolState
        brushColors[cur.brush] = color
        prefs.edit().putInt("col_${cur.brush.wire}", color.wire).apply()
        canvasView.toolState = cur.copy(color = color, eraserMode = false)
        syncRailVisuals()
    }

    private fun performUndo() {
        if (canvasView.document.undo()) {
            canvasView.notifyExternalEdit()
        }
    }

    private fun performRedo() {
        if (canvasView.document.redo()) {
            canvasView.notifyExternalEdit()
        }
    }

    private fun syncRailVisuals() {
        val st = canvasView.toolState
        for ((brush, btn) in brushButtons) {
            val selected = !st.eraserMode && st.brush == brush
            btn.background = railSlotBg(selected)
            btn.setImageDrawable(buildBrushBadge(brush, brushColors[brush] ?: PaletteColor.BLACK, selected))
        }
        eraserBtn.background = railSlotBg(st.eraserMode)
        eraserBtn.setImageDrawable(buildEraserBadge(st.eraserMode))

        PaletteColor.quickDefaults.forEachIndexed { idx, color ->
            val btn = quickColorBtns[idx]
            val selected = !st.eraserMode && st.color == color
            btn.background = railSlotBg(selected)
            btn.setImageDrawable(colorSwatch(color, dp(19)))
        }
    }

    private fun syncHeaderButtons() {
        val doc = canvasView.document
        undoBtn.isEnabled = doc.canUndo
        undoBtn.alpha = if (doc.canUndo) 1f else 0.38f
        redoBtn.isEnabled = doc.canRedo
        redoBtn.alpha = if (doc.canRedo) 1f else 0.38f
        layersBtn.text = "Layers (${doc.layers.size})"
        paperBtn.text = if (canvasView.paperPattern == PaperPattern.NONE) "Paper" else canvasView.paperPattern.label
    }

    private fun syncZoomLabel() {
        zoomBtn.text = "${(canvasView.camera.scale * 100.0).roundToInt()}%"
    }

    // ── Overlays (Zero PopupWindows — Root OverlayHost Only!) ─────────────────

    private fun showBrushTuneOverlay() {
        val st = canvasView.toolState
        val brush = st.brush
        var curScale = st.widthScale
        var curSmooth = st.smoothing
        var curColor = st.color
        var curFeel = st.pressureFeel

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Unmistakable Brush Identity Header
        box.addView(TextView(this).apply {
            text = "${brush.displayName}  ·  ${brush.roleLabel}"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
        })

        // Curved live squiggle preview card (mid-gray backdrop when White ink is selected!)
        val previewView = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_XY
        }
        val sizeLabel = TextView(this).apply {
            textSize = 13f
            setTextColor(MUTED)
            setPadding(0, dp(10), 0, dp(4))
        }
        fun refreshPreview() {
            val midPx = brush.widthAt(0.55f, curScale)
            sizeLabel.text = "Size: ${"%.1f".format(midPx)} px (${"%.1f".format(curScale)}×)"
            previewView.background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(if (curColor == PaletteColor.WHITE) Color.rgb(208, 208, 208) else Color.WHITE)
                setStroke(dp(1).coerceAtLeast(1), Color.rgb(180, 180, 180))
            }
            previewView.setImageDrawable(SquigglePreviewDrawable(brush, curColor, curScale))
        }
        refreshPreview()

        box.addView(sizeLabel)
        box.addView(previewView, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(6) })

        val sizeSlider = SeekBar(this).apply {
            max = 26 // 0.4 .. 3.0 in 0.1 steps
            progress = ((curScale - 0.4f) * 10f).roundToInt().coerceIn(0, 26)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    curScale = (4 + value) / 10f
                    refreshPreview()
                    if (fromUser) {
                        brushScales[brush] = curScale
                        prefs.edit().putFloat("scale_${brush.wire}", curScale).apply()
                        canvasView.toolState = canvasView.toolState.copy(widthScale = curScale)
                    }
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        box.addView(sizeSlider, LinearLayout.LayoutParams(-1, dp(40)))

        // Smoothing slider
        val smoothLabel = TextView(this).apply {
            text = "Smoothing: ${(curSmooth * 100f).roundToInt()}%"
            textSize = 13f
            setTextColor(MUTED)
            setPadding(0, dp(6), 0, dp(2))
        }
        box.addView(smoothLabel)
        val smoothSlider = SeekBar(this).apply {
            max = 10
            progress = (curSmooth * 10f).roundToInt().coerceIn(0, 10)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    curSmooth = value / 10f
                    smoothLabel.text = "Smoothing: ${value * 10}%"
                    if (fromUser) {
                        brushSmooth[brush] = curSmooth
                        prefs.edit().putFloat("smooth_${brush.wire}", curSmooth).apply()
                        canvasView.toolState = canvasView.toolState.copy(smoothing = curSmooth)
                    }
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        box.addView(smoothSlider, LinearLayout.LayoutParams(-1, dp(38)))

        // Pressure Feel pills
        box.addView(TextView(this).apply {
            text = "Pressure feel"
            textSize = 13f
            setTextColor(MUTED)
            setPadding(0, dp(6), 0, dp(4))
        })
        val feelRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val feelBtns = ArrayList<TextView>()
        fun refreshFeel() {
            PressureFeel.entries.forEachIndexed { i, f ->
                feelBtns[i].background = pillBg(f == curFeel)
                feelBtns[i].typeface = if (f == curFeel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
        }
        PressureFeel.entries.forEachIndexed { idx, f ->
            val b = chipButton(f.label) {
                curFeel = f
                prefs.edit().putInt("pressure_feel", f.wire).apply()
                canvasView.toolState = canvasView.toolState.copy(pressureFeel = f)
                refreshFeel()
            }
            feelBtns.add(b)
            feelRow.addView(b, LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                if (idx > 0) marginStart = dp(6)
            })
        }
        refreshFeel()
        box.addView(feelRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        // 13-Color Copic & Highlight Palette
        val colorHeading = TextView(this).apply {
            text = "Color: ${curColor.label}"
            textSize = 13f
            setTextColor(MUTED)
            setPadding(0, dp(4), 0, dp(6))
        }
        box.addView(colorHeading)
        val rows = listOf(PaletteColor.grayscaleRow, PaletteColor.coolRow, PaletteColor.warmRow, PaletteColor.earthRow)
        for (group in rows) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in group) {
                val sw = ImageButton(this).apply {
                    contentDescription = c.label
                    scaleType = android.widget.ImageView.ScaleType.CENTER
                    background = railSlotBg(c == curColor)
                    setImageDrawable(colorSwatch(c, dp(22)))
                    setOnClickListener {
                        curColor = c
                        colorHeading.text = "Color: ${c.label}"
                        selectColor(c)
                        refreshPreview()
                        overlayHost.dismiss()
                    }
                }
                row.addView(sw, LinearLayout.LayoutParams(dp(48), dp(46)).apply { marginEnd = dp(6) })
            }
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }

        overlayHost.showCard(box, gravity = Gravity.START or Gravity.CENTER_VERTICAL, maxWidthDp = 340, marginStartDp = 66)
    }

    private fun showLayersOverlay() {
        val doc = canvasView.document
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Layers"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(chipButton("Done") { overlayHost.dismiss() })
        box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        // Layers top-to-bottom (highest Z first)
        val stack = doc.layers.reversed()
        for (layer in stack) {
            val isActive = layer.id == doc.activeLayerId
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg(isActive)
                setPadding(dp(10), dp(6), dp(6), dp(6))
                setOnClickListener {
                    doc.selectLayer(layer.id)
                    canvasView.syncFastInk()
                    showLayersOverlay()
                }
            }
            val label = TextView(this).apply {
                text = buildString {
                    append(layer.name)
                    if (!layer.visible) append(" (hidden)")
                    if (layer.locked) append(" [locked]")
                    if (layer.opacity < 0.99f) append(" · ${(layer.opacity * 100).roundToInt()}%")
                }
                textSize = 14f
                typeface = if (isActive) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (layer.visible) INK else MUTED)
            }
            row.addView(label, LinearLayout.LayoutParams(0, -2, 1f))

            row.addView(chipButton(if (layer.visible) "Hide" else "Show") {
                if (doc.setLayerVisible(layer.id, !layer.visible)) {
                    canvasView.notifyExternalEdit()
                    showLayersOverlay()
                }
            }.apply { textSize = 11.5f }, LinearLayout.LayoutParams(-2, dp(32)).apply { marginEnd = dp(4) })

            row.addView(chipButton(if (layer.locked) "Unlock" else "Lock") {
                if (doc.setLayerLocked(layer.id, !layer.locked)) {
                    canvasView.notifyExternalEdit()
                    showLayersOverlay()
                }
            }.apply { textSize = 11.5f }, LinearLayout.LayoutParams(-2, dp(32)).apply { marginEnd = dp(4) })

            // In-root layer actions (NEVER uses a nested PopupWindow -> zero BadTokenException!)
            row.addView(chipButton("⋮") { showLayerActionsOverlay(layer) }.apply {
                textSize = 14f
                setPadding(dp(10), dp(2), dp(10), dp(2))
            }, LinearLayout.LayoutParams(-2, dp(32)))

            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }

        // Active layer opacity slider
        val active = doc.activeLayer
        val opLabel = TextView(this).apply {
            text = "${active.name} opacity: ${(active.opacity * 100f).roundToInt()}%"
            textSize = 13f
            setTextColor(MUTED)
            setPadding(0, dp(6), 0, dp(2))
        }
        box.addView(opLabel)
        val opSlider = SeekBar(this).apply {
            max = 90
            progress = ((active.opacity * 100f).roundToInt() - 10).coerceIn(0, 90)
            isEnabled = !active.locked
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    val pct = 10 + value
                    opLabel.text = "${active.name} opacity: $pct%"
                    if (fromUser && doc.setLayerOpacity(active.id, pct / 100f)) {
                        canvasView.notifyExternalEdit()
                    }
                }
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }
        box.addView(opSlider, LinearLayout.LayoutParams(-1, dp(38)).apply { bottomMargin = dp(8) })

        // Footer: + New layer & 1-tap Clear layer
        val footer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val addBtn = chipButton("+ New layer") {
            val nextNum = doc.layers.size + 1
            if (doc.addLayer("Layer $nextNum") != null) {
                canvasView.notifyExternalEdit()
                showLayersOverlay()
            }
        }.apply {
            isEnabled = doc.layers.size < Layer.LIMIT
            typeface = Typeface.DEFAULT_BOLD
        }
        val clearBtn = chipButton("Clear layer") {
            if (doc.clearLayer(active.id)) {
                canvasView.notifyExternalEdit()
                showLayersOverlay()
            }
        }.apply {
            isEnabled = !active.locked
        }
        footer.addView(addBtn, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
        footer.addView(clearBtn, LinearLayout.LayoutParams(-2, dp(40)))
        box.addView(footer, LinearLayout.LayoutParams(-1, -2))

        overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 370, marginTopDp = 54, marginEndDp = 10)
    }

    private fun showLayerActionsOverlay(layer: Layer) {
        val doc = canvasView.document
        val idx = doc.layers.indexOfFirst { it.id == layer.id }
        if (idx < 0) return

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(chipButton("← Back") { showLayersOverlay() }, LinearLayout.LayoutParams(-2, dp(34)).apply { marginEnd = dp(10) })
        header.addView(TextView(this).apply {
            text = layer.name
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        fun actionRow(title: String, enabled: Boolean = true, onClick: () -> Unit) {
            val btn = chipButton(title) { onClick() }.apply {
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.38f
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            box.addView(btn, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
        }

        actionRow("Clear layer", enabled = !layer.locked) {
            if (doc.clearLayer(layer.id)) canvasView.notifyExternalEdit()
            showLayersOverlay()
        }
        actionRow("Duplicate layer", enabled = doc.layers.size < Layer.LIMIT) {
            if (doc.duplicateLayer(layer.id) != null) canvasView.notifyExternalEdit()
            showLayersOverlay()
        }
        actionRow("Merge down", enabled = idx > 0 && !layer.locked && !doc.layers[idx - 1].locked) {
            if (doc.mergeLayerDown(layer.id)) canvasView.notifyExternalEdit()
            showLayersOverlay()
        }
        actionRow("Move up", enabled = idx < doc.layers.lastIndex) {
            if (doc.moveLayer(layer.id, +1)) canvasView.notifyExternalEdit()
            showLayersOverlay()
        }
        actionRow("Move down", enabled = idx > 0) {
            if (doc.moveLayer(layer.id, -1)) canvasView.notifyExternalEdit()
            showLayersOverlay()
        }
        actionRow("Rename layer") { showPromptOverlay("Rename layer", layer.name) { newName ->
            if (doc.renameLayer(layer.id, newName)) canvasView.notifyExternalEdit()
            showLayersOverlay()
        } }
        actionRow("Delete layer", enabled = !layer.locked && doc.layers.size > 1) {
            if (doc.deleteLayer(layer.id)) canvasView.notifyExternalEdit()
            showLayersOverlay()
        }

        overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 300, marginTopDp = 54, marginEndDp = 10)
    }

    private fun showPaperOverlay() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        box.addView(TextView(this).apply {
            text = "Paper Tone & Drafting Grid"
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
            setPadding(0, 0, 0, dp(8))
        })

        box.addView(TextView(this).apply {
            text = "Surface tone"
            textSize = 13f
            setTextColor(MUTED)
            setPadding(0, 0, 0, dp(6))
        })
        val curTone = canvasView.toolState.paperTone
        for (tone in PaperTone.entries) {
            val btn = chipButton(tone.label) {
                prefs.edit().putInt("paper_tone", tone.wire).apply()
                canvasView.toolState = canvasView.toolState.copy(paperTone = tone)
                overlayHost.dismiss()
            }.apply {
                background = pillBg(tone == curTone)
                typeface = if (tone == curTone) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            box.addView(btn, LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(6) })
        }

        box.addView(TextView(this).apply {
            text = "Drafting grid"
            textSize = 13f
            setTextColor(MUTED)
            setPadding(0, dp(6), 0, dp(6))
        })
        val curPat = canvasView.paperPattern
        for (pat in PaperPattern.entries) {
            val btn = chipButton(pat.label) {
                prefs.edit().putInt("paper_pattern", pat.wire).apply()
                canvasView.paperPattern = pat
                syncHeaderButtons()
                overlayHost.dismiss()
            }.apply {
                background = pillBg(pat == curPat)
                typeface = if (pat == curPat) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            }
            box.addView(btn, LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(6) })
        }

        overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 280, marginTopDp = 54, marginEndDp = 10)
    }

    private fun showNotebooksOverlay() {
        flushSaveSync()
        val list = store.listNotebooks()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Notebooks"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(chipButton("+ New") {
            showPromptOverlay("New sketch", "Product Study ${list.size + 1}") { name ->
                val created = store.createNotebook(name)
                openNotebook(created)
                overlayHost.dismiss()
            }
        }.apply { typeface = Typeface.DEFAULT_BOLD })
        box.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        for (nb in list) {
            val active = nb.id == currentNotebook?.id
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = pillBg(active)
                setPadding(dp(10), dp(8), dp(6), dp(8))
                setOnClickListener {
                    openNotebook(nb)
                    overlayHost.dismiss()
                }
            }
            row.addView(TextView(this).apply {
                text = "${nb.title}  (${nb.strokeCount} strokes)"
                textSize = 14f
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(INK)
            }, LinearLayout.LayoutParams(0, -2, 1f))

            if (list.size > 1) {
                row.addView(chipButton("Del") {
                    store.deleteNotebook(nb.id)
                    if (active) openLastOrCreateNotebook()
                    showNotebooksOverlay()
                }.apply { textSize = 11.5f }, LinearLayout.LayoutParams(-2, dp(32)))
            }
            box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }

        overlayHost.showCard(box, gravity = Gravity.START or Gravity.TOP, maxWidthDp = 350, marginStartDp = 10, marginTopDp = 54)
    }

    private fun showPromptOverlay(title: String, initial: String, onAccept: (String) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        box.addView(TextView(this).apply {
            text = title
            textSize = 15.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(INK)
            setPadding(0, 0, 0, dp(8))
        })
        val input = EditText(this).apply {
            setText(initial)
            setSelection(initial.length)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(INK)
            background = pillBg(false)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        box.addView(input, LinearLayout.LayoutParams(-1, dp(44)).apply { bottomMargin = dp(10) })

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(chipButton("Cancel") { overlayHost.dismiss() }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
        row.addView(chipButton("Save") {
            val clean = input.text.toString().trim()
            if (clean.isNotEmpty()) onAccept(clean)
        }.apply { typeface = Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, dp(40), 1f))
        box.addView(row, LinearLayout.LayoutParams(-1, -2))

        overlayHost.showCard(box, gravity = Gravity.CENTER, maxWidthDp = 320)
    }

    // ── Notebook Persistence ──────────────────────────────────────────────────

    private fun openLastOrCreateNotebook() {
        val list = store.listNotebooks()
        val lastId = prefs.getString("last_notebook_id", null)
        val target = list.firstOrNull { it.id == lastId } ?: list.firstOrNull() ?: store.createNotebook("Product Sketch 1")
        openNotebook(target)
    }

    private fun openNotebook(meta: NotebookMeta) {
        currentNotebook = meta
        prefs.edit().putString("last_notebook_id", meta.id).apply()
        titleButton.text = meta.title
        canvasView.document = store.loadDocument(meta.id)
        canvasView.fitToContent()
        syncHeaderButtons()
    }

    private fun scheduleAutosave() {
        val id = currentNotebook?.id ?: return
        val snap = canvasView.document.snapshot()
        saveExecutor.execute {
            runCatching { store.saveSnapshot(id, snap) }
        }
    }

    private fun flushSaveSync() {
        val id = currentNotebook?.id ?: return
        val snap = canvasView.document.snapshot()
        runCatching { store.saveSnapshot(id, snap) }
    }

    // ── E Ink Vector Badges & UI Helpers ──────────────────────────────────────

    private fun chipButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        setTextColor(INK)
        gravity = Gravity.CENTER
        background = pillBg(false)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        setOnClickListener { onClick() }
    }

    private fun pillBg(selected: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(7).toFloat()
        setColor(if (selected) Color.rgb(232, 232, 232) else Color.WHITE)
        setStroke(dp(if (selected) 2f else 1f).coerceAtLeast(1), if (selected) INK else Color.rgb(175, 175, 175))
    }

    private fun railSlotBg(selected: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(8).toFloat()
        setColor(if (selected) Color.rgb(230, 230, 230) else Color.TRANSPARENT)
        if (selected) setStroke(dp(2f).coerceAtLeast(2), INK)
    }

    private fun divider(horizontal: Boolean): View = View(this).apply {
        setBackgroundColor(Color.rgb(210, 210, 210))
    }

    private fun colorSwatch(color: PaletteColor, sizePx: Int): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setSize(sizePx, sizePx)
        setColor(color.argb)
        setStroke(dp(1.2f).coerceAtLeast(1), INK)
    }

    private fun buildBrushBadge(brush: ProductBrush, color: PaletteColor, selected: Boolean): Drawable {
        val d = resources.displayMetrics.density
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = INK
            textSize = 8.5f * d
            textAlign = Paint.Align.CENTER
            isFakeBoldText = selected
        }
        val strokeP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * d
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            this.color = INK
        }
        val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = INK
        }
        val dotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = color.argb }
        val dotRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f * d
            this.color = if (color == PaletteColor.WHITE) INK else Color.WHITE
        }
        return object : Drawable() {
            override fun getIntrinsicWidth(): Int = dp(48)
            override fun getIntrinsicHeight(): Int = dp(46)
            override fun draw(canvas: Canvas) {
                val b = bounds
                val cx = b.exactCenterX()
                val top = b.top + 4f * d
                val s = 18f * d
                val x0 = cx - s * 0.5f
                val p = Path()
                when (brush) {
                    ProductBrush.PENCIL -> {
                        // Sharpened hexagonal graphite pencil
                        p.moveTo(cx, top)
                        p.lineTo(cx + 4.5f * d, top + 6f * d)
                        p.lineTo(cx + 4.5f * d, top + s)
                        p.lineTo(cx - 4.5f * d, top + s)
                        p.lineTo(cx - 4.5f * d, top + 6f * d)
                        p.close()
                        canvas.drawPath(p, strokeP)
                        val tip = Path().apply {
                            moveTo(cx, top); lineTo(cx + 2f * d, top + 3.2f * d); lineTo(cx - 2f * d, top + 3.2f * d); close()
                        }
                        canvas.drawPath(tip, fillP)
                    }
                    ProductBrush.FINELINER -> {
                        // Needle-tip Micron
                        canvas.drawLine(cx, top, cx, top + 4.5f * d, strokeP)
                        canvas.drawRect(cx - 1.8f * d, top + 4.5f * d, cx + 1.8f * d, top + 8f * d, strokeP)
                        canvas.drawRect(cx - 4f * d, top + 8f * d, cx + 4f * d, top + s, strokeP)
                    }
                    ProductBrush.CONTOUR -> {
                        // Bold tapered contour nib
                        val nib = Path().apply {
                            moveTo(cx, top)
                            quadTo(cx + 4f * d, top + 3.5f * d, cx + 3.5f * d, top + 7f * d)
                            lineTo(cx - 3.5f * d, top + 7f * d)
                            quadTo(cx - 4f * d, top + 3.5f * d, cx, top)
                            close()
                        }
                        canvas.drawPath(nib, fillP)
                        canvas.drawRect(cx - 4.5f * d, top + 7.5f * d, cx + 4.5f * d, top + s, strokeP)
                    }
                    ProductBrush.MARKER -> {
                        // Iconic Copic angled chisel tip
                        val chisel = Path().apply {
                            moveTo(cx - 4.5f * d, top + 5.5f * d)
                            lineTo(cx + 4.5f * d, top + 1f * d)
                            lineTo(cx + 4.5f * d, top + 8f * d)
                            lineTo(cx - 4.5f * d, top + 8f * d)
                            close()
                        }
                        canvas.drawPath(chisel, strokeP)
                        canvas.drawRect(cx - 5.5f * d, top + 8f * d, cx + 5.5f * d, top + s, strokeP)
                    }
                    ProductBrush.BRUSH -> {
                        // Sweeping pointed ink brush
                        val bristle = Path().apply {
                            moveTo(cx + 1f * d, top)
                            cubicTo(cx - 4f * d, top + 3f * d, cx - 4f * d, top + 9f * d, cx, top + 10.5f * d)
                            cubicTo(cx + 4.5f * d, top + 9.5f * d, cx + 3.5f * d, top + 4f * d, cx + 1f * d, top)
                            close()
                        }
                        canvas.drawPath(bristle, fillP)
                        canvas.drawRect(cx - 3.2f * d, top + 10.5f * d, cx + 3.2f * d, top + s, strokeP)
                    }
                }
                // Color badge dot in top-right
                canvas.drawCircle(x0 + s + 1.5f * d, top + 3.5f * d, 3.6f * d, dotFill)
                canvas.drawCircle(x0 + s + 1.5f * d, top + 3.5f * d, 3.6f * d, dotRing)
                // Crisp micro-label
                canvas.drawText(brush.shortLabel, cx, b.bottom - 3.5f * d, textPaint)
            }
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(cf: ColorFilter?) = Unit
            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun buildEraserBadge(selected: Boolean): Drawable {
        val d = resources.displayMetrics.density
        val strokeP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.6f * d; color = INK; strokeJoin = Paint.Join.ROUND
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = INK; textSize = 8.5f * d; textAlign = Paint.Align.CENTER; isFakeBoldText = selected
        }
        return object : Drawable() {
            override fun getIntrinsicWidth(): Int = dp(48)
            override fun getIntrinsicHeight(): Int = dp(42)
            override fun draw(canvas: Canvas) {
                val b = bounds; val cx = b.exactCenterX(); val top = b.top + 5f * d
                val p = Path().apply {
                    moveTo(cx - 2f * d, top)
                    lineTo(cx + 7f * d, top + 6f * d)
                    lineTo(cx + 1f * d, top + 14f * d)
                    lineTo(cx - 6f * d, top + 14f * d)
                    lineTo(cx - 8f * d, top + 8f * d)
                    close()
                }
                canvas.drawPath(p, strokeP)
                canvas.drawText("Erase", cx, b.bottom - 3f * d, textPaint)
            }
            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(cf: ColorFilter?) = Unit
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
            val x0 = b.left + padX; val x1 = b.right - padX
            val cy = b.exactCenterY()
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
        private val INK = Color.rgb(20, 20, 20)
        private val MUTED = Color.rgb(98, 98, 98)
    }
}
