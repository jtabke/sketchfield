package org.sketchfield.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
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
    val box = einkSheetColumn()
    box.addView(sheetTitle("Guides, Paper & Export"))

    box.addView(sectionHint("Drafting guides"))
    box.addMenuRow("Hold-to-Snap Shapes", if (canvasView.shapeRecognition) "On" else "Off", canvasView.shapeRecognition) {
        canvasView.shapeRecognition = !canvasView.shapeRecognition
        studioPrefs.shapeRecognition = canvasView.shapeRecognition
        showOverflowOverlay()
    }
    box.addMenuRow("Floating Ruler", if (canvasView.ruler.visible) "Active" else "Off", canvasView.ruler.visible) {
        canvasView.toggleRuler()
        overlayHost.dismiss()
    }
    box.addMenuRow("Symmetry Mirror", canvasView.symmetry.mode.label, canvasView.symmetry.active) {
        showSymmetryOverlay()
    }
    box.addMenuRow("Paper Tone & Grid", "${canvasView.toolState.paperTone.label} · ${canvasView.paperPattern.label}", false, bottomMarginDp = 8) {
        showPaperOverlay()
    }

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
    box.addMenuRow("Canvas Rotation", if (canvasView.rotationLocked) "Locked" else "Two-finger spin", !canvasView.rotationLocked) {
        canvasView.rotationLocked = !canvasView.rotationLocked
        studioPrefs.rotationLocked = canvasView.rotationLocked
        showOverflowOverlay()
    }
    box.addMenuRow("Stylus & Pressure", "${canvasView.toolState.pressureFeel.label}${if (stylusProfile.isDefault) "" else " · Custom"}", !stylusProfile.isDefault) {
        showPenCalibrationOverlay()
    }
    box.addMenuRow("Tool Rail Side", if (railOnRight) "Right" else "Left", false, bottomMarginDp = 0) {
        toggleRailSide()
        overlayHost.dismiss()
    }

    showTopEndSheet(box, maxWidthDp = 320)
}

internal fun StudioActivity.showSymmetryOverlay() {
    val box = einkSheetColumn()
    box.addView(sheetTitle("Symmetry Mirror"), LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

    val rows = SymmetryGuide.Mode.entries.chunked(2)
    rows.forEachIndexed { rowIdx, pair ->
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pair.forEachIndexed { colIdx, mode ->
            val active = canvasView.symmetry.mode == mode
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = mode.label
                setBackgroundResource(R.drawable.editor_pill_background)
                markActive(active)
                setPadding(dp(6), dp(6), dp(6), dp(5))
                addView(
                    SymmetryDiagramView(this@showSymmetryOverlay, mode),
                    LinearLayout.LayoutParams(dp(34), dp(28)).apply { bottomMargin = dp(4) },
                )
                addView(TextView(this@showSymmetryOverlay).apply {
                    text = mode.shortLabel()
                    textSize = 11f
                    typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(getColor(R.color.editor_ink))
                    gravity = Gravity.CENTER
                    maxLines = 1
                })
                setOnClickListener {
                    canvasView.setSymmetryMode(mode)
                    overlayHost.dismiss()
                }
            }
            row.addView(tile, LinearLayout.LayoutParams(0, dp(64), 1f).apply {
                if (colIdx > 0) marginStart = dp(6)
            })
        }
        box.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
            if (rowIdx < rows.lastIndex) bottomMargin = dp(6)
        })
    }

    if (canvasView.symmetry.active) {
        box.addView(einkDivider(), LinearLayout.LayoutParams(-1, dp(1.5f).coerceAtLeast(2)).apply {
            topMargin = dp(8); bottomMargin = dp(8)
        })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lockBtn = chipButton("Lock axis") {
            canvasView.symmetry.locked = !canvasView.symmetry.locked
            canvasView.requestRedraw(null)
            showSymmetryOverlay()
        }.apply {
            textSize = 12.5f
            markActive(canvasView.symmetry.locked)
            typeface = if (canvasView.symmetry.locked) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        val recenterBtn = chipButton("Recenter") {
            canvasView.recenterSymmetry()
            overlayHost.dismiss()
        }.apply {
            textSize = 12.5f
        }
        actions.addView(lockBtn, LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(6) })
        actions.addView(recenterBtn, LinearLayout.LayoutParams(0, dp(38), 1f))
        box.addView(actions, LinearLayout.LayoutParams(-1, -2))
    }

    showTopEndSheet(box, maxWidthDp = 264)
}

internal fun StudioActivity.showLayersOverlay() {
    val doc = canvasView.document
    val box = einkSheetColumn()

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

    showTopEndSheet(box, maxWidthDp = 360)
}

internal fun StudioActivity.showLayerActionsOverlay(layer: Layer) {
    val doc = canvasView.document
    val idx = doc.layers.indexOfFirst { it.id == layer.id }
    if (idx < 0) return

    val box = einkSheetColumn()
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

    showTopEndSheet(box, maxWidthDp = 290)
}

