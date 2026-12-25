package org.sketchfield.app

import android.graphics.Canvas
import android.graphics.Color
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
import org.sketchfield.v2.tools.ShapeKind

/**
 * Tool & pen overlay sheets for [StudioActivity]:
 * - Brush Size & Color sheet
 * - Shape Tool picker
 * - Selection Recolor sheet
 * - Stylus & Pressure calibration pad
 */

internal fun StudioActivity.showBrushTuneOverlay() {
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
    val presetBtns = ArrayList<TextView>(4)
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
        previewView.background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(if (curColor == PaletteColor.WHITE) Color.rgb(180, 180, 180) else Color.WHITE)
            setStroke(dp(1.5f).coerceAtLeast(2), getColor(R.color.editor_divider))
        }
        previewView.setImageDrawable(SquigglePreviewDrawable(this, brush, curColor, curScale))
        sizePresets.forEachIndexed { i, (_, presetScale) ->
            if (i < presetBtns.size) presetBtns[i].markActive(abs(curScale - presetScale) / presetScale < 0.14f)
        }
    }

    fun applyScale(nextScale: Float, syncSlider: Boolean) {
        curScale = nextScale.coerceIn(0.35f, 5.0f)
        brushScales[brush] = curScale
        prefs.edit().putFloat("scale_${brush.wire}", curScale).apply()
        canvasView.toolState = canvasView.toolState.copy(widthScale = curScale)
        if (syncSlider) sizeSlider.progress = scaleToProgress(curScale)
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
    overlayHost.showCard(
        box,
        gravity = grav,
        maxWidthDp = 320,
        marginStartDp = if (railOnRight) 12 else 66,
        marginEndDp = if (railOnRight) 66 else 12,
    )
}

internal fun StudioActivity.showShapePickerOverlay() {
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
    }
    box.addView(sheetTitle("Shape Tool"))
    for (kind in ShapeKind.entries) {
        val row = sheetActionButton(kind.label, active = canvasView.shapeKind == kind) {
            canvasView.shapeKind = kind
            canvasView.mode = EditorMode.SHAPE
            syncRailVisuals()
            overlayHost.dismiss()
        }
        box.addView(row, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(6) })
    }
    box.addView(chipButton(if (canvasView.angleSnap) "15° Angle snap: ON" else "15° Angle snap: OFF") {
        canvasView.angleSnap = !canvasView.angleSnap
        showShapePickerOverlay()
    }.apply { markActive(canvasView.angleSnap) }, LinearLayout.LayoutParams(-1, dp(40)).apply { topMargin = dp(4) })

    val grav = (if (railOnRight) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
    overlayHost.showCard(
        box,
        gravity = grav,
        maxWidthDp = 240,
        marginStartDp = if (railOnRight) 12 else 66,
        marginEndDp = if (railOnRight) 66 else 12,
    )
}

internal fun StudioActivity.showRecolorSelectionOverlay() {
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

internal fun StudioActivity.showPenCalibrationOverlay() {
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
        setTextColor(getColor(R.color.editor_secondary))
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
                    xs.clear(); ys.clear(); ps.clear()
                    xs.add(event.x); ys.add(event.y); ps.add(event.pressure.coerceIn(0f, 1f))
                    lastPadDrawMs = android.os.SystemClock.uptimeMillis()
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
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
                MotionEvent.ACTION_UP -> {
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
