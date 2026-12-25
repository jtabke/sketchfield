package org.sketchfield.app

import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.document.Layer
import org.sketchfield.v2.tools.SymmetryGuide

/**
 * Workspace, layers, and drafting guide overlay sheets for [StudioActivity]:
 * - Overflow menu (Drafting guides, Export, Workspace settings)
 * - Symmetry Mirror selector
 * - Paper Tone & Drafting Grid selector
 * - Layers list & per-layer action menu
 */

internal fun StudioActivity.showOverflowOverlay() {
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
        launchExport(StudioActivity.REQ_EXPORT_PNG, "image/png", "${safeFileName()}.png")
    }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
    expRow.addView(chipButton("Export SVG") {
        overlayHost.dismiss()
        launchExport(StudioActivity.REQ_EXPORT_SVG, "image/svg+xml", "${safeFileName()}.svg")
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
        toggleRailSide()
        overlayHost.dismiss()
    }, LinearLayout.LayoutParams(-1, dp(42)))

    overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 320, marginTopDp = 54, marginEndDp = 10)
}

internal fun StudioActivity.showSymmetryOverlay() {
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
    if (canvasView.symmetry.active) {
        box.addView(einkDivider(), LinearLayout.LayoutParams(-1, dp(1.5f).coerceAtLeast(2)).apply {
            topMargin = dp(4); bottomMargin = dp(8)
        })
        box.addView(menuRow("Lock axis", if (canvasView.symmetry.locked) "Locked" else "Movable", canvasView.symmetry.locked) {
            canvasView.symmetry.locked = !canvasView.symmetry.locked
            canvasView.requestRedraw(null)
            showSymmetryOverlay()
        }, LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(6) })
        box.addView(chipButton("Recenter in view") {
            canvasView.recenterSymmetry()
            overlayHost.dismiss()
        }, LinearLayout.LayoutParams(-1, dp(40)))
    }
    overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 260, marginTopDp = 54, marginEndDp = 10)
}

internal fun StudioActivity.showLayersOverlay() {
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

internal fun StudioActivity.showLayerActionsOverlay(layer: Layer) {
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
        box.addView(sheetActionButton(title, enabled = enabled, onClick = onClick), LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
    }
    item("Clear layer", !layer.locked) { if (doc.clearLayer(layer.id)) canvasView.notifyExternalEdit(); showLayersOverlay() }
    item("Duplicate layer", doc.layers.size < Layer.LIMIT) { if (doc.duplicateLayer(layer.id) != null) canvasView.notifyExternalEdit(); showLayersOverlay() }
    item("Merge down", idx > 0 && !layer.locked && !doc.layers[idx - 1].locked) { if (doc.mergeLayerDown(layer.id)) canvasView.notifyExternalEdit(); showLayersOverlay() }
    item("Move up", idx < doc.layers.lastIndex) { if (doc.moveLayer(layer.id, +1)) canvasView.notifyExternalEdit(); showLayersOverlay() }
    item("Move down", idx > 0) { if (doc.moveLayer(layer.id, -1)) canvasView.notifyExternalEdit(); showLayersOverlay() }
    item("Rename layer") {
        showPromptOverlay(overlayHost, "Rename layer", layer.name) { n ->
            if (doc.renameLayer(layer.id, n)) canvasView.notifyExternalEdit()
            showLayersOverlay()
        }
    }
    item("Delete layer", !layer.locked && doc.layers.size > 1) { if (doc.deleteLayer(layer.id)) canvasView.notifyExternalEdit(); showLayersOverlay() }

    overlayHost.showCard(box, gravity = Gravity.END or Gravity.TOP, maxWidthDp = 290, marginTopDp = 54, marginEndDp = 10)
}

internal fun StudioActivity.showPaperOverlay() {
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
