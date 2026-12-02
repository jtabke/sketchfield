package org.sketchfield.prototype.editor

import android.content.Context
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.sketchfield.prototype.checkpoint.EditorSession.Status
import kotlin.math.ceil

/** One action strip and one receipt. Reserve both the copy label and the longest receipt so
 * a save, reload or pen-mode change cannot move the controls or the writable sheet. */
internal class EditorToolbar(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val title by lazy { findViewById<TextView>(R.id.sheet_title) }
    private val receipt by lazy { findViewById<EditorReceipt>(R.id.status) }
    private val start by lazy { findViewById<LinearLayout>(R.id.toolbar_start) }
    private val actions by lazy { findViewById<LinearLayout>(R.id.toolbar_actions) }
    private val overview by lazy { findViewById<View>(R.id.overview) }
    private val more by lazy { findViewById<View>(R.id.more) }
    private val labels by lazy { Status.entries.associateWith { resources.getText(label(it)) } }
    private val titles by lazy {
        val modes = listOf(null) + resources.getTextArray(R.array.editor_pen_labels).toList()
        listOf(R.string.temporary_sketch, R.string.recovered_title).flatMap { sheet ->
            modes.map { mode -> titleText(sheet, mode) }
        }
    }
    private var identity = R.string.temporary_sketch
    private var penLabel: CharSequence? = null
    private var lastWidthSpec = -1

    var onRetry: () -> Unit = {}

    override fun onFinishInflate() {
        super.onFinishInflate()
        receipt.setOnClickListener { onRetry() }
        receipt.isClickable = false
        receipt.isFocusable = false
    }

    private fun label(state: Status) = when (state) {
        Status.INACTIVE -> R.string.inactive
        Status.OPENING -> R.string.opening
        Status.OPEN_FAILED -> R.string.open_failed
        Status.NEW -> R.string.new_sheet
        Status.UNSAVED -> R.string.unsaved
        Status.SAVE_FAILED -> R.string.save_failed
        Status.SAVED -> R.string.saved
    }

    private fun titleText(sheet: Int, mode: CharSequence?): CharSequence =
        if (mode == null) resources.getText(sheet)
        else resources.getString(R.string.editor_pen_title, resources.getText(sheet), mode)

    fun showRecoveredTitle() {
        identity = R.string.recovered_title
        updateTitle()
    }

    fun showPenLabel(label: Int?) {
        penLabel = label?.let(resources::getText)
        updateTitle()
    }

    private fun updateTitle() {
        val text = titleText(identity, penLabel)
        if (!TextUtils.equals(title.text, text)) title.text = text
    }

    fun display(state: Status) {
        val failed = state == Status.OPEN_FAILED || state == Status.SAVE_FAILED
        if (!failed && receipt.hasFocus()) (if (overview.isEnabled) overview else more).requestFocus()
        if (receipt.isClickable != failed) {
            receipt.isClickable = failed
            receipt.isFocusable = failed
            receipt.isActivated = failed
            receipt.gravity = (if (failed) Gravity.CENTER_HORIZONTAL else Gravity.END) or Gravity.CENTER_VERTICAL
        }
        val text = labels.getValue(state)
        if (!TextUtils.equals(receipt.text, text)) receipt.text = text
    }

    private fun TextView.preferredWidth(texts: Collection<CharSequence>): Int {
        val width = texts.maxOf { ceil(Layout.getDesiredWidth(it, paint)).toInt() }
        return maxOf(minWidth, width + compoundPaddingLeft + compoundPaddingRight)
    }

    private fun TextView.reserve(width: Int, texts: Collection<CharSequence>) {
        val textWidth = maxOf(1, width - compoundPaddingLeft - compoundPaddingRight)
        val height = texts.maxOf { text ->
            StaticLayout.Builder.obtain(text, 0, text.length, paint, textWidth)
                .setTextDirection(TextDirectionHeuristics.LOCALE)
                .setIncludePad(includeFontPadding)
                .setUseLineSpacingFromFallbacks(isFallbackLineSpacing)
                .setBreakStrategy(breakStrategy)
                .setHyphenationFrequency(hyphenationFrequency)
                .build().height
        }
        layoutParams.width = width
        layoutParams.height = maxOf(minHeight, height + compoundPaddingTop + compoundPaddingBottom)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (lastWidthSpec != widthMeasureSpec) {
            lastWidthSpec = widthMeasureSpec
            val actionWidth = (0 until actions.childCount).sumOf { actions.getChildAt(it).layoutParams.width }
            val titleWidth = title.preferredWidth(titles)
            val receiptWidth = receipt.preferredWidth(labels.values)
            val available = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                actionWidth + titleWidth + receiptWidth
            } else MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight

            // Give the receipt the space for failure and Retry first. At large type the identity
            // can wrap above the same three targets, not into a second row of controls.
            val beside = actionWidth + titleWidth + receiptWidth <= available
            start.orientation = if (beside) HORIZONTAL else VERTICAL
            val left = if (beside) titleWidth else maxOf(actionWidth, available - receiptWidth)
            title.reserve(left, titles)
            val rest = available - left - (if (beside) actionWidth else 0)
            receipt.reserve(minOf(receiptWidth, maxOf(receipt.minWidth, rest)), labels.values)
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** A single polite status node; only the outlined failure receipt is a button. */
internal class EditorReceipt(context: Context, attrs: AttributeSet) : TextView(context, attrs) {
    override fun getAccessibilityClassName(): CharSequence =
        if (isClickable) Button::class.java.name else super.getAccessibilityClassName()
}
