package org.sketchfield.app

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import org.sketchfield.platform.android.StrokeRenderer
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.LineStyle
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.ShapeKind

/**
 * Shared monochrome E Ink UI primitives and custom drawables used across [StudioActivity],
 * [DirectoryView], and overlay sheets. Keeps tap response instantaneous (zero ScrollView tap
 * delay, zero elevation/ripple overhead, paced ~20 Hz sliders).
 */

internal fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()
internal fun Context.dp(v: Float): Int = (v * resources.displayMetrics.density).roundToInt()

internal fun View.markActive(active: Boolean) {
    isSelected = active
    isActivated = active
}

internal fun LinearLayout.LayoutParams.marginHorizontal(px: Int) {
    marginStart = px
    marginEnd = px
}

internal fun Context.einkScroll(showScrollbar: Boolean = true): ScrollView = object : ScrollView(this) {
    // Eliminate Android's 100 ms ScrollView tap-timeout delay on E Ink panels.
    override fun shouldDelayChildPressedState(): Boolean = false
}.apply {
    overScrollMode = View.OVER_SCROLL_NEVER
    isVerticalScrollBarEnabled = showScrollbar
    if (showScrollbar) isScrollbarFadingEnabled = false
}

internal fun Context.einkDivider(): View = View(this).apply {
    setBackgroundColor(getColor(R.color.editor_divider))
}

internal fun Context.einkCardPill(selected: Boolean = false): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.RECTANGLE
    cornerRadius = dp(9).toFloat()
    setColor(getColor(R.color.editor_paper))
    setStroke(dp(if (selected) 2.5f else 2f).coerceAtLeast(3), getColor(R.color.editor_ink))
}

internal fun Context.iconActionButton(iconRes: Int, desc: String, onClick: () -> Unit): ImageButton =
    ImageButton(this).apply {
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

internal fun Context.chipButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
    text = label
    textSize = 13f
    setTextColor(getColor(R.color.editor_ink))
    gravity = Gravity.CENTER
    setBackgroundResource(R.drawable.editor_pill_background)
    setPadding(dp(12), dp(6), dp(12), dp(6))
    setOnClickListener { onClick() }
}

internal fun Context.sheetActionButton(
    label: String,
    enabled: Boolean = true,
    active: Boolean = false,
    onClick: () -> Unit,
): TextView = chipButton(label, onClick).apply {
    isEnabled = enabled
    alpha = if (enabled) 1f else 0.38f
    markActive(active)
    gravity = Gravity.START or Gravity.CENTER_VERTICAL
    setPadding(dp(14), dp(8), dp(14), dp(8))
}

internal fun Context.menuRow(title: String, detail: String, active: Boolean, onClick: () -> Unit): View =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundResource(R.drawable.editor_pill_background)
        markActive(active)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        addView(TextView(this@menuRow).apply {
            text = title
            textSize = 13.5f
            setTextColor(getColor(R.color.editor_ink))
            typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(TextView(this@menuRow).apply {
            text = detail
            textSize = 12f
            setTextColor(getColor(R.color.editor_secondary))
        })
        setOnClickListener { onClick() }
    }

internal fun Context.sheetTitle(text: String): TextView = TextView(this).apply {
    this.text = text
    textSize = 16f
    typeface = Typeface.DEFAULT_BOLD
    setTextColor(getColor(R.color.editor_ink))
}

internal fun Context.sectionHint(text: String): TextView = TextView(this).apply {
    this.text = text
    textSize = 12f
    typeface = Typeface.DEFAULT_BOLD
    setTextColor(getColor(R.color.editor_secondary))
    setPadding(0, dp(6), 0, dp(3))
}

private sealed interface SliderTrackState {
    data object Idle : SliderTrackState
    data class Tracking(var lastEmitMs: Long) : SliderTrackState
}

internal fun Context.einkSlider(
    max: Int,
    progress: Int,
    enabled: Boolean = true,
    onChange: (Int, Boolean) -> Unit,
): SeekBar = SeekBar(this).apply {
    this.max = max
    this.progress = progress
    isEnabled = enabled
    progressDrawable = getDrawable(R.drawable.eink_slider_track)
    thumb = getDrawable(R.drawable.eink_slider_thumb)
    thumbOffset = dp(10)
    splitTrack = false
    var trackState: SliderTrackState = SliderTrackState.Idle
    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
            if (!fromUser) {
                onChange(value, false)
                return
            }
            // Pace E Ink slider drags to ~20 Hz (48 ms) so dragging size/opacity never floods EPD.
            val now = android.os.SystemClock.uptimeMillis()
            val tracking = trackState as? SliderTrackState.Tracking
            if (tracking == null) {
                trackState = SliderTrackState.Tracking(now)
                onChange(value, true)
            } else if (now - tracking.lastEmitMs >= 48L) {
                tracking.lastEmitMs = now
                onChange(value, true)
            }
        }
        override fun onStartTrackingTouch(bar: SeekBar) {
            trackState = SliderTrackState.Tracking(0L)
        }
        override fun onStopTrackingTouch(bar: SeekBar) {
            trackState = SliderTrackState.Idle
            onChange(bar.progress, true)
        }
    })
}

