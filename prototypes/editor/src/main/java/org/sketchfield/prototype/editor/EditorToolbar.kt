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
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import org.sketchfield.prototype.checkpoint.EditorSession.Status
import kotlin.math.ceil

/** One action strip and one receipt. Reserve the title variants and the longest receipt so
 * a save, reload or pen-mode change cannot move the controls or the writable sheet. */
internal class EditorToolbar(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val title by lazy { findViewById<TextView>(R.id.sheet_title) }
    private val receipt by lazy { findViewById<EditorReceipt>(R.id.status) }
    private val start by lazy { findViewById<LinearLayout>(R.id.toolbar_start) }
    private val actions by lazy { findViewById<LinearLayout>(R.id.toolbar_actions) }
    private val overview by lazy { findViewById<View>(R.id.overview) }
    private val more by lazy { findViewById<View>(R.id.more) }
    private val drawingTool by lazy { findViewById<ImageButton>(R.id.drawing_tool) }
    private val labels by lazy { Status.entries.associateWith { resources.getText(label(it)) } }
    private val compactLabels by lazy {
        labels + (Status.STROKE_LIMIT to resources.getText(R.string.stroke_limit_compact))
    }
    private val titles by lazy {
        val modes = listOf(null) + resources.getTextArray(R.array.editor_pen_labels).toList()
        listOf(R.string.temporary_sketch, R.string.recovered_title).flatMap { sheet ->
            modes.map { mode -> titleText(sheet, mode) }
        }
    }
    private data class NamedTitles(val pen: CharSequence, val eraser: CharSequence)

    private var identity = R.string.temporary_sketch
    private var namedTitles: NamedTitles? = null
    private var penLabel: CharSequence? = null
    private var state = Status.OPENING
    private var compactReceipt = true
    private val receiptLabels get() = if (compactReceipt) compactLabels else labels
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
        Status.STROKE_LIMIT -> R.string.stroke_limit
        Status.SAVED -> R.string.saved
    }

    private fun titleText(sheet: Int, mode: CharSequence?): CharSequence =
        if (mode == null) resources.getText(sheet)
        else resources.getString(R.string.editor_pen_title, resources.getText(sheet), mode)

    fun showRecoveredTitle() {
        identity = R.string.recovered_title
        updateTitle()
    }

    fun showNamedTitle(name: String, eraseWithNib: Boolean) {
        val testOnly = resources.getText(R.string.temporary_sketch)
        namedTitles = NamedTitles(
            resources.getString(R.string.sketchbook_editor_title, name, testOnly),
            resources.getString(R.string.sketchbook_editor_eraser_title, name, testOnly, resources.getText(R.string.sketchbook_eraser)),
        )
        lastWidthSpec = -1
        drawingTool.visibility = View.VISIBLE
        showNibTool(eraseWithNib, false)
    }

    fun showNibTool(eraser: Boolean, line: Boolean, partial: Boolean = false) {
        val variants = namedTitles ?: return
        setTitle(if (eraser) variants.eraser else variants.pen)
        val tool = when {
            partial -> R.string.sketchbook_partial_erase
            eraser -> R.string.sketchbook_eraser
            line -> R.string.sketchbook_line
            else -> R.string.sketchbook_pen
        }
        val label = resources.getString(R.string.editor_drawing_tool, resources.getText(tool))
        if (!TextUtils.equals(drawingTool.contentDescription, label)) {
            drawingTool.setImageResource(when {
                eraser || partial -> R.drawable.ic_eraser
                line -> R.drawable.ic_line
                else -> R.drawable.ic_pen
            })
            drawingTool.contentDescription = label
            drawingTool.tooltipText = label
        }
    }

    fun showPenLabel(label: Int?) {
        penLabel = label?.let(resources::getText)
        updateTitle()
    }

    private fun updateTitle() {
        if (namedTitles == null) setTitle(titleText(identity, penLabel))
    }

    private fun setTitle(text: CharSequence) {
        if (!TextUtils.equals(title.text, text)) title.text = text
    }

    fun display(state: Status) {
        this.state = state
        val limited = state == Status.STROKE_LIMIT
        val failed = state == Status.OPEN_FAILED || state == Status.SAVE_FAILED || limited
        if (!failed && receipt.hasFocus()) (if (overview.isEnabled) overview else more).requestFocus()
        if (receipt.isClickable != failed) {
            receipt.isClickable = failed
            receipt.isFocusable = failed
            receipt.isActivated = failed
            receipt.gravity = (if (failed) Gravity.CENTER_HORIZONTAL else Gravity.END) or Gravity.CENTER_VERTICAL
        }
        val name = if (limited) resources.getText(R.string.stroke_limit_accessibility) else null
        if (!TextUtils.equals(receipt.contentDescription, name)) receipt.contentDescription = name
        updateReceiptText()
    }

    private fun updateReceiptText() {
        val text = receiptLabels.getValue(state)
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
            val actionWidth = (0 until actions.childCount).sumOf {
                val action = actions.getChildAt(it)
                if (action.visibility == View.GONE) 0 else action.layoutParams.width
            }
            val titleLabels = namedTitles?.let { listOf(it.pen, it.eraser) } ?: titles
            val titleWidth = title.preferredWidth(titleLabels)
            val fullReceiptWidth = receipt.preferredWidth(labels.values)
            val available = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                actionWidth + titleWidth + fullReceiptWidth
            } else MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight

            // Shorten the limit receipt before moving the identity or adding height. Choose once
            // for this width, not when the receipt arrives, so neither controls nor ink move.
            compactReceipt = actionWidth + titleWidth + fullReceiptWidth > available
            val texts = receiptLabels.values
            val receiptWidth = if (compactReceipt) receipt.preferredWidth(texts) else fullReceiptWidth

            // Give the receipt the space for failure and Retry first. At large type the identity
            // can wrap above the action strip, not into a second row of controls.
            val beside = actionWidth + titleWidth + receiptWidth <= available
            start.orientation = if (beside) HORIZONTAL else VERTICAL
            val left = if (beside) titleWidth else maxOf(actionWidth, available - receiptWidth)
            title.reserve(left, titleLabels)
            val rest = available - left - (if (beside) actionWidth else 0)
            receipt.reserve(minOf(receiptWidth, maxOf(receipt.minWidth, rest)), texts)
            updateReceiptText()
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}

/** A single polite status node; only the outlined failure receipt is a button. */
internal class EditorReceipt(context: Context, attrs: AttributeSet) : TextView(context, attrs) {
    override fun getAccessibilityClassName(): CharSequence =
        if (isClickable) Button::class.java.name else super.getAccessibilityClassName()
}
