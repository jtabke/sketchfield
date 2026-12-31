package org.sketchfield.app

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.PressureFeel
import org.sketchfield.v2.ink.StylusProfile
import org.sketchfield.v2.tools.EraserStyle
import org.sketchfield.v2.tools.LineStyle
import org.sketchfield.v2.tools.ShapeKind

/**
 * Tool & pen overlay sheets for [StudioActivity]:
 * - Brush Size & Color sheet
 * - Shape Tool picker
 * - Selection Recolor sheet
 * - Stylus & Pressure calibration pad
 */

internal fun StudioActivity.showBrushTuneOverlay(anchorView: View? = null) {
    val st = canvasView.toolState
    val brush = st.brush
    var curScale = st.widthScale
    var curColor = st.color

    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
    }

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
    lateinit var presetChips: SegmentedChipGroup
    lateinit var sizeSlider: SeekBar

    // Perceptual exponential mapping (0..40 -> 0.35x..5.0x) so both fine & bold strokes feel unmistakable.
    fun progressToScale(v: Int): Float {
        val frac = (v.coerceIn(0, 40)) / 40.0
        val raw = 0.35 * (5.0 / 0.35).pow(frac)
        return ((raw * 20.0).roundToInt() / 20.0).toFloat().coerceIn(0.35f, 5.0f)
    }
    fun scaleToProgress(s: Float): Int {
        val clamped = s.coerceIn(0.35f, 5.0f).toDouble()
        val frac = ln(clamped / 0.35) / ln(5.0 / 0.35)
        return (frac * 40.0).roundToInt().coerceIn(0, 40)
    }

    fun refreshPreview() {
        val midPx = brush.widthAt(0.55f, curScale)
        sizeLabel.text = "Size: ${"%.1f".format(midPx)} px (${"%.1f".format(curScale)}×)"
        previewView.background = einkPreviewFrame(
            bgColor = if (curColor == PaletteColor.WHITE) Color.rgb(180, 180, 180) else Color.WHITE,
        )
        previewView.setImageDrawable(SquigglePreviewDrawable(this, brush, curColor, curScale))
        presetChips.setActive { i -> abs(curScale - sizePresets[i].second) / sizePresets[i].second < 0.14f }
    }

    fun applyScale(nextScale: Float, syncSlider: Boolean) {
        curScale = nextScale.coerceIn(0.35f, 5.0f)
        brushScales[brush] = curScale
        studioPrefs.setBrushScale(brush, curScale)
        canvasView.toolState = canvasView.toolState.copy(widthScale = curScale)
        if (syncSlider) sizeSlider.progress = scaleToProgress(curScale)
        refreshPreview()
    }

    box.addView(sizeLabel)
    box.addView(previewView, LinearLayout.LayoutParams(-1, dp(56)).apply { bottomMargin = dp(6) })

    presetChips = box.addSegmentedChips(sizePresets.map { it.first }, heightDp = 34) { idx ->
        applyScale(sizePresets[idx].second, syncSlider = true)
    }

    sizeSlider = einkSlider(max = 40, progress = scaleToProgress(curScale)) { v, fromUser ->
        curScale = progressToScale(v)
        refreshPreview()
        if (fromUser) {
            brushScales[brush] = curScale
            studioPrefs.setBrushScale(brush, curScale)
            canvasView.toolState = canvasView.toolState.copy(widthScale = curScale)
        }
    }
    box.addView(sizeSlider, LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(8) })
    refreshPreview()

    val colorHeading = sectionHint("Color: ${curColor.label}")
    box.addView(colorHeading)
    box.addPaletteGrid(selectedColor = curColor) { c ->
        curColor = c
        colorHeading.text = "Color: ${c.label}"
        selectColor(c)
        refreshPreview()
        overlayHost.dismiss()
    }

    showRailPopover(box, maxWidthDp = 320, anchorView = anchorView)
}