internal fun Context.colorSwatch(color: PaletteColor, sizePx: Int): Drawable = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setSize(sizePx, sizePx)
    setColor(color.argb)
    setStroke(dp(1.5f).coerceAtLeast(2), getColor(R.color.editor_ink))
}

internal fun Context.buildBrushBadge(
    brush: ProductBrush,
    color: PaletteColor,
    selected: Boolean,
    sizeBucket: Int = 1,
): Drawable {
    val iconRes = when (brush) {
        ProductBrush.PENCIL -> R.drawable.ic_pencil
        ProductBrush.FINELINER -> R.drawable.ic_fineliner
        ProductBrush.CONTOUR -> R.drawable.ic_pen
        ProductBrush.CHISEL -> R.drawable.ic_chisel
        ProductBrush.MARKER -> R.drawable.ic_highlighter
        ProductBrush.BRUSH -> R.drawable.ic_brush
    }
    val base = getDrawable(iconRes)!!.mutate()
    val ink = getColor(R.color.editor_ink)
    base.setTint(ink)
    val d = resources.displayMetrics.density
    val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = ink
        textSize = 8.5f * d
        textAlign = Paint.Align.CENTER
        isFakeBoldText = selected
    }
    val dotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; this.color = color.argb }
    val dotRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * d
        this.color = if (color == PaletteColor.WHITE) ink else Color.WHITE
    }
    val dotRadius = when (sizeBucket.coerceIn(0, 3)) {
        0 -> 2.4f * d
        1 -> 3.2f * d
        2 -> 4.0f * d
        else -> 4.7f * d
    }
    val iconSize = dp(27)
    return object : Drawable() {
        override fun getIntrinsicWidth(): Int = dp(48)
        override fun getIntrinsicHeight(): Int = dp(46)
        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val left = (cx - iconSize * 0.5f).toInt()
            val top = b.top + dp(2)
            base.setBounds(left, top, left + iconSize, top + iconSize)
            base.draw(canvas)
            val dotCx = b.right - 6.5f * d
            val dotCy = b.top + 6.5f * d
            canvas.drawCircle(dotCx, dotCy, dotRadius, dotFill)
            canvas.drawCircle(dotCx, dotCy, dotRadius, dotRing)
            canvas.drawText(brush.shortLabel, cx, b.bottom - 2.5f * d, textPaint)
        }
        override fun setAlpha(alpha: Int) { base.alpha = alpha }
        override fun setColorFilter(cf: ColorFilter?) { base.colorFilter = cf }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}

