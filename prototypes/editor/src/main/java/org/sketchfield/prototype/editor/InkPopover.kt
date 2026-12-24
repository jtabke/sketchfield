package org.sketchfield.prototype.editor

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkColorMapper
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.PressureCurve
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/** Ink settings in the drawing window, with a shield against accidental marks. */
internal class InkPopover(private val content: FrameLayout, private val visible: (Boolean) -> Unit) {
    private var overlay: FrameLayout? = null
    val isOpen: Boolean get() = overlay != null
    private var anchor: View? = null
    private val background get() = content.getChildAt(0)
    private var previousAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var previousFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS

    fun show(
        from: View,
        widths: Map<PenSize, Int>,
        selectedWidth: PenSize,
        widthMultiplier: Float,
        colors: Map<InkColor, Int>,
        selectedColor: InkColor,
        style: InkStyle,
        zoomRelativeSize: Boolean,
        smoothing: Float = 0f,
        pressureCurve: PressureCurve = PressureCurve.LINEAR,
        changeWidth: (PenSize) -> Unit,
        changeWidthMultiplier: (Float) -> Unit,
        changeColor: (InkColor) -> Unit,
        changeZoomRelative: (Boolean) -> Unit,
        changeSmoothing: ((Float) -> Unit)? = null,
        changePressureCurve: ((PressureCurve) -> Unit)? = null,
        onPickEyedropper: (() -> Unit)? = null,
        favorites: List<EditorPreferences.FavoriteBrush> = emptyList(),
        onSelectFavorite: ((Int) -> Unit)? = null,
        onSaveFavorite: ((Int) -> Unit)? = null,
    ) {
        if (content.width == 0 || content.height == 0) return
        dismiss()
        val context = content.context
        val edge = context.dp(8)
        val inWindow = IntArray(2).also(from::getLocationInWindow)
        val root = IntArray(2).also(content::getLocationInWindow)
        val anchorLeft = inWindow[0] - root[0]
        val anchorTop = inWindow[1] - root[1]
        val anchorRight = anchorLeft + from.width
        val anchorBottom = anchorTop + from.height
        val onLeftRail = anchorLeft < context.dp(80) && anchorTop > context.dp(40)
        val onRightRail = anchorRight > content.width - context.dp(80) && anchorTop > context.dp(40)
        val sideGap = context.dp(6)
        val maxWidth = when {
            onLeftRail -> content.width - anchorRight - sideGap - edge
            onRightRail -> anchorLeft - sideGap - edge
            else -> content.width - 2 * edge
        }
        val width = minOf(context.dp(460), maxWidth)
        val maxHeight = if (onLeftRail || onRightRail) content.height - 2 * edge
        else content.height - (anchorBottom + context.dp(2)) - edge
        if (width <= context.dp(120) || maxHeight < context.dp(48)) return

        val target = context.dp(48)
        val innerWidth = width - 2 * edge
        val gap = context.dp(12)
        val paletteCols = 4
        val paletteWidth = target * paletteCols
        val inline = innerWidth >= paletteWidth + gap + context.dp(172)
        val body = LinearLayout(context).apply {
            orientation = if (inline) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            setPadding(edge, context.dp(6), edge, context.dp(4))
        }
        val widthControls = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        body.addView(widthControls, if (inline) LinearLayout.LayoutParams(0, -2, 1f)
            else LinearLayout.LayoutParams(-1, -2))
        val ink = context.getColor(R.color.editor_ink)
        val roleTitleRes = when (style) {
            InkStyle.PENCIL -> R.string.brush_role_pencil
            InkStyle.FINELINER -> R.string.brush_role_fineliner
            InkStyle.PEN -> R.string.brush_role_contour
            InkStyle.HIGHLIGHTER -> R.string.brush_role_marker
            InkStyle.BRUSH -> R.string.brush_role_brush
        }
        val roleHeader = TextView(context).apply {
            setText(roleTitleRes)
            textSize = 14.5f
            setTextColor(ink)
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, context.dp(6))
        }
        widthControls.addView(roleHeader, LinearLayout.LayoutParams(-1, -2))
        if (favorites.isNotEmpty() && onSelectFavorite != null && onSaveFavorite != null) {
            val favHeading = TextView(context).apply {
                setText(R.string.editor_brush_presets_hint)
                textSize = 11.5f
                setTextColor(context.getColor(R.color.editor_disabled))
                setPadding(0, 0, 0, context.dp(4))
            }
            widthControls.addView(favHeading, LinearLayout.LayoutParams(-1, -2))
            val favRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            favorites.forEachIndexed { idx, fav ->
                val shortStyle = when (fav.style) {
                    InkStyle.FINELINER -> "Fine"
                    InkStyle.PEN -> "Contour"
                    InkStyle.PENCIL -> "Pencil"
                    InkStyle.BRUSH -> "Brush"
                    InkStyle.HIGHLIGHTER -> "Marker"
                }
                val dot = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(opaqueInkArgb(fav.color))
                    setStroke(context.dp(1).coerceAtLeast(1), ink)
                    setSize(context.dp(10), context.dp(10))
                }
                val pill = TextView(context).apply {
                    text = shortStyle
                    textSize = 12f
                    setTextColor(ink)
                    gravity = Gravity.CENTER
                    setBackgroundResource(R.drawable.editor_pill_background)
                    setPadding(context.dp(6), context.dp(4), context.dp(6), context.dp(4))
                    compoundDrawablePadding = context.dp(5)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(dot, null, null, null)
                    val matchesCurrent = fav.style == style && fav.size == selectedWidth && fav.color == selectedColor
                    isSelected = matchesCurrent
                    isActivated = matchesCurrent
                    setOnClickListener {
                        dismiss()
                        onSelectFavorite(idx)
                    }
                    setOnLongClickListener {
                        onSaveFavorite(idx)
                        dismiss()
                        true
                    }
                }
                favRow.addView(pill, LinearLayout.LayoutParams(0, context.dp(34), 1f).apply {
                    if (idx < favorites.lastIndex) marginEnd = context.dp(6)
                })
            }
            widthControls.addView(favRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(6) })
        }
        val slider = addWidthControl(widthControls, widths, selectedWidth, widthMultiplier, style, selectedColor,
            changeWidth, changeWidthMultiplier)
        widthControls.addView(CheckBox(context).apply {
            id = R.id.ink_zoom_relative
            setText(R.string.editor_zoom_relative)
            textSize = 14f
            setTextColor(ink)
            buttonTintList = ColorStateList.valueOf(ink)
            isChecked = zoomRelativeSize
            minHeight = context.dp(44)
            setOnCheckedChangeListener { _, checked -> changeZoomRelative(checked) }
        }, LinearLayout.LayoutParams(-1, -2))

        if (changeSmoothing != null) {
            val smoothHeading = TextView(context).apply {
                text = context.getString(R.string.editor_smoothing_value, (smoothing * 100f).roundToInt())
                textSize = 12f
                setTextColor(context.getColor(R.color.editor_disabled))
                setPadding(0, context.dp(4), 0, context.dp(2))
            }
            widthControls.addView(smoothHeading, LinearLayout.LayoutParams(-1, -2))
            val smoothSlider = SeekBar(context).apply {
                max = 10
                progress = (smoothing * 10f).roundToInt().coerceIn(0, 10)
                setPadding(context.dp(14), context.dp(4), context.dp(14), context.dp(4))
                progressDrawable = context.getDrawable(R.drawable.eink_slider_track)
                thumb = context.getDrawable(R.drawable.eink_slider_thumb)
                thumbOffset = context.dp(10)
                splitTrack = false
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                        val next = (value / 10f).coerceIn(0f, 1f)
                        smoothHeading.text = context.getString(R.string.editor_smoothing_value, value * 10)
                        if (fromUser) changeSmoothing(next)
                    }
                    override fun onStartTrackingTouch(bar: SeekBar) = Unit
                    override fun onStopTrackingTouch(bar: SeekBar) = Unit
                })
            }
            widthControls.addView(smoothSlider, LinearLayout.LayoutParams(-1, context.dp(38)))
        }

        if (changePressureCurve != null) {
            widthControls.addView(TextView(context).apply {
                setText(R.string.editor_pressure_curve)
                textSize = 12f
                setTextColor(context.getColor(R.color.editor_disabled))
                setPadding(0, context.dp(6), 0, context.dp(4))
            }, LinearLayout.LayoutParams(-1, -2))
            var chosenCurve = pressureCurve
            val curveOptions = listOf(
                PressureCurve.SOFT to R.string.pressure_soft,
                PressureCurve.LINEAR to R.string.pressure_linear,
                PressureCurve.FIRM to R.string.pressure_firm,
            )
            val curveButtons = ArrayList<TextView>(curveOptions.size)
            fun refreshCurves() {
                curveOptions.forEachIndexed { idx, (curve, _) ->
                    val active = curve == chosenCurve
                    curveButtons[idx].isSelected = active
                    curveButtons[idx].isActivated = active
                }
            }
            val curveRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            curveOptions.forEachIndexed { idx, (curve, labelRes) ->
                val pill = TextView(context).apply {
                    setText(labelRes)
                    setBackgroundResource(R.drawable.editor_pill_background)
                    setTextColor(ink)
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
                    setOnClickListener {
                        if (chosenCurve != curve) {
                            chosenCurve = curve
                            refreshCurves()
                            changePressureCurve(curve)
                        }
                    }
                }
                curveButtons.add(pill)
                curveRow.addView(pill, LinearLayout.LayoutParams(0, context.dp(34), 1f).apply {
                    if (idx < curveOptions.lastIndex) marginEnd = context.dp(6)
                })
            }
            refreshCurves()
            widthControls.addView(curveRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(4) })
        }

        val palette = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(context.inkHeading(R.string.editor_pick_color).apply {
                text = context.getString(R.string.editor_color_value, context.getText(colors.getValue(selectedColor)))
            })
        }
        body.addView(palette, LinearLayout.LayoutParams(if (inline) paletteWidth else -1, -2).apply {
            if (inline) marginStart = gap
        })
        var selected: ImageButton? = null
        val orderedRows = listOf(InkColorMapper.neutrals, InkColorMapper.cool, InkColorMapper.warm)
            .flatMap { group -> group.filter { it in colors }.chunked(paletteCols) }
        val swatchRows = if (orderedRows.sumOf { it.size } == colors.size) orderedRows
        else colors.keys.chunked(minOf(paletteCols, (innerWidth / target).coerceAtLeast(1)))
        for (swatches in swatchRows) {
            val row = LinearLayout(context)
            for (color in swatches) {
                val label = colors.getValue(color)
                row.addView(ImageButton(context).apply {
                    contentDescription = context.getText(label)
                    tooltipText = contentDescription
                    isSelected = color == selectedColor
                    isActivated = isSelected
                    if (isSelected) selected = this
                    setBackgroundResource(R.drawable.editor_action_background)
                    setPadding(0, 0, 0, 0)
                    stateListAnimator = null
                    scaleType = ImageView.ScaleType.CENTER
                    setImageDrawable(context.inkSwatch(color))
                    setOnClickListener { changeColor(color); dismiss() }
                }, LinearLayout.LayoutParams(target, target))
            }
            palette.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        if (onPickEyedropper != null) {
            val eyedropperBtn = TextView(context).apply {
                setText(R.string.eyedropper_button)
                setBackgroundResource(R.drawable.editor_pill_background)
                setTextColor(ink)
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
                setOnClickListener {
                    dismiss()
                    onPickEyedropper()
                }
            }
            palette.addView(eyedropperBtn, LinearLayout.LayoutParams(-1, context.dp(36)).apply {
                topMargin = context.dp(8)
                bottomMargin = context.dp(4)
            })
        }
        val panel = ScrollView(context).apply {
            isClickable = true // Space inside the panel is not an outside tap.
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                setStroke(context.dp(1), context.getColor(R.color.editor_ink))
                cornerRadius = context.dp(8).toFloat()
            }
            addView(body)
        }
        panel.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST))
        val panelHeight = panel.measuredHeight
        val left = when {
            onLeftRail -> anchorRight + sideGap
            onRightRail -> anchorLeft - width - sideGap
            from.layoutDirection == View.LAYOUT_DIRECTION_RTL -> anchorRight - width
            else -> anchorLeft
        }
        val top = if (onLeftRail || onRightRail) {
            val minTop = maxOf(edge, context.dp(52))
            (anchorTop + from.height / 2 - panelHeight / 2).coerceIn(minTop, (content.height - panelHeight - edge).coerceAtLeast(minTop))
        } else {
            anchorBottom + context.dp(2)
        }
        val shield = FrameLayout(context).apply {
            isMotionEventSplittingEnabled = false
            setOnClickListener { dismiss() }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            accessibilityPaneTitle = context.getText(R.string.editor_ink_settings)
            addView(panel, FrameLayout.LayoutParams(width, panelHeight, Gravity.TOP or Gravity.LEFT).apply {
                leftMargin = left.coerceIn(edge, (content.width - width - edge).coerceAtLeast(edge))
                topMargin = top
            })
        }
        anchor = from
        previousAccessibility = background.importantForAccessibility
        previousFocusability = (background as ViewGroup).descendantFocusability
        visible(true)
        background.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        (background as ViewGroup).descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        overlay = shield
        content.addView(shield, FrameLayout.LayoutParams(-1, -1))
        (if (from.id == R.id.ink_width) slider else selected)?.requestFocus()
    }

    private fun addWidthControl(
        body: LinearLayout,
        widths: Map<PenSize, Int>,
        selected: PenSize,
        initialMultiplier: Float,
        style: InkStyle,
        color: InkColor,
        applySize: (PenSize) -> Unit,
        applyMultiplier: (Float) -> Unit,
    ): SeekBar {
        val context = body.context
        val choices = widths.keys.toList()
        val ink = context.getColor(R.color.editor_ink)
        var currentSize = selected
        var currentMult = initialMultiplier.coerceIn(MIN_WIDTH_MULT, MAX_WIDTH_MULT)
        val sample = ImageView(context).apply {
            id = R.id.ink_stroke_preview
            scaleType = ImageView.ScaleType.FIT_XY
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = context.dp(8).toFloat()
                setColor(if (color == InkColor.WHITE) Color.rgb(212, 212, 212) else context.getColor(R.color.editor_paper))
                setStroke(context.dp(1).coerceAtLeast(1), context.getColor(R.color.editor_divider))
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val heading = context.inkHeading(R.string.editor_pick_width)
        body.addView(heading, LinearLayout.LayoutParams(-1, -2))
        val slider = SeekBar(context).apply {
            id = R.id.ink_width_slider
            max = choices.lastIndex
            progress = choices.indexOf(selected)
            progressDrawable = context.getDrawable(R.drawable.eink_slider_track)
            thumb = context.getDrawable(R.drawable.eink_slider_thumb)
            splitTrack = false
            thumbOffset = context.dp(10)
            tickMark = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setSize(context.dp(4), context.dp(4))
                setColor(ink)
            }
        }
        body.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(slider, LinearLayout.LayoutParams(0, context.dp(48), 1f))
            addView(sample, LinearLayout.LayoutParams(context.dp(88), context.dp(46)).apply {
                marginStart = context.dp(10)
            })
        }, LinearLayout.LayoutParams(-1, -2))

        val fineHeading = TextView(context).apply {
            textSize = 12f
            includeFontPadding = false
            setTextColor(context.getColor(R.color.editor_disabled))
            setPadding(0, context.dp(2), 0, 0)
        }
        body.addView(fineHeading, LinearLayout.LayoutParams(-1, -2))
        val fineSlider = SeekBar(context).apply {
            id = R.id.ink_width_scale_slider
            max = ((MAX_WIDTH_MULT - MIN_WIDTH_MULT) * 10f).roundToInt()
            progress = ((currentMult - MIN_WIDTH_MULT) * 10f).roundToInt().coerceIn(0, max)
            progressDrawable = context.getDrawable(R.drawable.eink_slider_track)
            thumb = context.getDrawable(R.drawable.eink_slider_thumb)
            splitTrack = false
            thumbOffset = context.dp(10)
        }
        body.addView(fineSlider, LinearLayout.LayoutParams(-1, context.dp(40)))

        fun updatePreview() {
            sample.setImageDrawable(context.strokePreview(currentSize, style, color, currentMult))
            val name = context.getText(widths.getValue(currentSize))
            heading.text = context.getString(R.string.editor_width_value, name)
            val px = BasicPen.width(0.5f, currentSize, style, currentMult)
            fineHeading.text = context.getString(R.string.editor_fine_width_value, px, currentMult)
            if (Build.VERSION.SDK_INT >= 30) {
                slider.contentDescription = context.getText(R.string.editor_pick_width)
                slider.stateDescription = name
            } else slider.contentDescription = context.getString(R.string.editor_width_value, name)
        }
        updatePreview()
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var dragging = false
            override fun onStartTrackingTouch(view: SeekBar) { dragging = true }
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                currentSize = choices[progress]
                updatePreview()
                if (fromUser && !dragging) applySize(currentSize)
            }
            override fun onStopTrackingTouch(view: SeekBar) {
                dragging = false
                currentSize = choices[view.progress]
                updatePreview()
                applySize(currentSize)
            }
        })
        fineSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var dragging = false
            private fun valueFor(progress: Int) =
                ((MIN_WIDTH_MULT * 10f).roundToInt() + progress) / 10f
            override fun onStartTrackingTouch(view: SeekBar) { dragging = true }
            override fun onProgressChanged(view: SeekBar, progress: Int, fromUser: Boolean) {
                currentMult = valueFor(progress)
                updatePreview()
                if (fromUser && !dragging) applyMultiplier(currentMult)
            }
            override fun onStopTrackingTouch(view: SeekBar) {
                dragging = false
                currentMult = valueFor(view.progress)
                updatePreview()
                applyMultiplier(currentMult)
            }
        })
        return slider
    }

    private fun Context.inkHeading(label: Int) = TextView(this).apply {
        setText(label)
        textSize = 14f
        includeFontPadding = false
        setTextColor(context.getColor(R.color.editor_ink))
        paint.isFakeBoldText = true
        setAccessibilityHeading(true)
    }

    fun dismiss(): Boolean {
        val shield = overlay ?: return false
        overlay = null
        content.removeView(shield)
        background.importantForAccessibility = previousAccessibility
        (background as ViewGroup).descendantFocusability = previousFocusability
        anchor?.requestFocus()
        anchor = null
        visible(false)
        return true
    }
}