internal fun StudioActivity.showEraserTuneOverlay(anchorView: View? = null) {
    val box = einkSheetColumn()
    var curStyle = canvasView.toolState.eraserStyle
    var curRadius = canvasView.toolState.eraserRadiusPx.coerceIn(6f, 64f)
    val styles = listOf(EraserStyle.PARTIAL, EraserStyle.STROKE)

    box.addView(sheetTitle("Eraser"))
    box.addView(sectionHint("Mode"))
    var previewView: View? = null
    lateinit var modeChips: SegmentedChipGroup
    fun refreshModeUi() {
        modeChips.setActive { i -> styles[i] == curStyle }
        previewView?.invalidate()
    }
    modeChips = box.addSegmentedChips(styles.map { it.label }, heightDp = 38, textSizeSp = 13f, gapDp = 6, bottomMarginDp = 10) { idx ->
        curStyle = styles[idx]
        canvasView.toolState = canvasView.toolState.copy(eraserStyle = curStyle)
        studioPrefs.eraserStyle = curStyle
        refreshModeUi()
    }
    refreshModeUi()

    val sizeLabel = sectionHint("Size: ${curRadius.roundToInt()} px")
    box.addView(sizeLabel)

    // 1:1 screen-pixel preview of the eraser circle and cut gap (updates live with mode & slider).
    previewView = object : View(this) {
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = getColor(R.color.editor_ink)
            strokeWidth = dp(2.5f).toFloat()
            strokeCap = Paint.Cap.ROUND
            style = Paint.Style.STROKE
        }
        private val ringFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x16000000
            style = Paint.Style.FILL
        }
        private val ringStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = getColor(R.color.editor_ink)
            strokeWidth = dp(1.6f).toFloat().coerceAtLeast(2f)
            style = Paint.Style.STROKE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val maxR = (height * 0.5f - dp(6)).coerceAtLeast(4f)
            val r = curRadius.coerceIn(4f, maxR)
            val padX = dp(16).toFloat()
            if (curStyle == EraserStyle.PARTIAL) {
                val leftEnd = (cx - r - dp(2)).coerceAtLeast(padX)
                val rightStart = (cx + r + dp(2)).coerceAtMost(width - padX)
                if (leftEnd > padX) canvas.drawLine(padX, cy, leftEnd, cy, linePaint)
                if (rightStart < width - padX) canvas.drawLine(rightStart, cy, width - padX, cy, linePaint)
            } else {
                // Whole-stroke mode: show faded line to indicate the entire stroke is removed.
                linePaint.alpha = 55
                canvas.drawLine(padX, cy, width - padX, cy, linePaint)
                linePaint.alpha = 255
            }
            canvas.drawCircle(cx, cy, r, ringFillPaint)
            canvas.drawCircle(cx, cy, r, ringStrokePaint)
        }
    }.apply { background = einkPreviewFrame() }
    box.addView(previewView, LinearLayout.LayoutParams(-1, dp(76)).apply { bottomMargin = dp(8) })

    val presets = listOf("S" to 10f, "M" to 18f, "L" to 30f, "XL" to 48f)
    lateinit var slider: SeekBar
    lateinit var presetChips: SegmentedChipGroup
    fun refreshSizeUi() {
        sizeLabel.text = "Size: ${curRadius.roundToInt()} px"
        previewView?.invalidate()
        presetChips.setActive { idx -> abs(curRadius - presets[idx].second) <= 3f }
    }
    presetChips = box.addSegmentedChips(presets.map { it.first }, heightDp = 34) { idx ->
        curRadius = presets[idx].second
        slider.progress = (curRadius - 6f).roundToInt().coerceIn(0, 58)
        canvasView.toolState = canvasView.toolState.copy(eraserRadiusPx = curRadius)
        studioPrefs.eraserRadiusPx = curRadius
        refreshSizeUi()
    }

    slider = einkSlider(max = 58, progress = (curRadius - 6f).roundToInt().coerceIn(0, 58)) { v, fromUser ->
        curRadius = (6 + v).toFloat()
        refreshSizeUi()
        if (fromUser) {
            canvasView.toolState = canvasView.toolState.copy(eraserRadiusPx = curRadius)
            studioPrefs.eraserRadiusPx = curRadius
        }
    }
    box.addView(slider, LinearLayout.LayoutParams(-1, dp(40)))
    refreshSizeUi()

    showRailPopover(box, maxWidthDp = 300, anchorView = anchorView)
}