internal fun StudioActivity.showPaperOverlay() {
    val box = einkSheetColumn()
    box.addView(sheetTitle("Paper Tone & Drafting Grid"))

    box.addView(sectionHint("Paper tone"))
    val curTone = canvasView.toolState.paperTone
    val toneRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    PaperTone.entries.forEachIndexed { idx, tone ->
        val active = tone == curTone
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            contentDescription = tone.label
            setBackgroundResource(R.drawable.editor_pill_background)
            markActive(active)
            setPadding(dp(4), dp(6), dp(4), dp(5))
            val swatch = View(this@showPaperOverlay).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(5).toFloat()
                    setColor(tone.bgArgb)
                    setStroke(dp(1.5f).coerceAtLeast(2), getColor(R.color.editor_ink))
                }
            }
            addView(swatch, LinearLayout.LayoutParams(dp(34), dp(24)).apply { bottomMargin = dp(4) })
            addView(TextView(this@showPaperOverlay).apply {
                text = tone.shortLabel()
                textSize = 11f
                typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(getColor(R.color.editor_ink))
                gravity = Gravity.CENTER
                maxLines = 1
            })
            setOnClickListener {
                studioPrefs.paperTone = tone
                canvasView.toolState = canvasView.toolState.copy(paperTone = tone)
                overlayHost.dismiss()
            }
        }
        toneRow.addView(card, LinearLayout.LayoutParams(0, dp(56), 1f).apply {
            if (idx > 0) marginStart = dp(6)
        })
    }
    box.addView(toneRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

    box.addView(sectionHint("Drafting pattern"))
    val curPat = canvasView.paperPattern
    val patRows = PaperPattern.entries.chunked(2)
    patRows.forEachIndexed { rowIdx, pair ->
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pair.forEachIndexed { colIdx, pat ->
            val active = pat == curPat
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = pat.label
                setBackgroundResource(R.drawable.editor_pill_background)
                markActive(active)
                setPadding(dp(8), dp(6), dp(8), dp(5))
                addView(
                    PatternPreviewView(this@showPaperOverlay, pat),
                    LinearLayout.LayoutParams(-1, dp(36)).apply { bottomMargin = dp(4) },
                )
                addView(TextView(this@showPaperOverlay).apply {
                    text = pat.shortLabel()
                    textSize = 11f
                    typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(getColor(R.color.editor_ink))
                    gravity = Gravity.CENTER
                    maxLines = 1
                })
                setOnClickListener {
                    studioPrefs.paperPattern = pat
                    canvasView.paperPattern = pat
                    overlayHost.dismiss()
                }
            }
            row.addView(tile, LinearLayout.LayoutParams(0, dp(68), 1f).apply {
                if (colIdx > 0) marginStart = dp(6)
            })
        }
        box.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
            if (rowIdx < patRows.lastIndex) bottomMargin = dp(6)
        })
    }

    showTopEndSheet(box, maxWidthDp = 290)
}

private fun SymmetryGuide.Mode.shortLabel(): String = when (this) {
    SymmetryGuide.Mode.OFF -> "Off"
    SymmetryGuide.Mode.VERTICAL -> "Vertical"
    SymmetryGuide.Mode.HORIZONTAL -> "Horizontal"
    SymmetryGuide.Mode.QUADRANT -> "4-Way"
}

private fun PaperTone.shortLabel(): String = when (this) {
    PaperTone.WHITE -> "White"
    PaperTone.WARM_CREAM -> "Warm"
    PaperTone.COOL_GRAY -> "Cool"
    PaperTone.DARK_SLATE -> "Dark"
}

private fun PaperPattern.shortLabel(): String = when (this) {
    PaperPattern.NONE -> "Blank"
    PaperPattern.DOTS -> "Dots"
    PaperPattern.SQUARE -> "Square"
    PaperPattern.ISOMETRIC_30 -> "Iso 30°"
}

