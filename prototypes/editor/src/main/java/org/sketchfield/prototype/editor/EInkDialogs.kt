package org.sketchfield.prototype.editor

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/** Unified high-contrast monochrome dialogs tuned for E Ink screens. */
internal object EInkDialogs {
    /** Style an EditText with Sketchfield's crisp rounded E Ink input frame. */
    fun styleInput(context: Context, input: EditText, multiline: Boolean = false): EditText = input.apply {
        val geist = context.resources.getFont(R.font.geist)
        typeface = Typeface.create(geist, 400, false)
        textSize = 15.5f
        setTextColor(context.getColor(R.color.editor_ink))
        setHintTextColor(context.getColor(R.color.editor_disabled))
        setBackgroundResource(R.drawable.eink_input_background)
        val padH = context.dp(14)
        val padV = context.dp(if (multiline) 12 else 11)
        setPadding(padH, padV, padH, padV)
        minHeight = context.dp(46)
    }

    fun show(
        context: Context,
        title: CharSequence,
        message: CharSequence? = null,
        contentView: View? = null,
        positiveText: CharSequence? = null,
        onPositive: (() -> Unit)? = null,
        dismissOnPositive: Boolean = true,
        negativeText: CharSequence? = null,
        onNegative: (() -> Unit)? = null,
        neutralText: CharSequence? = null,
        onNeutral: (() -> Unit)? = null,
        cancelable: Boolean = true,
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(cancelable)
        dialog.setCanceledOnTouchOutside(cancelable)

        val geist = context.resources.getFont(R.font.geist)
        val regular = Typeface.create(geist, 400, false)
        val semibold = Typeface.create(geist, 600, false)
        val bold = Typeface.create(geist, 700, false)
        val ink = context.getColor(R.color.editor_ink)
        val paper = context.getColor(R.color.editor_paper)
        val muted = context.getColor(R.color.editor_disabled)

        val screenWidth = context.resources.displayMetrics.widthPixels
        val cardWidth = minOf(screenWidth - context.dp(48), context.dp(488))
            .coerceAtLeast(minOf(screenWidth, context.dp(240)))
        val padH = context.dp(24)
        val padV = context.dp(22)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.eink_dialog_background)
            setPadding(padH, padV, padH, padV)
        }

        val titleView = TextView(context).apply {
            text = title
            textSize = 19f
            typeface = semibold
            setTextColor(ink)
            includeFontPadding = false
        }
        card.addView(
            titleView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        if (!message.isNullOrEmpty()) {
            val messageView = TextView(context).apply {
                text = message
                textSize = 13.5f
                typeface = regular
                setTextColor(muted)
                setLineSpacing(0f, 1.25f)
                includeFontPadding = false
            }
            card.addView(
                messageView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = context.dp(5)
                },
            )
        }

        if (contentView != null) {
            val contentContainer = FrameLayout(context)
            val childParams = contentView.layoutParams ?: FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            contentContainer.addView(contentView, childParams)
            card.addView(
                contentContainer,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = context.dp(18)
                },
            )
        }

        val hasButtons = neutralText != null || negativeText != null || positiveText != null
        if (hasButtons) {
            val buttonBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            if (neutralText != null) {
                val neutralButton = context.pillButton(
                    label = neutralText,
                    backgroundRes = R.drawable.editor_pill_background,
                    textColor = ink,
                    typeface = semibold,
                ).apply {
                    setOnClickListener {
                        onNeutral?.invoke()
                        if (dialog.isShowing) dialog.dismiss()
                    }
                }
                buttonBar.addView(
                    neutralButton,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }

            val spacer = View(context)
            buttonBar.addView(spacer, LinearLayout.LayoutParams(0, 0, 1f))

            if (negativeText != null) {
                val negativeButton = context.pillButton(
                    label = negativeText,
                    backgroundRes = R.drawable.editor_pill_background,
                    textColor = ink,
                    typeface = semibold,
                ).apply {
                    setOnClickListener {
                        onNegative?.invoke()
                        if (dialog.isShowing) dialog.dismiss()
                    }
                }
                buttonBar.addView(
                    negativeButton,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        if (neutralText != null) marginStart = context.dp(8)
                    },
                )
            }

            if (positiveText != null) {
                val positiveButton = context.pillButton(
                    label = positiveText,
                    backgroundRes = R.drawable.eink_pill_primary,
                    textColor = paper,
                    typeface = bold,
                ).apply {
                    setOnClickListener {
                        onPositive?.invoke()
                        if (dismissOnPositive && dialog.isShowing) dialog.dismiss()
                    }
                }
                buttonBar.addView(
                    positiveButton,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        if (negativeText != null || neutralText != null) marginStart = context.dp(10)
                    },
                )
            }

            card.addView(
                buttonBar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = context.dp(24)
                },
            )
        }

        dialog.setContentView(
            card,
            ViewGroup.LayoutParams(cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        @Suppress("DEPRECATION") // Keep modal clear of soft keyboard across API 29-32.
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.18f)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.show()
        dialog.window?.setLayout(cardWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
        return dialog
    }

    fun showChoices(
        context: Context,
        title: CharSequence,
        items: List<CharSequence>,
        onSelected: (index: Int) -> Unit,
    ): Dialog {
        val geist = context.resources.getFont(R.font.geist)
        val regular = Typeface.create(geist, 400, false)
        val ink = context.getColor(R.color.editor_ink)
        val dividerColor = context.getColor(R.color.editor_divider)
        val dividerHeight = context.dp(1).coerceAtLeast(1)
        val rowHeight = context.dp(48)
        val horizontalPad = context.dp(8)
        val verticalPad = context.dp(10)

        var dialog: Dialog? = null
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        items.forEachIndexed { index, item ->
            if (index > 0) {
                val hairline = View(context).apply {
                    setBackgroundColor(dividerColor)
                }
                list.addView(
                    hairline,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dividerHeight,
                    ),
                )
            }
            val row = TextView(context).apply {
                text = item
                textSize = 15f
                typeface = regular
                setTextColor(ink)
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                minHeight = rowHeight
                minimumHeight = rowHeight
                setPadding(horizontalPad, verticalPad, horizontalPad, verticalPad)
                background = context.choiceRowBackground()
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    onSelected(index)
                    dialog?.takeIf(Dialog::isShowing)?.dismiss()
                }
            }
            list.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.55f).roundToInt()
        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val mode = MeasureSpec.getMode(heightMeasureSpec)
                val size = MeasureSpec.getSize(heightMeasureSpec)
                val limit = if (mode == MeasureSpec.UNSPECIFIED) maxListHeight else minOf(size, maxListHeight)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
            }
        }.apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(
                list,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        dialog = show(
            context = context,
            title = title,
            contentView = scroll,
            negativeText = context.getString(android.R.string.cancel),
        )
        return dialog
    }

    private fun Context.pillButton(
        label: CharSequence,
        backgroundRes: Int,
        textColor: Int,
        typeface: Typeface,
    ): Button = Button(this, null, 0).apply {
        text = label
        textSize = 14f
        this.typeface = typeface
        setTextColor(textColor)
        isAllCaps = false
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        stateListAnimator = null
        elevation = 0f
        val minH = dp(48)
        val minW = dp(72)
        minHeight = minH
        minimumHeight = minH
        minWidth = minW
        minimumWidth = minW
        setPadding(dp(20), dp(10), dp(20), dp(10))
        setBackgroundResource(backgroundRes)
    }

    private fun Context.choiceRowBackground(): StateListDrawable {
        val pressed = getColor(R.color.editor_pressed)
        val focused = getColor(R.color.editor_surface_subtle)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), ColorDrawable(pressed))
            addState(intArrayOf(android.R.attr.state_focused), ColorDrawable(focused))
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
    }
}