internal fun Context.buildShapeBadge(kind: ShapeKind, style: LineStyle): Drawable {
    val d = resources.displayMetrics.density
    val sizePx = dp(24)
    val ink = getColor(R.color.editor_ink)
    val strokePx = dp(2.0f).toFloat()
    val effect = when (style) {
        LineStyle.SOLID -> null
        LineStyle.DASHED -> DashPathEffect(floatArrayOf(4.5f * d, 3.2f * d), 0f)
        LineStyle.DOTTED -> DashPathEffect(floatArrayOf(0.5f, 4.2f * d), 0f)
    }
    val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        color = ink
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        pathEffect = effect
    }
    val solidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.style = Paint.Style.STROKE
        color = ink
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    val path = Path()
    val headPath = Path()
    val rect = RectF()
    return object : Drawable() {
        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.width() <= 0 || b.height() <= 0) return
            val pad = minOf(4f * d, minOf(b.width(), b.height()) * 0.2f)
            val left = b.left + pad
            val top = b.top + pad
            val right = b.right - pad
            val bottom = b.bottom - pad
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val vInset = minOf(1.5f * d, (bottom - top) * 0.12f)

            path.reset()
            when (kind) {
                ShapeKind.LINE -> {
                    path.moveTo(left, bottom)
                    path.lineTo(right, top)
                    canvas.drawPath(path, strokePaint)
                }
                ShapeKind.ARROW -> {
                    path.moveTo(left, bottom)
                    path.lineTo(right, top)
                    canvas.drawPath(path, strokePaint)
                    val head = minOf(6.2f * d, (right - left) * 0.42f)
                    headPath.reset()
                    headPath.moveTo(right - head, top)
                    headPath.lineTo(right, top)
                    headPath.lineTo(right, top + head)
                    canvas.drawPath(headPath, solidPaint)
                }
                ShapeKind.RECTANGLE -> {
                    rect.set(left, top + vInset, right, bottom - vInset)
                    path.addRect(rect, Path.Direction.CW)
                    canvas.drawPath(path, strokePaint)
                }
                ShapeKind.ROUNDED_RECT -> {
                    rect.set(left, top + vInset, right, bottom - vInset)
                    val r = 3.5f * d
                    path.addRoundRect(rect, r, r, Path.Direction.CW)
                    canvas.drawPath(path, strokePaint)
                }
                ShapeKind.ELLIPSE -> {
                    rect.set(left, top + vInset, right, bottom - vInset)
                    path.addOval(rect, Path.Direction.CW)
                    canvas.drawPath(path, strokePaint)
                }
                ShapeKind.DIAMOND -> {
                    path.moveTo(cx, top)
                    path.lineTo(right, cy)
                    path.lineTo(cx, bottom)
                    path.lineTo(left, cy)
                    path.close()
                    canvas.drawPath(path, strokePaint)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            solidPaint.alpha = alpha
        }

        override fun setColorFilter(cf: ColorFilter?) {
            strokePaint.colorFilter = cf
            solidPaint.colorFilter = cf
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}

private val previewStrokeRenderer = StrokeRenderer()
private val previewIdentityCamera = Camera(left = 0.0, top = 0.0, scale = 1.0, angleRad = 0.0)

/**
 * Renders the brush popover preview through the exact same [StrokeRenderer.drawStroke] pipeline
 * used on the canvas (1:1 physical pixels at 100% zoom), so Pencil graphite tooth, Chisel 40°
 * calligraphy nib, Contour/Brush pressure taper, Fineliner weight, and Marker opacity match
 * what actually gets drawn on screen.
 */
internal class SquigglePreviewDrawable(
    context: Context,
    private val brush: ProductBrush,
    private val color: PaletteColor,
    private val scale: Float,
) : Drawable() {
    private val d = context.resources.displayMetrics.density
    private var cachedW = -1
    private var cachedH = -1
    private var cachedSamples: PackedSamples? = null

    private fun samplesFor(w: Int, h: Int, left: Int, top: Int): PackedSamples {
        val existing = cachedSamples
        if (existing != null && cachedW == w && cachedH == h) return existing
        val padX = (18f * d).toDouble()
        val x0 = left + padX
        val x1 = (left + w - padX).coerceAtLeast(x0 + 8.0)
        val cy = top + h * 0.5
        val amp = minOf(10.0 * d, h * 0.24)
        val steps = 48
        val pts = ArrayList<InputPoint>(steps + 1)
        for (i in 0..steps) {
            val t = i.toDouble() / steps
            val x = x0 + (x1 - x0) * t
            val y = cy - amp * sin(2.0 * PI * t)
            // Use realistic sketching pressure & natural ~35° hand-hold tilt for Pencil so
            // NeoCharcoalPen's popover preview matches real hand-drawn width & porous grain 1:1.
            val p = if (brush == ProductBrush.PENCIL) {
                (0.22 + 0.42 * sin(PI * t)).toFloat().coerceIn(0.20f, 0.68f)
            } else {
                (0.18 + 0.72 * sin(PI * t)).toFloat().coerceIn(0.15f, 0.95f)
            }
            val tilt = if (brush == ProductBrush.PENCIL) 0.62f else 0f
            pts.add(InputPoint(x, y, i * 8L, p, tilt))
        }
        return PackedSamples.from(pts).also {
            cachedW = w
            cachedH = h
            cachedSamples = it
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val samples = samplesFor(b.width(), b.height(), b.left, b.top)
        val saved = canvas.save()
        canvas.clipRect(b)
        try {
            previewStrokeRenderer.drawStroke(
                canvas = canvas,
                samples = samples,
                brush = brush,
                color = color,
                widthScale = scale,
                camera = previewIdentityCamera,
                tone = PaperTone.WHITE,
                fastLivePreview = false,
                strokeId = 42L,
            )
        } finally {
            canvas.restoreToCount(saved)
        }
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(cf: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal fun Context.einkSheetColumn(padH: Int = 14, padV: Int = 12): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padH), dp(padV), dp(padH), dp(padV))
    }

internal fun LinearLayout.addMenuRow(
    title: String,
    value: String,
    active: Boolean,
    heightDp: Int = 42,
    bottomMarginDp: Int = 5,
    onClick: () -> Unit,
) {
    addView(
        context.menuRow(title, value, active, onClick),
        LinearLayout.LayoutParams(-1, context.dp(heightDp)).apply { bottomMargin = context.dp(bottomMarginDp) },
    )
}

internal fun LinearLayout.addChipOption(
    label: String,
    active: Boolean = false,
    heightDp: Int = 40,
    bottomMarginDp: Int = 5,
    onClick: () -> Unit,
) {
    addView(
        context.chipButton(label, onClick).apply { markActive(active) },
        LinearLayout.LayoutParams(-1, context.dp(heightDp)).apply { bottomMargin = context.dp(bottomMarginDp) },
    )
}

/** Framed white (or tinted) preview box with consistent E Ink corner radius and crisp divider stroke. */
internal fun Context.einkPreviewFrame(bgColor: Int = Color.WHITE): GradientDrawable = GradientDrawable().apply {
    cornerRadius = dp(8).toFloat()
    setColor(bgColor)
    setStroke(dp(1.5f).coerceAtLeast(2), getColor(R.color.editor_divider))
}

/** Equal-width horizontal visual chip selector with consistent E Ink active border styling. */
internal class VisualChipGroup(private val views: List<View>) {
    fun setActive(predicate: (Int) -> Boolean) {
        views.forEachIndexed { idx, v ->
            v.markActive(predicate(idx))
            v.invalidate()
        }
    }
}

/**
 * Equal-width horizontal row of crisp monochrome dot-size chips (Fine -> XL)
 * communicating stroke/eraser thickness at a glance without text clutter.
 */
internal fun LinearLayout.addDotSizeRow(
    dotRadiiDp: List<Float>,
    heightDp: Int = 36,
    gapDp: Int = 5,
    bottomMarginDp: Int = 6,
    onSelect: (Int) -> Unit,
): VisualChipGroup {
    val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    val chips = ArrayList<View>(dotRadiiDp.size)
    val inkColor = context.getColor(R.color.editor_ink)
    val density = context.resources.displayMetrics.density
    dotRadiiDp.forEachIndexed { idx, radiusDp ->
        val radiusPx = radiusDp * density
        val chip = object : View(context) {
            private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = inkColor
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val maxR = (minOf(width, height) * 0.5f - 4f * density).coerceAtLeast(1.5f)
                canvas.drawCircle(width * 0.5f, height * 0.5f, radiusPx.coerceIn(1.5f, maxR), dotPaint)
            }
        }.apply {
            contentDescription = "Size ${idx + 1}"
            setBackgroundResource(R.drawable.editor_pill_background)
            isClickable = true
            isFocusable = true
            setOnClickListener { onSelect(idx) }
        }
        chips.add(chip)
        row.addView(chip, LinearLayout.LayoutParams(0, context.dp(heightDp), 1f).apply {
            if (idx > 0) marginStart = context.dp(gapDp)
        })
    }
    addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(bottomMarginDp) })
    return VisualChipGroup(chips)
}

