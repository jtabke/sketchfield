package org.sketchfield.prototype.editor

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Crisp high-contrast monochrome dropdown menu tuned for E Ink screens.
 * Supports leading monochrome icons, shaded section bands, compact 2-up action
 * pill rows, live right-aligned value hints, checkmarks, and inline submenus.
 */
internal class EInkMenu private constructor(private val popup: PopupWindow) {

    fun dismiss() {
        if (popup.isShowing) popup.dismiss()
    }

    data class Tile(
        val label: CharSequence,
        val iconRes: Int? = null,
        val enabled: Boolean = true,
        val contentDescription: CharSequence? = null,
        val onClick: () -> Unit,
    )

    sealed class Entry {
        data class Item(
            val label: CharSequence,
            val iconRes: Int?,
            val enabled: Boolean,
            val checked: Boolean?,
            val detail: CharSequence?,
            val destructive: Boolean,
            val onClick: () -> Unit,
        ) : Entry()

        data class SubMenu(
            val label: CharSequence,
            val iconRes: Int?,
            val enabled: Boolean,
            val detail: CharSequence?,
            val entries: List<Entry>,
        ) : Entry()

        data class ActionRow(val tiles: List<Tile>) : Entry()

        data class Section(val title: CharSequence) : Entry()

        data class Note(val label: CharSequence) : Entry()

        data object Divider : Entry()
    }

    class ActionRowBuilder(private val context: Context) {
        internal val tiles = mutableListOf<Tile>()

        fun tile(
            label: CharSequence,
            iconRes: Int? = null,
            enabled: Boolean = true,
            contentDescription: CharSequence? = null,
            onClick: () -> Unit,
        ) {
            tiles += Tile(label, iconRes, enabled, contentDescription, onClick)
        }

        fun tile(
            labelRes: Int,
            iconRes: Int? = null,
            enabled: Boolean = true,
            contentDescriptionRes: Int? = null,
            onClick: () -> Unit,
        ) = tile(
            label = context.getText(labelRes),
            iconRes = iconRes,
            enabled = enabled,
            contentDescription = contentDescriptionRes?.let(context::getText),
            onClick = onClick,
        )
    }

    class Builder(private val context: Context) {
        internal val entries = mutableListOf<Entry>()

        fun item(
            label: CharSequence,
            iconRes: Int? = null,
            enabled: Boolean = true,
            checked: Boolean? = null,
            detail: CharSequence? = null,
            destructive: Boolean = false,
            onClick: () -> Unit,
        ) {
            entries += Entry.Item(label, iconRes, enabled, checked, detail, destructive, onClick)
        }

        fun item(
            labelRes: Int,
            iconRes: Int? = null,
            enabled: Boolean = true,
            checked: Boolean? = null,
            detail: CharSequence? = null,
            destructive: Boolean = false,
            onClick: () -> Unit,
        ) = item(context.getText(labelRes), iconRes, enabled, checked, detail, destructive, onClick)

        fun subMenu(
            label: CharSequence,
            iconRes: Int? = null,
            enabled: Boolean = true,
            detail: CharSequence? = null,
            build: Builder.() -> Unit,
        ) {
            val child = Builder(context).apply(build)
            entries += Entry.SubMenu(label, iconRes, enabled, detail, child.entries.toList())
        }

        fun subMenu(
            labelRes: Int,
            iconRes: Int? = null,
            enabled: Boolean = true,
            detail: CharSequence? = null,
            build: Builder.() -> Unit,
        ) = subMenu(context.getText(labelRes), iconRes, enabled, detail, build)

        fun actionRow(build: ActionRowBuilder.() -> Unit) {
            val row = ActionRowBuilder(context).apply(build)
            if (row.tiles.isNotEmpty()) entries += Entry.ActionRow(row.tiles.toList())
        }

        fun section(title: CharSequence) {
            entries += Entry.Section(title)
        }

        fun section(titleRes: Int) = section(context.getText(titleRes))

        fun divider() {
            if (entries.isNotEmpty() && entries.last() !== Entry.Divider) {
                entries += Entry.Divider
            }
        }

