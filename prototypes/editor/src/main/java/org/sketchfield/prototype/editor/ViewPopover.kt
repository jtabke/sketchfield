package org.sketchfield.prototype.editor

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.sketchfield.core.canvas.PageFrame
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.SymmetryGuide
import org.sketchfield.core.canvas.ViewBookmark
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkBounds
import kotlin.math.roundToInt

/** Canvas view controls anchored to the top zoom badge, with a shield against accidental marks. */
internal class ViewPopover(private val content: FrameLayout, private val visible: (Boolean) -> Unit) {
    private var overlay: FrameLayout? = null
    val isOpen: Boolean get() = overlay != null
    private var anchor: View? = null
    private val background get() = content.getChildAt(0)
    private var previousAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var previousFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS

    fun show(
        from: View,
        zoomPercent: Int,
        rotationLocked: Boolean,
        angleSnap: Boolean,
        gridSnap: Boolean = false,
        rulerVisible: Boolean = false,
        symmetryMode: SymmetryGuide.Mode = SymmetryGuide.Mode.OFF,
        currentGrid: PaperGrid,
        bookmarks: List<ViewBookmark>,
        pageFrames: List<PageFrame> = emptyList(),
        canAddBookmark: Boolean,
        document: StrokeDocument? = null,
        visibleWorldBounds: (() -> InkBounds?)? = null,
        onPanToWorld: ((Double, Double) -> Unit)? = null,
        onResetZoom: () -> Unit,
        onFitAll: () -> Unit,
        onToggleRotationLock: (Boolean) -> Unit,
        onToggleAngleSnap: (Boolean) -> Unit,
        onToggleGridSnap: ((Boolean) -> Unit)? = null,
        onToggleRuler: ((Boolean) -> Unit)? = null,
        onSelectSymmetry: ((SymmetryGuide.Mode) -> Unit)? = null,
        onSelectGrid: (PaperGrid) -> Unit,
        onJumpBookmark: (ViewBookmark) -> Unit,
        onSaveBookmark: () -> Unit,
        onDeleteBookmark: (ViewBookmark) -> Unit,
    ) {
        if (content.width == 0 || content.height == 0) return
        dismiss()
        val context = content.context
        val edge = context.dp(8)
        val inWindow = IntArray(2).also(from::getLocationInWindow)
        val root = IntArray(2).also(content::getLocationInWindow)
        val anchorLeft = inWindow[0] - root[0]
        val anchorRight = anchorLeft + from.width
        val anchorBottom = inWindow[1] - root[1] + from.height
        val width = minOf(context.dp(340), content.width - 2 * edge)
        val top = (anchorBottom + context.dp(4)).coerceAtLeast(edge)
        val maxHeight = content.height - top - edge
        if (width <= context.dp(120) || maxHeight < context.dp(48)) return

        val regular = EInkTheme.regular(context)
        val semibold = EInkTheme.semibold(context)
        val ink = context.getColor(R.color.editor_ink)
        val muted = context.getColor(R.color.editor_disabled)
        val dividerColor = context.getColor(R.color.editor_divider)
        val pad = context.dp(14)

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        // 0. Interactive infinite-canvas minimap (tap or drag to jump anywhere on the board).
        if (document != null && visibleWorldBounds != null && onPanToWorld != null) {
            val mapHeader = context.sectionHeading(R.string.view_minimap, semibold, ink)
            body.addView(mapHeader, LinearLayout.LayoutParams(-1, -2))
            val minimap = CanvasMinimapView(
                context = context,
                document = document,
                pageFrames = pageFrames,
                bookmarks = bookmarks,
                visibleWorldBounds = visibleWorldBounds,
                emptyLabel = context.getString(R.string.view_minimap_empty),
                onNavigate = onPanToWorld,
            )
            body.addView(minimap, LinearLayout.LayoutParams(-1, context.dp(112)).apply {
                topMargin = context.dp(6)
                bottomMargin = context.dp(10)
            })
        }

        // 1. View actions row: equal-width Reset 100% and Fit all pills.
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val resetButton = context.pillButton(
            label = context.getText(R.string.view_reset_zoom),
            typeface = semibold,
            ink = ink,
        ).apply {
            contentDescription = context.getString(R.string.view_reset_zoom_current, zoomPercent)
            setOnClickListener {
                dismiss()
                onResetZoom()
            }
        }
        val fitAllButton = context.pillButton(
            label = context.getText(R.string.view_fit_all),
            typeface = semibold,
            ink = ink,
        ).apply {
            contentDescription = context.getText(R.string.overview)
            setOnClickListener {
                dismiss()
                onFitAll()
            }
        }
        val actionHeight = context.dp(40)
        actionsRow.addView(resetButton, LinearLayout.LayoutParams(0, actionHeight, 1f))
        actionsRow.addView(fitAllButton, LinearLayout.LayoutParams(0, actionHeight, 1f).apply {
            marginStart = context.dp(8)
        })
        body.addView(actionsRow, LinearLayout.LayoutParams(-1, -2))

        // 2. Canvas behavior checkboxes.
        val checkboxHeight = context.dp(40)
        body.addView(context.viewCheckBox(
            label = R.string.view_lock_rotation,
            checked = rotationLocked,
            typeface = regular,
            ink = ink,
            minHeightPx = checkboxHeight,
            onChange = onToggleRotationLock,
        ), LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })
        body.addView(context.viewCheckBox(
            label = R.string.view_angle_snap,
            checked = angleSnap,
            typeface = regular,
            ink = ink,
            minHeightPx = checkboxHeight,
            onChange = onToggleAngleSnap,
        ), LinearLayout.LayoutParams(-1, -2))
        if (onToggleGridSnap != null) {
            body.addView(context.viewCheckBox(
                label = R.string.view_grid_snap,
                checked = gridSnap,
                typeface = regular,
                ink = ink,
                minHeightPx = checkboxHeight,
                onChange = onToggleGridSnap,
            ), LinearLayout.LayoutParams(-1, -2))
        }
        if (onToggleRuler != null) {
            body.addView(context.viewCheckBox(
                label = R.string.view_ruler,
                checked = rulerVisible,
                typeface = regular,
                ink = ink,
                minHeightPx = checkboxHeight,
                onChange = { checked ->
                    onToggleRuler(checked)
                    dismiss()
                },
            ), LinearLayout.LayoutParams(-1, -2))
        }
        if (onSelectSymmetry != null) {
            body.addView(context.sectionHeading(R.string.view_symmetry, semibold, ink),
                LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })
            val symRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            val modes = listOf(
                SymmetryGuide.Mode.OFF to R.string.symmetry_off,
                SymmetryGuide.Mode.VERTICAL to R.string.symmetry_vertical,
                SymmetryGuide.Mode.HORIZONTAL to R.string.symmetry_horizontal,
            )
            modes.forEachIndexed { idx, (mode, labelRes) ->
                val pill = context.pillButton(context.getText(labelRes), regular, ink).apply {
                    val active = mode == symmetryMode
                    isSelected = active
                    isActivated = active
                    setOnClickListener {
                        onSelectSymmetry(mode)
                        dismiss()
                    }
                }
                symRow.addView(pill, LinearLayout.LayoutParams(0, context.dp(36), 1f).apply {
                    if (idx < modes.lastIndex) marginEnd = context.dp(6)
                })
            }
            body.addView(symRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })
        }

        // 3. Hairline divider.
        body.addView(context.hairline(dividerColor), dividerParams(context))

        // 4. Paper grid section — shared 5-tile visual icon picker.
        body.addView(context.sectionHeading(R.string.paper_grid, semibold, ink), LinearLayout.LayoutParams(-1, -2))
        body.addView(
            PaperTemplatePicker.buildTileRow(context, currentGrid, compact = true, onSelect = onSelectGrid),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) },
        )

        // 5. Hairline divider.
        body.addView(context.hairline(dividerColor), dividerParams(context))

        // 6. Saved views section.
        val savedHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        savedHeader.addView(
            context.sectionHeading(R.string.saved_views, semibold, ink),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        val saveButton = context.pillButton(
            label = context.getText(R.string.view_save_bookmark),
            typeface = semibold,
            ink = if (canAddBookmark) ink else muted,
        ).apply {
            isEnabled = canAddBookmark
            contentDescription = context.getText(
                if (canAddBookmark) R.string.save_current_view else R.string.saved_view_limit,
            )
            tooltipText = contentDescription
            setPadding(context.dp(12), 0, context.dp(12), 0)
            setOnClickListener {
                dismiss()
                onSaveBookmark()
            }
        }
        savedHeader.addView(saveButton, LinearLayout.LayoutParams(-2, context.dp(34)))
        body.addView(savedHeader, LinearLayout.LayoutParams(-1, -2))

        val panel = ScrollView(context).apply {
            isClickable = true // Space inside the panel is not an outside tap.
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundResource(R.drawable.eink_dialog_background)
            addView(body)
        }

        val bookmarkList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        fun emptyStateView() = TextView(context).apply {
            setText(R.string.view_no_saved_views)
            textSize = 13f
            typeface = regular
            setTextColor(muted)
            setPadding(context.dp(2), context.dp(6), context.dp(2), context.dp(2))
        }
        var remainingBookmarks = bookmarks.size
        if (bookmarks.isEmpty()) {
            bookmarkList.addView(emptyStateView(), LinearLayout.LayoutParams(-1, -2))
        } else {
            val rowHeight = context.dp(40)
            for (bookmark in bookmarks) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = rowHeight
                }
                val jumpButton = Button(context).apply {
                    text = bookmark.name
                    textSize = 14f
                    typeface = regular
                    isAllCaps = false
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    minWidth = 0
                    minHeight = rowHeight
                    stateListAnimator = null
                    elevation = 0f
                    setTextColor(ink)
                    setBackgroundResource(R.drawable.editor_action_background)
                    setPadding(context.dp(8), 0, context.dp(8), 0)
                    setOnClickListener {
                        dismiss()
                        onJumpBookmark(bookmark)
                    }
                }
                val deleteButton = ImageButton(context).apply {
                    setImageResource(R.drawable.ic_close)
                    imageTintList = ColorStateList.valueOf(ink)
                    setBackgroundResource(R.drawable.editor_action_background)
                    scaleType = ImageView.ScaleType.CENTER_INSIDE
                    val iconPad = context.dp(10)
                    setPadding(iconPad, iconPad, iconPad, iconPad)
                    stateListAnimator = null
                    elevation = 0f
                    contentDescription = context.getString(R.string.view_delete_bookmark, bookmark.name)
                    tooltipText = contentDescription
                    setOnClickListener {
                        onDeleteBookmark(bookmark)
                        val hadFocus = hasFocus()
                        bookmarkList.removeView(row)
                        remainingBookmarks = (remainingBookmarks - 1).coerceAtLeast(0)
                        if (!saveButton.isEnabled) {
                            saveButton.isEnabled = true
                            saveButton.setTextColor(ink)
                            saveButton.contentDescription = context.getText(R.string.save_current_view)
                            saveButton.tooltipText = saveButton.contentDescription
                        }
                        if (remainingBookmarks == 0) {
                            bookmarkList.addView(emptyStateView(), LinearLayout.LayoutParams(-1, -2))
                        }
                        panel.measure(
                            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST),
                        )
                        (panel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                            lp.height = panel.measuredHeight
                            panel.requestLayout()
                        }
                        if (hadFocus) saveButton.requestFocus()
                    }
                }
                row.addView(jumpButton, LinearLayout.LayoutParams(0, rowHeight, 1f))
                row.addView(deleteButton, LinearLayout.LayoutParams(rowHeight, rowHeight))
                bookmarkList.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
        }
        body.addView(bookmarkList, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })

        panel.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST),
        )
        val panelHeight = panel.measuredHeight
        val preferredLeft = if (from.layoutDirection == View.LAYOUT_DIRECTION_RTL) anchorLeft else anchorRight - width
        val left = preferredLeft.coerceIn(edge, (content.width - width - edge).coerceAtLeast(edge))

        val shield = FrameLayout(context).apply {
            isMotionEventSplittingEnabled = false
            setOnClickListener { dismiss() }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            accessibilityPaneTitle = context.getString(R.string.view_popover_title_zoom, zoomPercent)
            addView(panel, FrameLayout.LayoutParams(width, panelHeight, Gravity.TOP or Gravity.LEFT).apply {
                leftMargin = left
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
        resetButton.requestFocus()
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

    private fun dividerParams(context: Context) = LinearLayout.LayoutParams(-1, context.dp(1).coerceAtLeast(1)).apply {
        val margin = context.dp(8)
        topMargin = margin
        bottomMargin = margin
    }

    private fun Context.hairline(color: Int) = View(this).apply {
        setBackgroundColor(color)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun Context.sectionHeading(label: Int, typeface: Typeface, ink: Int) = TextView(this).apply {
        setText(label)
        textSize = 14f
        this.typeface = typeface
        includeFontPadding = false
        setTextColor(ink)
        setAccessibilityHeading(true)
    }

    private fun Context.pillButton(label: CharSequence, typeface: Typeface, ink: Int) = Button(this).apply {
        text = label
        textSize = 13f
        this.typeface = typeface
        isAllCaps = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        gravity = Gravity.CENTER
        minWidth = 0
        minHeight = 0
        stateListAnimator = null
        elevation = 0f
        setTextColor(ink)
        setBackgroundResource(R.drawable.editor_pill_background)
        setPadding(dp(10), 0, dp(10), 0)
    }

    private fun Context.viewCheckBox(
        label: Int,
        checked: Boolean,
        typeface: Typeface,
        ink: Int,
        minHeightPx: Int,
        onChange: (Boolean) -> Unit,
    ) = CheckBox(this).apply {
        setText(label)
        textSize = 14f
        this.typeface = typeface
        setTextColor(ink)
        buttonTintList = ColorStateList.valueOf(ink)
        isChecked = checked
        minHeight = minHeightPx
        setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
    }
}

/** Interactive miniature overview of the infinite canvas; tap or drag to jump viewport center. */
private class CanvasMinimapView(
    context: Context,
    private val document: StrokeDocument,
    private val pageFrames: List<PageFrame>,
    private val bookmarks: List<ViewBookmark>,
    private val visibleWorldBounds: () -> InkBounds?,
    private val emptyLabel: String,
    private val onNavigate: (Double, Double) -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val pad = 8f * density
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(64, 64, 64)
        strokeWidth = 1.2f * density
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(4f * density, 3f * density), 0f)
    }
    private val frameLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(64, 64, 64)
        textSize = 9f * density
        isFakeBoldText = true
    }
    private val pinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(23, 23, 23)
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.4f * density
    }
    private val boxFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(26, 23, 23, 23)
    }
    private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(23, 23, 23)
        strokeWidth = 1.6f * density
    }
    private val itemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.rgb(110, 110, 110)
        strokeWidth = 1f * density
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.editor_disabled)
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
    }
    private val path = Path()

    // Cached transform from the most recent draw so touch-to-world mapping is exact.
    private var mapWorldLeft = 0.0
    private var mapWorldTop = 0.0
    private var mapScale = 1.0
    private var mapOffsetX = 0f
    private var mapOffsetY = 0f
    private var hasTransform = false

    init {
        isClickable = true
        isFocusable = true
        contentDescription = context.getText(R.string.view_minimap)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 8f * density
            setColor(context.getColor(R.color.editor_surface_subtle))
            setStroke((1f * density).roundToInt().coerceAtLeast(1), context.getColor(R.color.editor_divider))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!hasTransform) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val wx = mapWorldLeft + (event.x - mapOffsetX) / mapScale
                val wy = mapWorldTop + (event.y - mapOffsetY) / mapScale
                if (wx.isFinite() && wy.isFinite()) {
                    onNavigate(wx, wy)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= pad * 2f || h <= pad * 2f) return
        val scene = document.sceneBounds()
        val viewport = visibleWorldBounds()
        var combined = when {
            scene != null && viewport != null -> scene.union(viewport)
            scene != null -> scene
            viewport != null -> viewport
            else -> null
        }
        for (f in pageFrames) {
            val fb = InkBounds.of(f.left, f.top, f.right, f.bottom)
            combined = combined?.union(fb) ?: fb
        }
        if (combined == null) {
            hasTransform = false
            val fm = emptyPaint.fontMetrics
            canvas.drawText(emptyLabel, w * 0.5f, h * 0.5f - (fm.ascent + fm.descent) * 0.5f, emptyPaint)
            return
        }

        val worldW = (combined.right - combined.left).coerceAtLeast(1.0)
        val worldH = (combined.bottom - combined.top).coerceAtLeast(1.0)
        val marginW = worldW * 0.12
        val marginH = worldH * 0.12
        val left = combined.left - marginW
        val top = combined.top - marginH
        val spanW = worldW + marginW * 2.0
        val spanH = worldH + marginH * 2.0

        val innerW = (w - pad * 2f).toDouble()
        val innerH = (h - pad * 2f).toDouble()
        val scale = minOf(innerW / spanW, innerH / spanH)
        val offsetX = pad + ((innerW - spanW * scale) * 0.5).toFloat()
        val offsetY = pad + ((innerH - spanH * scale) * 0.5).toFloat()
        mapWorldLeft = left
        mapWorldTop = top
        mapScale = scale
        mapOffsetX = offsetX
        mapOffsetY = offsetY
        hasTransform = true

        fun toX(wx: Double) = offsetX + ((wx - left) * scale).toFloat()
        fun toY(wy: Double) = offsetY + ((wy - top) * scale).toFloat()

        if (scene == null && pageFrames.isEmpty()) {
            val fm = emptyPaint.fontMetrics
            canvas.drawText(emptyLabel, w * 0.5f, h * 0.5f - (fm.ascent + fm.descent) * 0.5f, emptyPaint)
        } else {
            // Render Page Frames subtly underneath ink so users can tap straight onto any page.
            pageFrames.forEachIndexed { idx, f ->
                val fl = toX(f.left)
                val ft = toY(f.top)
                val fr = toX(f.right)
                val fb = toY(f.bottom)
                canvas.drawRect(fl, ft, fr, fb, framePaint)
                canvas.drawText("${idx + 1}", fl + 3f * density, ft + 10f * density, frameLabelPaint)
            }
            if (scene != null) {
                val visibleLayers = document.layers.filter { it.visible }.mapTo(HashSet()) { it.id }
                // Render images & text boxes subtly first.
                for (img in document.images) {
                    if (img.layerId !in visibleLayers) continue
                    val b = img.bounds
                    canvas.drawRect(toX(b.left), toY(b.top), toX(b.right), toY(b.bottom), itemPaint)
                }
                for (txt in document.visibleTexts(scene.left, scene.top, scene.right, scene.bottom)) {
                    val b = txt.inkBounds
                    canvas.drawRect(toX(b.left), toY(b.top), toX(b.right), toY(b.bottom), itemPaint)
                }
                // Subsample strokes so even dense canvases draw in ~1-2ms.
                val strokes = document.visibleStrokesIn(scene.left, scene.top, scene.right, scene.bottom)
                for (stroke in strokes) {
                    val samples = stroke.samples
                    if (samples.isEmpty()) continue
                    val step = (samples.size / 18).coerceAtLeast(1)
                    strokePaint.color = (0xFF shl 24) or stroke.color.rgb
                    path.rewind()
                    var moved = false
                    var i = 0
                    while (i < samples.size) {
                        val s = samples[i]
                        val sx = toX(s.x)
                        val sy = toY(s.y)
                        if (!moved || (i > 0 && (i - 1) in stroke.breaks)) {
                            path.moveTo(sx, sy)
                            moved = true
                        } else {
                            path.lineTo(sx, sy)
                        }
                        i += step
                    }
                    val last = samples.last()
                    if (samples.size > 1 && (samples.size - 2) !in stroke.breaks) {
                        path.lineTo(toX(last.x), toY(last.y))
                    }
                    canvas.drawPath(path, strokePaint)
                }
            }
            // Render Saved View pins as crisp monochrome diamonds.
            val rPin = 3.5f * density
            for (bm in bookmarks) {
                val bx = toX(bm.center.x).coerceIn(pad, w - pad)
                val by = toY(bm.center.y).coerceIn(pad, h - pad)
                path.rewind()
                path.moveTo(bx, by - rPin)
                path.lineTo(bx + rPin, by)
                path.lineTo(bx, by + rPin)
                path.lineTo(bx - rPin, by)
                path.close()
                canvas.drawPath(path, pinPaint)
            }
        }

        if (viewport != null) {
            val vr = RectF(
                toX(viewport.left).coerceIn(2f, w - 2f),
                toY(viewport.top).coerceIn(2f, h - 2f),
                toX(viewport.right).coerceIn(2f, w - 2f),
                toY(viewport.bottom).coerceIn(2f, h - 2f),
            )
            val corner = 3f * density
            canvas.drawRoundRect(vr, corner, corner, boxFillPaint)
            canvas.drawRoundRect(vr, corner, corner, boxStrokePaint)
        }
    }
}