internal fun StudioActivity.showShapePickerOverlay(anchorView: View? = null) {
    val box = einkSheetColumn()
    box.addView(sheetTitle("Shape Tool"))

    // Line style & stroke size selector (Solid / Dashed / Dotted + Fine/Med/Bold/XL) with live preview
    val brush = canvasView.toolState.brush
    var curScale = canvasView.toolState.widthScale
    var curStyle = canvasView.lineStyle
    val sizePresets = listOf("Fine" to 0.5f, "Med" to 1.0f, "Bold" to 2.2f, "XL" to 3.8f)

    val styleLabel = sectionHint("")
    box.addView(styleLabel)
    lateinit var stylePreview: View
    lateinit var styleChips: SegmentedChipGroup
    lateinit var sizeChips: SegmentedChipGroup
    fun refreshStyleUi() {
        val px = brush.widthAt(0.65f, curScale)
        styleLabel.text = "Line style  ·  ${"%.1f".format(px)} px"
        styleChips.setActive { idx -> LineStyle.entries[idx] == curStyle }
        sizeChips.setActive { idx -> abs(curScale - sizePresets[idx].second) / sizePresets[idx].second < 0.14f }
        stylePreview.invalidate()
    }
    stylePreview = object : View(this) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = getColor(R.color.editor_ink)
            strokeCap = Paint.Cap.ROUND
            style = Paint.Style.STROKE
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cy = height * 0.5f
            val padX = dp(18).toFloat()
            val endX = (width - padX).coerceAtLeast(padX)
            val w = brush.widthAt(0.65f, curScale).coerceIn(dp(1.5f).toFloat(), dp(14).toFloat())
            p.strokeWidth = w
            when (curStyle) {
                LineStyle.SOLID -> {
                    p.pathEffect = null
                    canvas.drawLine(padX, cy, endX, cy, p)
                }
                LineStyle.DASHED -> {
                    val dash = maxOf(dp(10).toFloat(), w * 3.2f)
                    val gap = maxOf(dp(7).toFloat(), w * 2.2f)
                    p.pathEffect = DashPathEffect(floatArrayOf(dash, gap), 0f)
                    canvas.drawLine(padX, cy, endX, cy, p)
                    p.pathEffect = null
                }
                LineStyle.DOTTED -> {
                    p.pathEffect = null
                    val step = maxOf(dp(8).toFloat(), w * 2.3f)
                    val r = (w * 0.5f).coerceAtLeast(dp(1.4f).toFloat())
                    p.style = Paint.Style.FILL
                    var x = padX
                    while (x <= endX + 0.5f) {
                        canvas.drawCircle(x, cy, r, p)
                        x += step
                    }
                    p.style = Paint.Style.STROKE
                }
            }
        }
    }.apply { background = einkPreviewFrame() }
    box.addView(stylePreview, LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(6) })

    styleChips = box.addSegmentedChips(LineStyle.entries.map { it.label }, heightDp = 36, bottomMarginDp = 6) { idx ->
        curStyle = LineStyle.entries[idx]
        canvasView.lineStyle = curStyle
        studioPrefs.lineStyle = curStyle
        syncRailVisuals()
        refreshStyleUi()
    }
    sizeChips = box.addSegmentedChips(sizePresets.map { it.first }, heightDp = 34, bottomMarginDp = 10) { idx ->
        curScale = sizePresets[idx].second
        brushScales[brush] = curScale
        studioPrefs.setBrushScale(brush, curScale)
        canvasView.toolState = canvasView.toolState.copy(widthScale = curScale)
        refreshStyleUi()
    }
    refreshStyleUi()

    box.addView(sectionHint("Shape"))
    for (kind in ShapeKind.entries) {
        val row = sheetActionButton(kind.label, active = canvasView.shapeKind == kind) {
            canvasView.shapeKind = kind
            canvasView.mode = EditorMode.SHAPE
            syncRailVisuals()
            overlayHost.dismiss()
        }
        box.addView(row, LinearLayout.LayoutParams(-1, dp(40)).apply { bottomMargin = dp(5) })
    }
    box.addView(chipButton(if (canvasView.angleSnap) "15° Angle snap: ON" else "15° Angle snap: OFF") {
        canvasView.angleSnap = !canvasView.angleSnap
        showShapePickerOverlay(anchorView = anchorView)
    }.apply { markActive(canvasView.angleSnap) }, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(4) })

    showRailPopover(box, maxWidthDp = 268, anchorView = anchorView)
}

internal fun StudioActivity.showRecolorSelectionOverlay() {
    val box = einkSheetColumn()
    box.addView(sheetTitle("Recolor Selection"))
    box.addPaletteGrid(swatchHeightDp = 46, rowMarginBottomDp = 4) { c ->
        if (canvasView.document.recolorObjects(canvasView.selectedIds.toSet(), c)) {
            canvasView.notifyExternalEdit()
        }
        overlayHost.dismiss()
    }
    val selRect = canvasView.selectionScreenRect()
    val loc = IntArray(2)
    canvasView.getLocationInWindow(loc)
    val marginTop = if (selRect != null) {
        ((loc[1] + selRect.top) / resources.displayMetrics.density).roundToInt().coerceIn(58, 520)
    } else 64
    overlayHost.showCard(box, gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL, maxWidthDp = 250, marginTopDp = marginTop)
}

private sealed interface CalibrationPadState {
    data object Waiting : CalibrationPadState
    class Sweeping(
        val xs: ArrayList<Float> = ArrayList(128),
        val ys: ArrayList<Float> = ArrayList(128),
        val ps: ArrayList<Float> = ArrayList(128),
        var lastDrawMs: Long = 0L,
    ) : CalibrationPadState
    data class FitFailed(val xs: List<Float>, val ys: List<Float>, val ps: List<Float>) : CalibrationPadState
    data class Ready(val profile: StylusProfile, val xs: List<Float>, val ys: List<Float>, val ps: List<Float>) : CalibrationPadState
}

