package org.sketchfield.prototype.editor

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Crisp high-contrast monochrome dropdown menu tuned for E Ink screens.
 * Replaces stock Material PopupMenu with zero-animation bordered cards,
 * Geist typography, compact 48dp touch targets, subtle section labels,
 * right-aligned current-value hints, and inline submenu navigation.
 */
internal class EInkMenu private constructor(private val popup: PopupWindow) {

    fun dismiss() {
        if (popup.isShowing) popup.dismiss()
    }

    sealed class Entry {
        data class Item(
            val label: CharSequence,
            val enabled: Boolean,
            val checked: Boolean?,
            val detail: CharSequence?,
            val destructive: Boolean,
            val onClick: () -> Unit,
        ) : Entry()

        data class SubMenu(
            val label: CharSequence,
            val enabled: Boolean,
            val detail: CharSequence?,
            val entries: List<Entry>,
        ) : Entry()

        data class Section(val title: CharSequence) : Entry()

        data class Note(val label: CharSequence) : Entry()

        data object Divider : Entry()
    }

    class Builder(private val context: Context) {
        internal val entries = mutableListOf<Entry>()

        fun item(
            label: CharSequence,
            enabled: Boolean = true,
            checked: Boolean? = null,
            detail: CharSequence? = null,
            destructive: Boolean = false,
            onClick: () -> Unit,
        ) {
            entries += Entry.Item(label, enabled, checked, detail, destructive, onClick)
        }

        fun item(
            labelRes: Int,
            enabled: Boolean = true,
            checked: Boolean? = null,
            detail: CharSequence? = null,
            destructive: Boolean = false,
            onClick: () -> Unit,
        ) = item(context.getText(labelRes), enabled, checked, detail, destructive, onClick)

        fun subMenu(
            label: CharSequence,
            enabled: Boolean = true,
            detail: CharSequence? = null,
            build: Builder.() -> Unit,
        ) {
            val child = Builder(context).apply(build)
            entries += Entry.SubMenu(label, enabled, detail, child.entries.toList())
        }

        fun subMenu(
            labelRes: Int,
            enabled: Boolean = true,
            detail: CharSequence? = null,
            build: Builder.() -> Unit,
        ) = subMenu(context.getText(labelRes), enabled, detail, build)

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
            val geist = context.resources.getFont(R.font.geist)
            val regular = Typeface.create(geist, 400, false)
            val medium = Typeface.create(geist, 500, false)
            val semibold = Typeface.create(geist, 600, false)
            val bold = Typeface.create(geist, 700, false)
            val ink = context.getColor(R.color.editor_ink)
            val muted = context.getColor(R.color.editor_disabled)
            val subtleBg = context.getColor(R.color.editor_surface_subtle)
            val dividerColor = context.getColor(R.color.editor_divider)
            val edgeMargin = context.dp(12)
            val gap = context.dp(6)
            val minWidth = context.dp(232)
            val maxWidth = minOf(
                context.resources.displayMetrics.widthPixels - edgeMargin * 2,
                context.dp(308),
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
                val baseChrome = context.dp(6 * 2 + 14 * 2 + 12)
                var widest = minWidth
                if (heading != null) {
                    val w = labelPaint.measureText(heading.toString()).roundToInt() + baseChrome + context.dp(24)
                    widest = maxOf(widest, w)
                }
                for (entry in entries) {
                    val w = when (entry) {
                        is Entry.Item -> {
                            val labelW = labelPaint.measureText(entry.label.toString()).roundToInt()
                            val detailW = entry.detail?.let { detailPaint.measureText(it.toString()).roundToInt() + context.dp(12) } ?: 0
                            val checkW = if (entry.checked != null) context.dp(24) else 0
                            labelW + detailW + checkW + baseChrome
                        }
                        is Entry.SubMenu -> {
                            val labelW = labelPaint.measureText(entry.label.toString()).roundToInt()
                            val detailW = entry.detail?.let { detailPaint.measureText(it.toString()).roundToInt() + context.dp(10) } ?: 0
                            labelW + detailW + context.dp(20) + baseChrome
                        }
                        is Entry.Note -> labelPaint.measureText(entry.label.toString()).roundToInt() + baseChrome
                        is Entry.Section, is Entry.Divider -> 0
                    }
                    widest = maxOf(widest, w)
                }
                return widest.coerceIn(minOf(minWidth, maxW), maxW)
            }

            fun positionAndShow(isInitial: Boolean) {
                val (heading, entries) = stack.last()
                val displayFrame = Rect()
                anchor.getWindowVisibleDisplayFrame(displayFrame)
                val frameLeft = displayFrame.left
                val frameTop = displayFrame.top
                val frameRight = if (displayFrame.width() > 0) displayFrame.right else context.resources.displayMetrics.widthPixels
                val frameBottom = if (displayFrame.height() > 0) displayFrame.bottom else screenHeight
                val availWidth = (frameRight - frameLeft - edgeMargin * 2).coerceAtLeast(context.dp(180))
                val cappedMaxWidth = minOf(maxWidth, availWidth)
                val maxHeight = ((frameBottom - frameTop) * 0.72f).roundToInt()
                    .coerceAtLeast(context.dp(160))

                val w = measureIdealWidth(heading, entries, cappedMaxWidth)
                val widthSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
                val heightSpec = View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
                card.measure(widthSpec, heightSpec)
                val h = card.measuredHeight.coerceAtMost(maxHeight)

                val loc = IntArray(2)
                anchor.getLocationInWindow(loc)
                val anchorLeft = loc[0]
                val anchorTop = loc[1]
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
                    popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
                } else {
                    popup.update(x, y, w, h)
                }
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
                        setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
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
                        textSize = 18f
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
                                marginStart = context.dp(14)
                                marginEnd = context.dp(14)
                            })
                        }

                        is Entry.Section -> {
                            val sectionView = TextView(context).apply {
                                text = entry.title.toString().uppercase()
                                textSize = 11f
                                typeface = semibold
                                letterSpacing = 0.08f
                                setTextColor(muted)
                                includeFontPadding = false
                                setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(2))
                                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                            }
                            list.addView(sectionView, LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ))
                        }

                        is Entry.Note -> {
                            val noteView = TextView(context).apply {
                                text = entry.label
                                textSize = 12.5f
                                typeface = regular
                                setTextColor(muted)
                                includeFontPadding = false
                                setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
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
                                setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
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
                                setPadding(context.dp(14), context.dp(6), context.dp(14), context.dp(6))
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
