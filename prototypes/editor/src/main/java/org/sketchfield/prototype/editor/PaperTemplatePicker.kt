package org.sketchfield.prototype.editor

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.sketchfield.core.canvas.PaperGrid

/** Shared 5-tile visual paper template picker used by Sketchbook modals and ViewPopover. */
internal object PaperTemplatePicker {
    fun iconRes(grid: PaperGrid): Int = when (grid) {
        PaperGrid.NONE -> R.drawable.ic_template_blank
        PaperGrid.DOTS -> R.drawable.ic_template_dot
        PaperGrid.SQUARE -> R.drawable.ic_template_square
        PaperGrid.LINED -> R.drawable.ic_template_lined
        PaperGrid.ISOMETRIC -> R.drawable.ic_template_isometric
    }

    fun labelRes(grid: PaperGrid, compact: Boolean = false): Int = when (grid) {
        PaperGrid.NONE -> if (compact) R.string.grid_none else R.string.sketchbook_template_blank
        PaperGrid.DOTS -> if (compact) R.string.view_grid_dots else R.string.sketchbook_template_dot
        PaperGrid.SQUARE -> if (compact) R.string.view_grid_square else R.string.sketchbook_template_square
        PaperGrid.LINED -> if (compact) R.string.view_grid_lined else R.string.sketchbook_template_lined
        PaperGrid.ISOMETRIC -> if (compact) R.string.view_grid_iso else R.string.sketchbook_template_isometric
    }

    fun descriptionRes(grid: PaperGrid, compact: Boolean = false): Int = when (grid) {
        PaperGrid.NONE -> if (compact) R.string.grid_none else R.string.sketchbook_template_blank_desc
        PaperGrid.DOTS -> R.string.grid_dots
        PaperGrid.SQUARE -> R.string.grid_square
        PaperGrid.LINED -> R.string.grid_lined
        PaperGrid.ISOMETRIC -> R.string.grid_isometric
    }

    fun buildTileRow(
        context: Context,
        initial: PaperGrid,
        compact: Boolean = false,
        onSelect: (PaperGrid) -> Unit,
    ): LinearLayout {
        val ink = context.getColor(R.color.editor_ink)
        val regular = EInkTheme.regular(context)
        val semibold = EInkTheme.semibold(context)
        val tileHeight = context.dp(if (compact) 54 else 60)
        val tileGap = context.dp(if (compact) 6 else 8)
        val iconSize = context.dp(if (compact) 18 else 20)
        val padH = context.dp(if (compact) 2 else 4)
        val padV = context.dp(if (compact) 6 else 8)
        val labelTopGap = context.dp(if (compact) 5 else 6)
        val labelSizeSp = if (compact) 11.5f else 12f
        val iconTint = ColorStateList.valueOf(ink)

        var selected = initial
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        val tiles = mutableListOf<Triple<PaperGrid, LinearLayout, TextView>>()
        fun updateSelection() {
            for ((grid, tile, labelView) in tiles) {
                val active = grid == selected
                tile.isActivated = active
                tile.isSelected = active
                labelView.typeface = if (active) semibold else regular
            }
        }

        PaperGrid.entries.forEachIndexed { index, grid ->
            val label = context.getText(labelRes(grid, compact))
            val desc = context.getText(descriptionRes(grid, compact))
            val icon = ImageView(context).apply {
                setImageResource(iconRes(grid))
                imageTintList = iconTint
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val labelView = TextView(context).apply {
                text = label
                textSize = labelSizeSp
                typeface = regular
                setTextColor(ink)
                maxLines = 1
                includeFontPadding = false
                gravity = Gravity.CENTER
            }
            val tile = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                contentDescription = desc
                tooltipText = desc
                isClickable = true
                isFocusable = true
                background = EInkTheme.selectableTileBackground(context)
                setPadding(padH, padV, padH, padV)
                addView(icon, LinearLayout.LayoutParams(iconSize, iconSize))
                addView(labelView, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = labelTopGap })
                setOnClickListener {
                    if (selected != grid) {
                        selected = grid
                        updateSelection()
                        onSelect(grid)
                    }
                }
            }
            tiles += Triple(grid, tile, labelView)
            row.addView(tile, LinearLayout.LayoutParams(0, tileHeight, 1f).apply {
                if (index > 0) marginStart = tileGap
            })
        }
        updateSelection()
        return row
    }
}