/** Equal-width horizontal segmented chip selector with consistent E Ink active-bold styling. */
internal class SegmentedChipGroup(private val buttons: List<TextView>) {
    fun setActive(predicate: (Int) -> Boolean) {
        buttons.forEachIndexed { idx, btn ->
            val active = predicate(idx)
            btn.markActive(active)
            btn.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }
}

internal fun LinearLayout.addSegmentedChips(
    labels: List<String>,
    heightDp: Int = 36,
    textSizeSp: Float = 12f,
    gapDp: Int = 5,
    bottomMarginDp: Int = 6,
    onSelect: (Int) -> Unit,
): SegmentedChipGroup {
    val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    val btns = ArrayList<TextView>(labels.size)
    labels.forEachIndexed { idx, label ->
        val btn = context.chipButton(label) { onSelect(idx) }.apply { textSize = textSizeSp }
        btns.add(btn)
        row.addView(btn, LinearLayout.LayoutParams(0, context.dp(heightDp), 1f).apply {
            if (idx > 0) marginStart = context.dp(gapDp)
        })
    }
    addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(bottomMarginDp) })
    return SegmentedChipGroup(btns)
}

/** Shared 4-row Kaleido 3 color swatch grid used by Brush Tune and Selection Recolor popovers. */
internal fun LinearLayout.addPaletteGrid(
    selectedColor: PaletteColor? = null,
    swatchHeightDp: Int = 44,
    rowMarginBottomDp: Int = 3,
    onPick: (PaletteColor) -> Unit,
) {
    for (group in listOf(PaletteColor.grayscaleRow, PaletteColor.coolRow, PaletteColor.warmRow, PaletteColor.earthRow)) {
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (c in group) {
            val sw = ImageButton(context).apply {
                contentDescription = c.label
                setBackgroundResource(R.drawable.editor_action_background)
                stateListAnimator = null
                scaleType = ImageView.ScaleType.CENTER
                if (selectedColor != null) markActive(c == selectedColor)
                setImageDrawable(context.colorSwatch(c, context.dp(22)))
                setOnClickListener { onPick(c) }
            }
            row.addView(sw, LinearLayout.LayoutParams(context.dp(48), context.dp(swatchHeightDp)).apply {
                marginEnd = context.dp(6)
            })
        }
        addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = context.dp(rowMarginBottomDp) })
    }
}

/** Present a tool popover anchored beside the left/right rail. */
internal fun StudioActivity.showRailPopover(content: View, maxWidthDp: Int, anchorView: View? = null) {
    val grav = (if (railOnRight) Gravity.END else Gravity.START) or Gravity.TOP
    overlayHost.showCard(
        content,
        gravity = grav,
        maxWidthDp = maxWidthDp,
        marginStartDp = if (railOnRight) 12 else 66,
        marginEndDp = if (railOnRight) 66 else 12,
        anchorView = anchorView,
    )
}

/** Present a top-right workspace sheet aligned below the 48 dp top bar. */
internal fun StudioActivity.showTopEndSheet(content: View, maxWidthDp: Int) {
    overlayHost.showCard(
        content,
        gravity = Gravity.END or Gravity.TOP,
        maxWidthDp = maxWidthDp,
        marginTopDp = 54,
        marginEndDp = 10,
    )
}

internal fun Activity.hideKeyboard() {
    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
    val token = currentFocus?.windowToken ?: window.decorView.windowToken
    imm.hideSoftInputFromWindow(token, 0)
}

internal fun Activity.showPromptOverlay(
    overlayHost: OverlayHost,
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
