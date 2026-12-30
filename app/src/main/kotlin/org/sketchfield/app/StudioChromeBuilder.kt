package org.sketchfield.app

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.abs
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush

/** Typed view references created by [StudioChromeBuilder] for [StudioActivity]. */
internal class StudioChromeViews(
    val topBar: LinearLayout,
    val leftRail: View,
    val selectionBar: LinearLayout,
    val titleButton: TextView,
    val folderSubLabel: TextView,
    val zoomHudPill: TextView,
    val undoBtn: ImageButton,
    val redoBtn: ImageButton,
    val layersBadge: TextView,
    val brushButtons: Map<ProductBrush, ImageButton>,
    val eraserBtn: ImageButton,
    val lassoBtn: ImageButton,
    val shapeBtn: ImageButton,
    val textBtn: ImageButton,
    val fillBtn: ImageButton,
    val quickColorBtns: List<ImageButton>,
)

/**
 * Pure UI-chrome builder for [StudioActivity]'s top bar, product-sketching tool rail, and
 * floating selection action bar — keeping imperative View construction out of Activity lifecycle code.
 */
internal object StudioChromeBuilder {
    fun build(activity: StudioActivity): StudioChromeViews = with(activity) {
        lateinit var titleButton: TextView
        lateinit var folderSubLabel: TextView
        lateinit var zoomHudPill: TextView
        lateinit var undoBtn: ImageButton
        lateinit var redoBtn: ImageButton
        lateinit var layersBadge: TextView

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(getColor(R.color.editor_paper))
            setPadding(dp(8), dp(2), dp(6), dp(2))

            val backToDirBtn = iconActionButton(R.drawable.ic_back, "Back to directory") { showDirectory() }
            addView(backToDirBtn, LinearLayout.LayoutParams(dp(40), dp(42)))

            val folderTreeBtn = iconActionButton(R.drawable.ic_folder, "Folder tree & quick switch") { showQuickFolderTreeOverlay() }
            addView(folderTreeBtn, LinearLayout.LayoutParams(dp(40), dp(42)))

            val titleWrap = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.editor_action_background)
                setPadding(dp(6), dp(2), dp(8), dp(2))
                isClickable = true
                contentDescription = "Tap to rename sketch"
                setOnClickListener { renameCurrentNotebook() }
            }
            titleButton = TextView(activity).apply {
                text = "Sketch"
                textSize = 15f
                setTextColor(getColor(R.color.editor_ink))
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            folderSubLabel = TextView(activity).apply {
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

            zoomHudPill = TextView(activity).apply {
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

            val layersWrap = FrameLayout(activity)
            val layersIcon = iconActionButton(R.drawable.ic_layers, "Layers") { showLayersOverlay() }
            layersBadge = TextView(activity).apply {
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

        val brushButtons = LinkedHashMap<ProductBrush, ImageButton>()
        lateinit var eraserBtn: ImageButton
        lateinit var lassoBtn: ImageButton
        lateinit var shapeBtn: ImageButton
        lateinit var textBtn: ImageButton
        lateinit var fillBtn: ImageButton
        val quickColorBtns = ArrayList<ImageButton>(PaletteColor.quickDefaults.size)

        val leftRail = object : ScrollView(this) {
            // Eliminate Android's 100 ms ScrollView tap-timeout delay on rail brush/color clicks.
            override fun shouldDelayChildPressedState(): Boolean = false
        }.apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(getColor(R.color.editor_paper))

            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(4), dp(6), dp(4), dp(12))
            }

            for (brush in ProductBrush.entries) {
                val btn = ImageButton(activity).apply {
                    contentDescription = "${brush.displayName}: ${brush.roleLabel}"
                    setBackgroundResource(R.drawable.editor_action_background)
                    stateListAnimator = null
                    scaleType = ImageView.ScaleType.CENTER
                    setPadding(0, 0, 0, 0)
                    setOnClickListener { onBrushTapped(brush) }
                }
                brushButtons[brush] = btn
                col.addView(btn, LinearLayout.LayoutParams(dp(50), dp(46)).apply { bottomMargin = dp(2) })
            }

            col.addView(einkDivider(), LinearLayout.LayoutParams(dp(30), dp(1.5f).coerceAtLeast(2)).apply {
                topMargin = dp(4); bottomMargin = dp(4)
            })

            eraserBtn = iconActionButton(R.drawable.ic_eraser, "Eraser") {
                if (canvasView.mode == EditorMode.ERASER) {
                    showEraserTuneOverlay(anchorView = eraserBtn)
                } else {
                    setEditorMode(EditorMode.ERASER)
                }
            }
            lassoBtn = iconActionButton(R.drawable.ic_lasso, "Lasso select") { toggleEditorMode(EditorMode.LASSO) }
            shapeBtn = iconActionButton(R.drawable.ic_line, "Shapes") {
                if (canvasView.mode == EditorMode.SHAPE) {
                    showShapePickerOverlay(anchorView = shapeBtn)
                } else {
                    setEditorMode(EditorMode.SHAPE)
                }
            }
            textBtn = iconActionButton(R.drawable.ic_text, "Text callout") { toggleEditorMode(EditorMode.TEXT) }
            fillBtn = iconActionButton(R.drawable.ic_fill, "Fill bucket") { toggleEditorMode(EditorMode.FILL) }
            listOf(eraserBtn, lassoBtn, shapeBtn, textBtn, fillBtn).forEach {
                col.addView(it, LinearLayout.LayoutParams(dp(46), dp(40)).apply { bottomMargin = dp(2) })
            }

            col.addView(einkDivider(), LinearLayout.LayoutParams(dp(30), dp(1.5f).coerceAtLeast(2)).apply {
                topMargin = dp(4); bottomMargin = dp(6)
            })

            PaletteColor.quickDefaults.forEachIndexed { idx, color ->
                if (idx == 4) {
                    col.addView(einkDivider(), LinearLayout.LayoutParams(dp(26), dp(1.5f).coerceAtLeast(2)).apply {
                        topMargin = dp(3); bottomMargin = dp(5)
                    })
                }
                val btn = ImageButton(activity).apply {
                    contentDescription = color.label
                    setBackgroundResource(R.drawable.editor_action_background)
                    stateListAnimator = null
                    scaleType = ImageView.ScaleType.CENTER
                    setPadding(0, 0, 0, 0)
                    setImageDrawable(colorSwatch(color, dp(20)))
                    setOnClickListener {
                        val cur = canvasView.toolState
                        if (canvasView.mode != EditorMode.ERASER && !cur.eraserMode && cur.color == color) {
                            showBrushTuneOverlay(anchorView = this)
                        } else {
                            selectColor(color)
                        }
                    }
                }
                quickColorBtns.add(btn)
                col.addView(btn, LinearLayout.LayoutParams(dp(42), dp(34)).apply { bottomMargin = dp(3) })
            }

            addView(col, FrameLayout.LayoutParams(-1, -2))
        }

        val selectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = einkCardPill(selected = false)
            setPadding(dp(4), dp(3), dp(4), dp(3))
            visibility = View.GONE

            fun selBtn(iconRes: Int, label: String, onClick: () -> Unit) {
                val item = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    contentDescription = label
                    setBackgroundResource(R.drawable.editor_action_background)
                    setPadding(dp(4), dp(3), dp(4), dp(3))
                    isClickable = true
                    setOnClickListener { onClick() }
                }
                item.addView(ImageView(activity).apply {
                    setImageResource(iconRes)
                    setColorFilter(getColor(R.color.editor_ink))
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                }, LinearLayout.LayoutParams(dp(19), dp(19)))
                item.addView(TextView(activity).apply {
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

        StudioChromeViews(
            topBar = topBar,
            leftRail = leftRail,
            selectionBar = selectionBar,
            titleButton = titleButton,
            folderSubLabel = folderSubLabel,
            zoomHudPill = zoomHudPill,
            undoBtn = undoBtn,
            redoBtn = redoBtn,
            layersBadge = layersBadge,
            brushButtons = brushButtons,
            eraserBtn = eraserBtn,
            lassoBtn = lassoBtn,
            shapeBtn = shapeBtn,
            textBtn = textBtn,
            fillBtn = fillBtn,
            quickColorBtns = quickColorBtns,
        )
    }
}