internal fun StudioActivity.showPenCalibrationOverlay() {
    var padState: CalibrationPadState = CalibrationPadState.Waiting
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
            studioPrefs.pressureFeel = f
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
        setTextColor(getColor(R.color.editor_secondary))
        setPadding(0, dp(2), 0, dp(10))
    }
    box.addView(readout)

    val applyBtn = chipButton("Apply") {
        val ready = padState as? CalibrationPadState.Ready ?: return@chipButton
        val fit = ready.profile
        stylusProfile = fit
        studioPrefs.stylusProfile = fit
        canvasView.toolState = canvasView.toolState.copy(stylusProfile = fit)
        Toast.makeText(this, "Pen calibrated for all brushes", Toast.LENGTH_SHORT).show()
        overlayHost.dismiss()
    }.apply { isEnabled = false; markActive(true) }

    fun transitionPadState(next: CalibrationPadState) {
        padState = next
        when (next) {
            CalibrationPadState.Waiting -> {
                readout.text = "Draw one smooth line below from feather-light to firm press."
                applyBtn.isEnabled = false
            }
            is CalibrationPadState.Sweeping -> {
                applyBtn.isEnabled = false
            }
            is CalibrationPadState.FitFailed -> {
                readout.text = "Sweep a bit longer from very soft to firm so we capture full range."
                applyBtn.isEnabled = false
            }
            is CalibrationPadState.Ready -> {
                val fit = next.profile
                readout.text = "Measured range: Feather ${(fit.minForce * 100).roundToInt()}% · Mid ${(fit.midForce * 100).roundToInt()}% · Firm ${(fit.maxForce * 100).roundToInt()}%"
                applyBtn.isEnabled = true
            }
        }
    }

    val pad = object : View(this) {
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f).coerceAtLeast(2).toFloat()
            color = getColor(R.color.editor_divider)
        }
        private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = dp(11).toFloat()
            color = getColor(R.color.editor_secondary)
        }
        private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = getColor(R.color.editor_ink)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val sweeping = CalibrationPadState.Sweeping(lastDrawMs = android.os.SystemClock.uptimeMillis())
                    sweeping.xs.add(event.x); sweeping.ys.add(event.y); sweeping.ps.add(event.pressure.coerceIn(0f, 1f))
                    transitionPadState(sweeping)
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val sweeping = padState as? CalibrationPadState.Sweeping ?: return true
                    for (h in 0 until event.historySize) {
                        sweeping.xs.add(event.getHistoricalX(h)); sweeping.ys.add(event.getHistoricalY(h))
                        sweeping.ps.add(event.getHistoricalPressure(h).coerceIn(0f, 1f))
                    }
                    sweeping.xs.add(event.x); sweeping.ys.add(event.y); sweeping.ps.add(event.pressure.coerceIn(0f, 1f))
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - sweeping.lastDrawMs >= 32L) {
                        sweeping.lastDrawMs = now
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    val sweeping = padState as? CalibrationPadState.Sweeping ?: return true
                    sweeping.xs.add(event.x); sweeping.ys.add(event.y); sweeping.ps.add(event.pressure.coerceIn(0f, 1f))
                    val fitted = StylusProfile.fitFromSamples(sweeping.ps.toFloatArray())
                    transitionPadState(
                        if (fitted != null) CalibrationPadState.Ready(fitted, sweeping.xs, sweeping.ys, sweeping.ps)
                        else CalibrationPadState.FitFailed(sweeping.xs, sweeping.ys, sweeping.ps),
                    )
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    transitionPadState(CalibrationPadState.Waiting)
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
            val (xs, ys, ps, profile) = when (val s = padState) {
                CalibrationPadState.Waiting -> return
                is CalibrationPadState.Sweeping -> Quad(s.xs, s.ys, s.ps, null)
                is CalibrationPadState.FitFailed -> Quad(s.xs, s.ys, s.ps, null)
                is CalibrationPadState.Ready -> Quad(s.xs, s.ys, s.ps, s.profile)
            }
            for (i in 1 until xs.size) {
                val p = profile?.let { PressureFeel.BALANCED.calibrate(ps[i], it) }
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
        studioPrefs.resetStylusProfile()
        canvasView.toolState = canvasView.toolState.copy(stylusProfile = StylusProfile.DEFAULT)
        Toast.makeText(this, "Reset to default EMR calibration", Toast.LENGTH_SHORT).show()
        overlayHost.dismiss()
    }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(8) })
    btns.addView(applyBtn, LinearLayout.LayoutParams(0, dp(40), 1f))
    box.addView(btns, LinearLayout.LayoutParams(-1, -2))

    overlayHost.showCard(box, gravity = Gravity.CENTER, maxWidthDp = 420)
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