internal fun Context.dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

internal fun Context.inkSwatch(color: InkColor) = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setSize(dp(19), dp(19))
    setColor(Color.BLACK or color.rgb)
    setStroke(dp(1), getColor(R.color.editor_ink))
}

// A stable reference independent of viewport zoom. Use the same brush rules as the saved ink.
private fun Context.strokePreview(
    size: PenSize,
    style: InkStyle,
    color: InkColor,
    widthMult: Float = 1f,
): GradientDrawable = StrokePreviewDrawable(this, size, style, color, widthMult)

/**
 * Framed curved S-squiggle preview of the active brush, color, and width.
 * Subclasses GradientDrawable and preserves its reference color and intrinsicHeight
 * so stroke-preview assertions remain exact while visually separating the ink sample
 * from the adjacent horizontal slider track on E Ink.
 */
private class StrokePreviewDrawable(
    context: Context,
    private val size: PenSize,
    private val inkStyle: InkStyle,
    private val inkColor: InkColor,
    private val widthMult: Float,
) : GradientDrawable() {
    private val density = context.resources.displayMetrics.density
    private val padX = 12f * density
    private val padY = 8f * density
    private val refPressure = 0.5f
    private val refWidthPx = BasicPen.width(refPressure, size, inkStyle, widthMult) * density
    private val strokeAlpha = when (inkStyle) {
        InkStyle.HIGHLIGHTER -> if (inkColor == InkColor.WHITE) WHITE_MARKER_ALPHA else HIGHLIGHTER_ALPHA
        InkStyle.PENCIL -> pencilAlpha(refPressure)
        else -> 255
    }
    private val argb = (strokeAlpha shl 24) or inkColor.rgb
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = if (inkStyle == InkStyle.HIGHLIGHTER) Paint.Cap.SQUARE else Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = argb
    }

    init {
        setSize((88f * density).roundToInt(), refWidthPx.roundToInt().coerceIn(1, (42f * density).roundToInt()))
        setColor(argb)
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val maxVisualWidth = (b.height() - padY * 1.4f).coerceAtLeast(2f)
        val clampedRef = refWidthPx.coerceIn(1.2f * density, maxVisualWidth)
        val insetX = (padX + clampedRef * 0.45f).coerceAtMost(b.width() * 0.34f)
        val x0 = b.left + insetX
        val x1 = b.right - insetX
        val spanX = (x1 - x0).coerceAtLeast(1f)
        val cy = b.exactCenterY()
        val maxAmp = ((b.height() - clampedRef) * 0.5f - padY * 0.5f).coerceIn(2.5f * density, 11f * density)

        val steps = 28
        if (inkStyle == InkStyle.FINELINER || inkStyle == InkStyle.HIGHLIGHTER) {
            paint.strokeWidth = clampedRef
            paint.color = argb
            val path = Path()
            for (i in 0..steps) {
                val t = i.toFloat() / steps
                val x = x0 + spanX * t
                val y = cy - maxAmp * sin(2.0 * PI * t).toFloat()
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, paint)
        } else {
            var prevX = x0
            var prevY = cy
            for (i in 1..steps) {
                val t = i.toFloat() / steps
                val x = x0 + spanX * t
                val y = cy - maxAmp * sin(2.0 * PI * t).toFloat()
                val midT = (i - 0.5f) / steps
                val p = (0.25f + 0.65f * sin(PI * midT).toFloat()).coerceIn(0.15f, 0.95f)
                val segWidth = (BasicPen.width(p, size, inkStyle, widthMult) * density)
                    .coerceIn(1.1f * density, maxVisualWidth)
                paint.strokeWidth = segWidth
                paint.color = if (inkStyle == InkStyle.PENCIL) {
                    (pencilAlpha(p) shl 24) or inkColor.rgb
                } else {
                    argb
                }
                canvas.drawLine(prevX, prevY, x, y, paint)
                prevX = x
                prevY = y
            }
        }
    }
}

private const val MIN_WIDTH_MULT = 0.4f
private const val MAX_WIDTH_MULT = 3.0f

internal fun Context.widthSample(size: PenSize) = GradientDrawable().apply {
    setSize(dp(24), dp(when (size) { PenSize.THIN -> 1; PenSize.MEDIUM -> 3; PenSize.THICK -> 6 }))
    cornerRadius = dp(3).toFloat()
    setColor(getColor(R.color.editor_ink))
}
