package org.sketchfield.prototype.editor

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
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
import org.sketchfield.core.canvas.PaperGrid
import org.sketchfield.core.canvas.ViewBookmark
import kotlin.math.roundToInt

/** Canvas view controls anchored to the top zoom badge, with a shield against accidental marks. */
internal class ViewPopover(private val content: FrameLayout, private val visible: (Boolean) -> Unit) {
    private var overlay: FrameLayout? = null
    private var anchor: View? = null
    private val background get() = content.getChildAt(0)
    private var previousAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var previousFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS

    fun show(
        from: View,
        zoomPercent: Int,
        rotationLocked: Boolean,
        angleSnap: Boolean,
        currentGrid: PaperGrid,
        bookmarks: List<ViewBookmark>,
        canAddBookmark: Boolean,
        onResetZoom: () -> Unit,
        onFitAll: () -> Unit,
        onToggleRotationLock: (Boolean) -> Unit,
        onToggleAngleSnap: (Boolean) -> Unit,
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

        val geist = context.resources.getFont(R.font.geist)
        val regular = Typeface.create(geist, 400, false)
        val semibold = Typeface.create(geist, 600, false)
        val ink = context.getColor(R.color.editor_ink)
        val muted = context.getColor(R.color.editor_disabled)
        val dividerColor = context.getColor(R.color.editor_divider)
        val pad = context.dp(12)
        val innerWidth = width - 2 * pad

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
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

        // 3. Hairline divider.
        body.addView(context.hairline(dividerColor), dividerParams(context))

        // 4. Paper grid section.
        body.addView(context.sectionHeading(R.string.paper_grid, semibold, ink), LinearLayout.LayoutParams(-1, -2))
        var selectedGrid = currentGrid
        val gridChoices = listOf(
            Triple(PaperGrid.NONE, R.string.grid_none, R.string.grid_none),
            Triple(PaperGrid.DOTS, R.string.view_grid_dots, R.string.grid_dots),
            Triple(PaperGrid.SQUARE, R.string.view_grid_square, R.string.grid_square),
            Triple(PaperGrid.LINED, R.string.view_grid_lined, R.string.grid_lined),
            Triple(PaperGrid.ISOMETRIC, R.string.view_grid_iso, R.string.grid_isometric),
        )
        val pillHeight = context.dp(38)
        val pillGap = context.dp(6)
        val gridButtons = mutableListOf<Pair<PaperGrid, Button>>()
        fun updateGridSelection() {
            for ((grid, button) in gridButtons) {
                val active = grid == selectedGrid
                button.isActivated = active
                button.isSelected = active
                button.typeface = if (active) semibold else regular
            }
        }
        for ((grid, shortLabel, fullLabel) in gridChoices) {
            val button = Button(context).apply {
                text = context.getText(shortLabel)
                contentDescription = context.getText(fullLabel)
                tooltipText = contentDescription
                textSize = 13f
                isAllCaps = false
                maxLines = 1
                includeFontPadding = false
                gravity = Gravity.CENTER
                minWidth = 0
                minHeight = 0
                stateListAnimator = null
                elevation = 0f
                setTextColor(ink)
                background = context.gridPillBackground()
                setPadding(context.dp(8), 0, context.dp(8), 0)
                setOnClickListener {
                    if (selectedGrid != grid) {
                        selectedGrid = grid
                        updateGridSelection()
                        onSelectGrid(grid)
                    }
                }
            }
            gridButtons += grid to button
        }
        updateGridSelection()

        val unspecWidth = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val exactHeight = View.MeasureSpec.makeMeasureSpec(pillHeight, View.MeasureSpec.EXACTLY)
        var maxPillWidth = 0
        for ((_, button) in gridButtons) {
            button.measure(unspecWidth, exactHeight)
            if (button.measuredWidth > maxPillWidth) maxPillWidth = button.measuredWidth
        }
        val gridContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val fitsEqualSingleRow = maxPillWidth * gridButtons.size + pillGap * (gridButtons.size - 1) <= innerWidth
        if (fitsEqualSingleRow) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            gridButtons.forEachIndexed { index, (_, button) ->
                row.addView(button, LinearLayout.LayoutParams(0, pillHeight, 1f).apply {
                    if (index > 0) marginStart = pillGap
                })
            }
            gridContainer.addView(row, LinearLayout.LayoutParams(-1, -2))
        } else {
            var currentRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            var currentRowWidth = 0
            gridContainer.addView(currentRow, LinearLayout.LayoutParams(-1, -2))
            for ((_, button) in gridButtons) {
                val pillWidth = button.measuredWidth
                val needed = if (currentRow.childCount == 0) pillWidth else pillGap + pillWidth
                if (currentRow.childCount > 0 && currentRowWidth + needed > innerWidth) {
                    currentRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    currentRowWidth = 0
                    gridContainer.addView(currentRow, LinearLayout.LayoutParams(-1, -2).apply {
                        topMargin = pillGap
                    })
                }
                val startMargin = if (currentRow.childCount == 0) 0 else pillGap
                currentRow.addView(button, LinearLayout.LayoutParams(-2, pillHeight).apply {
                    marginStart = startMargin
                })
                currentRowWidth += startMargin + pillWidth
            }
        }
        body.addView(gridContainer, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })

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
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                setStroke(context.dp(1), ink)
                cornerRadius = context.dp(8).toFloat()
            }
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

    private fun Context.gridPillBackground(): StateListDrawable {
        val radius = dp(14).toFloat()
        val ink = getColor(R.color.editor_ink)
        val paper = getColor(R.color.editor_paper)
        val divider = getColor(R.color.editor_divider)
        val pressed = getColor(R.color.editor_pressed)
        val activeFill = getColor(R.color.editor_active_fill)
        val stroke1 = dp(1).coerceAtLeast(1)
        val stroke15 = (resources.displayMetrics.density * 1.5f).roundToInt().coerceAtLeast(1)
        val stroke2 = dp(2).coerceAtLeast(1)

        fun shape(fill: Int, strokeWidth: Int, strokeColor: Int) = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            setStroke(strokeWidth, strokeColor)
            cornerRadius = radius
        }

        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), shape(pressed, stroke15, ink))
            addState(intArrayOf(android.R.attr.state_focused, android.R.attr.state_activated), shape(activeFill, stroke2, ink))
            addState(intArrayOf(android.R.attr.state_focused), shape(paper, stroke2, ink))
            addState(intArrayOf(android.R.attr.state_activated), shape(activeFill, stroke15, ink))
            addState(intArrayOf(), shape(paper, stroke1, divider))
        }
    }
}