/** Miniature vector diagram of a [SymmetryGuide.Mode] for crisp monochrome E Ink tiles. */
private class SymmetryDiagramView(
    context: Context,
    private val mode: SymmetryGuide.Mode,
) : View(context) {
    private val d = resources.displayMetrics.density
    private val ink = context.getColor(R.color.editor_ink)
    private val frameColor = context.getColor(R.color.editor_divider)

    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = frameColor
        strokeWidth = 1.2f * d
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = ink
        strokeWidth = 1.2f * d
        pathEffect = DashPathEffect(floatArrayOf(3f * d, 2.2f * d), 0f)
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = ink
        strokeWidth = 1.8f * d
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val boxRect = RectF()
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val pad = 2.5f * d
        val l = pad
        val t = pad
        val r = width - pad
        val b = height - pad
        val w = r - l
        val h = b - t
        val cx = width * 0.5f
        val cy = height * 0.5f

        when (mode) {
            SymmetryGuide.Mode.OFF -> {
                boxRect.set(l, t, r, b)
                canvas.drawRoundRect(boxRect, 3f * d, 3f * d, outlinePaint)
                canvas.drawLine(l + w * 0.22f, b - h * 0.22f, r - w * 0.22f, t + h * 0.22f, strokePaint)
            }
            SymmetryGuide.Mode.VERTICAL -> {
                canvas.drawLine(cx, t, cx, b, axisPaint)
                path.reset()
                path.moveTo(cx - w * 0.16f, t + h * 0.16f)
                path.cubicTo(cx - w * 0.44f, t + h * 0.30f, cx - w * 0.44f, b - h * 0.30f, cx - w * 0.16f, b - h * 0.16f)
                path.moveTo(cx + w * 0.16f, t + h * 0.16f)
                path.cubicTo(cx + w * 0.44f, t + h * 0.30f, cx + w * 0.44f, b - h * 0.30f, cx + w * 0.16f, b - h * 0.16f)
                canvas.drawPath(path, strokePaint)
            }
            SymmetryGuide.Mode.HORIZONTAL -> {
                canvas.drawLine(l, cy, r, cy, axisPaint)
                path.reset()
                path.moveTo(l + w * 0.16f, cy - h * 0.16f)
                path.cubicTo(l + w * 0.32f, cy - h * 0.46f, r - w * 0.32f, cy - h * 0.46f, r - w * 0.16f, cy - h * 0.16f)
                path.moveTo(l + w * 0.16f, cy + h * 0.16f)
                path.cubicTo(l + w * 0.32f, cy + h * 0.46f, r - w * 0.32f, cy + h * 0.46f, r - w * 0.16f, cy + h * 0.16f)
                canvas.drawPath(path, strokePaint)
            }
            SymmetryGuide.Mode.QUADRANT -> {
                canvas.drawLine(cx, t, cx, b, axisPaint)
                canvas.drawLine(l, cy, r, cy, axisPaint)
                path.reset()
                for (sx in intArrayOf(-1, 1)) {
                    for (sy in intArrayOf(-1, 1)) {
                        path.moveTo(cx + sx * w * 0.14f, cy + sy * h * 0.38f)
                        path.quadTo(cx + sx * w * 0.38f, cy + sy * h * 0.38f, cx + sx * w * 0.38f, cy + sy * h * 0.14f)
                    }
                }
                canvas.drawPath(path, strokePaint)
            }
        }
    }
}

/** Miniature vector preview of a [PaperPattern] inside a crisp white E Ink drafting card. */
private class PatternPreviewView(
    context: Context,
    private val pattern: PaperPattern,
) : View(context) {
    private val d = resources.displayMetrics.density
    private val ink = context.getColor(R.color.editor_ink)
    private val frameColor = context.getColor(R.color.editor_divider)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = frameColor
        strokeWidth = 1.2f * d
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ink
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = ink
        strokeWidth = 0.9f * d
    }
    private val frameRect = RectF()
    private val clipPath = Path()

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val inset = 1f * d
        val radius = 4f * d
        frameRect.set(inset, inset, width - inset, height - inset)
        canvas.drawRoundRect(frameRect, radius, radius, fillPaint)

        if (pattern != PaperPattern.NONE) {
            clipPath.reset()
            clipPath.addRoundRect(frameRect, radius, radius, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(clipPath)

            val l = frameRect.left
            val t = frameRect.top
            val r = frameRect.right
            val b = frameRect.bottom
            val cx = frameRect.centerX()
            val cy = frameRect.centerY()
            val halfW = frameRect.width() * 0.5f
            val halfH = frameRect.height() * 0.5f

            when (pattern) {
                PaperPattern.NONE -> Unit
                PaperPattern.DOTS -> {
                    val dotR = 1.5f * d
                    for (row in 1..3) {
                        val y = t + (b - t) * row / 4f
                        for (col in 1..4) {
                            val x = l + (r - l) * col / 5f
                            canvas.drawCircle(x, y, dotR, dotPaint)
                        }
                    }
                }
                PaperPattern.SQUARE -> {
                    val step = 10f * d
                    val nx = (halfW / step).toInt()
                    for (i in -nx..nx) {
                        val x = cx + i * step
                        canvas.drawLine(x, t, x, b, gridPaint)
                    }
                    val ny = (halfH / step).toInt()
                    for (j in -ny..ny) {
                        val y = cy + j * step
                        canvas.drawLine(l, y, r, y, gridPaint)
                    }
                }
                PaperPattern.ISOMETRIC_30 -> {
                    val spacing = 14f * d
                    val vStep = spacing * 0.8660254f
                    val tan30 = 0.57735027f
                    val nV = (halfW / vStep).toInt() + 1
                    for (i in -nV..nV) {
                        val x = cx + i * vStep
                        canvas.drawLine(x, t, x, b, gridPaint)
                    }
                    val maxK = ((halfH + tan30 * halfW) / spacing).toInt() + 1
                    val dy = tan30 * halfW
                    for (k in -maxK..maxK) {
                        val off = k * spacing
                        canvas.drawLine(l, cy - dy + off, r, cy + dy + off, gridPaint)
                        canvas.drawLine(l, cy + dy + off, r, cy - dy + off, gridPaint)
                    }
                }
            }
            canvas.restore()
        }

        canvas.drawRoundRect(frameRect, radius, radius, borderPaint)
    }
}