        fun note(label: CharSequence) {
            entries += Entry.Note(label)
        }

        fun note(labelRes: Int) = note(context.getText(labelRes))
    }

    companion object {
        fun show(
            context: Context,
            anchor: View,
            onDismiss: (() -> Unit)? = null,
            build: Builder.() -> Unit,
        ): EInkMenu {
            val rootEntries = Builder(context).apply(build).entries.toList()
            val regular = EInkTheme.regular(context)
            val medium = EInkTheme.medium(context)
            val semibold = EInkTheme.semibold(context)
            val bold = EInkTheme.bold(context)
            val ink = context.getColor(R.color.editor_ink)
            val muted = context.getColor(R.color.editor_disabled)
            val subtleBg = context.getColor(R.color.editor_surface_subtle)
            val dividerColor = context.getColor(R.color.editor_divider)
            val inkTint = ColorStateList.valueOf(ink)
            val mutedTint = ColorStateList.valueOf(muted)
            val edgeMargin = context.dp(12)
            val gap = context.dp(6)
            val minWidth = context.dp(236)
            val maxWidth = minOf(
                context.resources.displayMetrics.widthPixels - edgeMargin * 2,
                context.dp(320),
            ).coerceAtLeast(minWidth)
            val screenHeight = context.resources.displayMetrics.heightPixels

            val card = FrameLayout(context).apply {
                setBackgroundResource(R.drawable.eink_dialog_background)
                val pad = context.dp(6)
                setPadding(pad, pad, pad, pad)
            }

            val popup = PopupWindow(
                card,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                true,
            ).apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                isOutsideTouchable = true
                isClippingEnabled = true
                animationStyle = 0
                elevation = 0f
                if (onDismiss != null) setOnDismissListener(onDismiss)
            }

            val stack = ArrayDeque<Pair<CharSequence?, List<Entry>>>()
            stack.addLast(null to rootEntries)

            fun measureIdealWidth(heading: CharSequence?, entries: List<Entry>, maxW: Int): Int {
                val dm = context.resources.displayMetrics
                val labelPaint = TextPaint().apply {
                    textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14.5f, dm)
                    typeface = semibold
                }
                val detailPaint = TextPaint().apply {
                    textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12.5f, dm)
                    typeface = regular
                }
                val tilePaint = TextPaint().apply {
                    textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13.5f, dm)
                    typeface = medium
                }
                val baseChrome = context.dp(6 * 2 + 12 * 2 + 12)
                var widest = minWidth
                if (heading != null) {
                    val w = labelPaint.measureText(heading.toString()).roundToInt() + baseChrome + context.dp(24)
                    widest = maxOf(widest, w)
                }
                for (entry in entries) {
                    val w = when (entry) {
                        is Entry.Item -> {
                            val iconW = if (entry.iconRes != null) context.dp(28) else 0
                            val labelW = labelPaint.measureText(entry.label.toString()).roundToInt()
                            val detailW = entry.detail?.let { detailPaint.measureText(it.toString()).roundToInt() + context.dp(12) } ?: 0
                            val checkW = if (entry.checked != null) context.dp(24) else 0
                            iconW + labelW + detailW + checkW + baseChrome
                        }
                        is Entry.SubMenu -> {
                            val iconW = if (entry.iconRes != null) context.dp(28) else 0
                            val labelW = labelPaint.measureText(entry.label.toString()).roundToInt()
                            val detailW = entry.detail?.let { detailPaint.measureText(it.toString()).roundToInt() + context.dp(10) } ?: 0
                            iconW + labelW + detailW + context.dp(20) + baseChrome
                        }
                        is Entry.ActionRow -> {
                            val perTile = entry.tiles.maxOf { t ->
                                val iconW = if (t.iconRes != null) context.dp(24) else 0
                                iconW + tilePaint.measureText(t.label.toString()).roundToInt() + context.dp(20)
                            }
                            perTile * entry.tiles.size + context.dp(6) * (entry.tiles.size - 1) + context.dp(6 * 2 + 8 * 2)
                        }
                        is Entry.Note -> labelPaint.measureText(entry.label.toString()).roundToInt() + baseChrome
                        is Entry.Section, is Entry.Divider -> 0
                    }
                    widest = maxOf(widest, w)
                }
                return widest.coerceIn(minOf(minWidth, maxW), maxW)
            }

            fun resolveTokenView(ctx: Context, fallback: View): View {
                var current: Context? = ctx
                while (current is android.content.ContextWrapper) {
                    if (current is android.app.Activity) {
                        return current.window?.decorView ?: fallback
                    }
                    current = current.baseContext
                }
                return fallback
            }

            fun positionAndShow(isInitial: Boolean) {
                val (heading, entries) = stack.last()
                val tokenHost = resolveTokenView(context, anchor)
                val displayFrame = Rect()
                tokenHost.getWindowVisibleDisplayFrame(displayFrame)
                val hostLoc = IntArray(2)
                tokenHost.getLocationOnScreen(hostLoc)
                val frameLeft = displayFrame.left - hostLoc[0]
                val frameTop = displayFrame.top - hostLoc[1]
                val frameRight = (if (displayFrame.width() > 0) displayFrame.right else context.resources.displayMetrics.widthPixels) - hostLoc[0]
                val frameBottom = (if (displayFrame.height() > 0) displayFrame.bottom else screenHeight) - hostLoc[1]
                val availWidth = (frameRight - frameLeft - edgeMargin * 2).coerceAtLeast(context.dp(180))
                val cappedMaxWidth = minOf(maxWidth, availWidth)
                val maxHeight = ((frameBottom - frameTop) * 0.76f).roundToInt()
                    .coerceAtLeast(context.dp(160))

                val w = measureIdealWidth(heading, entries, cappedMaxWidth)
                val widthSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
                val heightSpec = View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
                card.measure(widthSpec, heightSpec)
                val h = card.measuredHeight.coerceAtMost(maxHeight)

                val loc = IntArray(2)
                anchor.getLocationOnScreen(loc)
                val anchorLeft = loc[0] - hostLoc[0]
                val anchorTop = loc[1] - hostLoc[1]
                val anchorRight = anchorLeft + anchor.width
                val anchorBottom = anchorTop + anchor.height

                val frameCenterX = (frameLeft + frameRight) / 2
                val preferRightAlign = (anchorLeft + anchorRight) / 2 >= frameCenterX
                val rawX = if (preferRightAlign) anchorRight - w else anchorLeft
                val x = rawX.coerceIn(frameLeft + edgeMargin, (frameRight - edgeMargin - w).coerceAtLeast(frameLeft + edgeMargin))

                val spaceBelow = frameBottom - edgeMargin - (anchorBottom + gap)
                val spaceAbove = (anchorTop - gap) - (frameTop + edgeMargin)
                val y = when {
                    spaceBelow >= h || spaceBelow >= spaceAbove ->
                        (anchorBottom + gap).coerceAtMost((frameBottom - edgeMargin - h).coerceAtLeast(frameTop + edgeMargin))
                    else ->
                        (anchorTop - gap - h).coerceAtLeast(frameTop + edgeMargin)
                }

                if (isInitial) {
                    popup.width = w
                    popup.height = h
                    popup.showAtLocation(tokenHost, Gravity.NO_GRAVITY, x, y)
                } else {
                    popup.update(x, y, w, h)
                }
            }

            fun makeIcon(iconRes: Int, enabled: Boolean, sizeDp: Int = 18): ImageView = ImageView(context).apply {
                setImageResource(iconRes)
                imageTintList = if (enabled) inkTint else mutedTint
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(context.dp(sizeDp), context.dp(sizeDp))
            }

            fun render(isInitial: Boolean) {
                val (heading, entries) = stack.last()
                val list = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }

                if (heading != null) {
                    val headerBg = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = context.dp(8).toFloat()
                        setColor(subtleBg)
                    }
                    val backRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = context.dp(48)
                        background = headerBg
                        setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            if (stack.size > 1) {
                                stack.removeLast()
                                render(isInitial = false)
                            }
                        }
                    }
                    val chevron = TextView(context).apply {
                        text = "\u2039"
                        textSize = 19f
                        typeface = bold
                        setTextColor(ink)
                        includeFontPadding = false
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    val title = TextView(context).apply {
                        text = heading
                        textSize = 14f
                        typeface = semibold
                        setTextColor(ink)
                        includeFontPadding = false
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    backRow.addView(chevron, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = context.dp(8) })
                    backRow.addView(title, LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f,
                    ))
                    list.addView(backRow, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = context.dp(4) })
                }

                val trimmed = entries.dropLastWhile { it === Entry.Divider }
                var seenSection = false
                for (entry in trimmed) {
                    when (entry) {
                        is Entry.Divider -> {
                            list.addView(View(context).apply {
                                setBackgroundColor(dividerColor)
                            }, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                context.dp(1).coerceAtLeast(1),
                            ).apply {
                                topMargin = context.dp(4)
                                bottomMargin = context.dp(4)
                                marginStart = context.dp(10)
                                marginEnd = context.dp(10)
                            })
                        }

                        is Entry.Section -> {
                            val bandBg = GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = context.dp(6).toFloat()
                                setColor(subtleBg)
                            }
                            val sectionView = TextView(context).apply {
                                text = entry.title.toString().uppercase()
                                textSize = 11f
                                typeface = bold
                                letterSpacing = 0.08f
                                setTextColor(ink)
                                includeFontPadding = false
                                background = bandBg
                                setPadding(context.dp(10), context.dp(5), context.dp(10), context.dp(5))
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            }
                            list.addView(sectionView, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                topMargin = if (seenSection) context.dp(6) else context.dp(2)
                                bottomMargin = context.dp(3)
                                marginStart = context.dp(4)
                                marginEnd = context.dp(4)
                            })
                            seenSection = true
                        }

                        is Entry.ActionRow -> {
                            val row = LinearLayout(context).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                isBaselineAligned = false
                            }
                            entry.tiles.forEachIndexed { idx, tile ->
                                val pill = LinearLayout(context).apply {
                                    orientation = LinearLayout.HORIZONTAL
                                    gravity = Gravity.CENTER
                                    minimumHeight = context.dp(48)
                                    isEnabled = tile.enabled
                                    setBackgroundResource(R.drawable.editor_pill_background)
                                    setPadding(context.dp(10), context.dp(6), context.dp(10), context.dp(6))
                                    alpha = if (tile.enabled) 1f else 0.45f
                                    if (tile.contentDescription != null) {
                                        contentDescription = tile.contentDescription
                                    }
                                    if (tile.enabled) {
                                        isClickable = true
                                        isFocusable = true
                                        setOnClickListener {
                                            popup.dismiss()
                                            tile.onClick()
                                        }
                                    }
                                }
                                if (tile.iconRes != null) {
                                    pill.addView(makeIcon(tile.iconRes, tile.enabled, sizeDp = 16),
                                        LinearLayout.LayoutParams(context.dp(16), context.dp(16)).apply {
                                            marginEnd = context.dp(6)
                                        })
                                }
                                val labelView = TextView(context).apply {
                                    text = tile.label
                                    textSize = 13.5f
                                    typeface = medium
                                    setTextColor(if (tile.enabled) ink else muted)
                                    includeFontPadding = false
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                    isEnabled = tile.enabled
                                }
                                pill.addView(labelView, LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                ))
                                row.addView(pill, LinearLayout.LayoutParams(
                                    0,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    1f,
                                ).apply {
                                    if (idx > 0) marginStart = context.dp(6)
                                })
                            }
                            list.addView(row, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                topMargin = context.dp(4)
                                bottomMargin = context.dp(4)
                                marginStart = context.dp(6)
                                marginEnd = context.dp(6)
                            })
                        }

                        is Entry.Note -> {
                            val noteView = TextView(context).apply {
                                text = entry.label
                                textSize = 12.5f
                                typeface = regular
                                setTextColor(muted)
                                includeFontPadding = false
                                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                                isEnabled = false
                            }
                            list.addView(noteView, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ))
                        }

                        is Entry.Item -> {
                            val row = LinearLayout(context).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                minimumHeight = context.dp(48)
                                isEnabled = entry.enabled
                                if (entry.enabled) {
                                    setBackgroundResource(R.drawable.editor_action_background)
                                    isClickable = true
                                    isFocusable = true
                                    setOnClickListener {
                                        popup.dismiss()
                                        entry.onClick()
                                    }
                                }
                                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                            }
                            if (entry.iconRes != null) {
                                row.addView(makeIcon(entry.iconRes, entry.enabled),
                                    LinearLayout.LayoutParams(context.dp(18), context.dp(18)).apply {
                                        marginEnd = context.dp(10)
                                    })
                            }
                            val labelView = TextView(context).apply {
                                text = entry.label
                                textSize = 14.5f
                                typeface = when {
                                    entry.checked == true -> semibold
                                    entry.destructive -> medium
                                    else -> regular
                                }
                                setTextColor(if (entry.enabled) ink else muted)
                                includeFontPadding = false
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                isEnabled = entry.enabled
                            }
                            row.addView(labelView, LinearLayout.LayoutParams(
                                0,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                1f,
                            ))
                            if (!entry.detail.isNullOrEmpty()) {
                                val detailView = TextView(context).apply {
                                    text = entry.detail
                                    textSize = 12.5f
                                    typeface = regular
                                    setTextColor(muted)
                                    includeFontPadding = false
                                    maxLines = 1
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                }
                                row.addView(detailView, LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                ).apply { marginStart = context.dp(10) })
                            }
                            if (entry.checked == true) {
                                val check = TextView(context).apply {
                                    text = "\u2713"
                                    textSize = 15f
                                    typeface = bold
                                    setTextColor(if (entry.enabled) ink else muted)
                                    includeFontPadding = false
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                }
                                row.addView(check, LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                ).apply { marginStart = context.dp(10) })
                            }
                            list.addView(row, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ))
                        }

                        is Entry.SubMenu -> {
                            val row = LinearLayout(context).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                minimumHeight = context.dp(48)
                                isEnabled = entry.enabled
                                if (entry.enabled) {
                                    setBackgroundResource(R.drawable.editor_action_background)
                                    isClickable = true
                                    isFocusable = true
                                    setOnClickListener {
                                        stack.addLast(entry.label to entry.entries)
                                        render(isInitial = false)
                                    }
                                }
                                setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
                            }
                            if (entry.iconRes != null) {
                                row.addView(makeIcon(entry.iconRes, entry.enabled),
                                    LinearLayout.LayoutParams(context.dp(18), context.dp(18)).apply {
                                        marginEnd = context.dp(10)
                                    })
                            }
                            val labelView = TextView(context).apply {
                                text = entry.label
                                textSize = 14.5f
                                typeface = regular
                                setTextColor(if (entry.enabled) ink else muted)
                                includeFontPadding = false
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                                isEnabled = entry.enabled
                            }
                            row.addView(labelView, LinearLayout.LayoutParams(
                                0,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                1f,
                            ))
                            if (!entry.detail.isNullOrEmpty()) {
                                val detailView = TextView(context).apply {
                                    text = entry.detail
                                    textSize = 12.5f
                                    typeface = regular
                                    setTextColor(muted)
                                    includeFontPadding = false
                                    maxLines = 1
                                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                                }
                                row.addView(detailView, LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                ).apply { marginStart = context.dp(10) })
                            }
                            val arrow = TextView(context).apply {
                                text = "\u203A"
                                textSize = 18f
                                typeface = regular
                                setTextColor(if (entry.enabled) muted else dividerColor)
                                includeFontPadding = false
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            }
                            row.addView(arrow, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { marginStart = context.dp(6) })
                            list.addView(row, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ))
                        }
                    }
                }

                val scroll = ScrollView(context).apply {
                    overScrollMode = View.OVER_SCROLL_NEVER
                    isVerticalScrollBarEnabled = false
                    addView(list, ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ))
                }
                card.removeAllViews()
                card.addView(scroll, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
                positionAndShow(isInitial)
            }

            render(isInitial = true)
            return EInkMenu(popup)
        }
    }
}
