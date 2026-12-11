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
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import org.sketchfield.prototype.checkpoint.EditorSession.Status
import kotlin.math.ceil

/** One action strip and one receipt. Reserve the title variants and the longest receipt so
 * a save, reload or pen-mode change cannot move the controls or the writable sheet. */
internal class EditorToolbar(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private val row by lazy { findViewById<LinearLayout>(R.id.toolbar_row) }
    private val inkStrip by lazy { findViewById<LinearLayout>(R.id.ink_strip) }
    private val inkSlot by lazy { findViewById<View>(R.id.ink_strip_slot) }
    private val receiptGap by lazy { findViewById<View>(R.id.toolbar_receipt_gap) }
    private val title by lazy { findViewById<TextView>(R.id.sheet_title) }
    private val receipt by lazy { findViewById<EditorReceipt>(R.id.status) }
    private val start by lazy { findViewById<LinearLayout>(R.id.toolbar_start) }
    private val actions by lazy { findViewById<LinearLayout>(R.id.toolbar_actions) }
    private val overview by lazy { findViewById<View>(R.id.overview) }
    private val eraserShortcut by lazy { findViewById<View>(R.id.ink_eraser) }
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
    private var lastInkWidth = -1
    private var inlineInk = false
    private val inlineGap get() = context.dp(8)

    var onRetry: () -> Unit = {}

    override fun onFinishInflate() {
        super.onFinishInflate()
        receipt.setOnClickListener { onRetry() }
        receipt.isClickable = false
        receipt.isFocusable = false
        inkStrip.accessibilityTraversalBefore = R.id.sheet_title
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

    fun showNibTool(eraser: Boolean, line: Boolean, partial: Boolean = false, lasso: Boolean = false) {
        val variants = namedTitles ?: return
        setTitle(if (eraser) variants.eraser else variants.pen)
        val tool = when {
            lasso -> R.string.sketchbook_lasso
            partial -> R.string.sketchbook_partial_erase
            eraser -> R.string.sketchbook_eraser
            line -> R.string.sketchbook_line
            else -> R.string.sketchbook_pen
        }
        val label = resources.getString(R.string.editor_drawing_tool, resources.getText(tool))
        if (!TextUtils.equals(drawingTool.contentDescription, label)) {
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
        if (!failed && receipt.hasFocus()) (if (overview.isShown && overview.isEnabled) overview else more).requestFocus()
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

    private fun LinearLayout.controlsWidth(): Int = (0 until childCount).sumOf {
        val control = getChildAt(it)
        if (control.visibility == View.GONE) 0 else control.layoutParams.width
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val inkWidth = if (inkStrip.visibility == View.GONE) 0 else inkStrip.controlsWidth()
        if (inkWidth > 0) {
            val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            val withoutEraser = actions.controlsWidth() -
                if (eraserShortcut.visibility == View.GONE) 0 else eraserShortcut.layoutParams.width
            // Layers stays in reach at phone widths; Drawing options still has Eraser.
            eraserShortcut.visibility = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED ||
                withoutEraser + eraserShortcut.layoutParams.width + receipt.minWidth <= available) View.VISIBLE else View.GONE
        }
        val actionWidth = actions.controlsWidth()
        val titleLabels = namedTitles?.let { listOf(it.pen, it.eraser) } ?: titles
        val available = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            actionWidth + title.preferredWidth(titleLabels) + receipt.preferredWidth(labels.values) +
                (if (inkWidth == 0) 0 else inkWidth + inlineGap)
        } else (MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight).coerceAtLeast(0)
        if (lastWidthSpec != widthMeasureSpec || lastInkWidth != inkWidth) {
            lastWidthSpec = widthMeasureSpec
            lastInkWidth = inkWidth
            val titleWidth = title.preferredWidth(titleLabels)
            val fullReceiptWidth = receipt.preferredWidth(labels.values)
            val compactReceiptWidth = receipt.preferredWidth(compactLabels.values)
            val inkWithGap = inkWidth + inlineGap
            val titleFloor = minOf(titleWidth, context.dp(96))
            // Wrap the title if needed, but keep each control at 48 dp and keep Retry legible.
            inlineInk = inkWidth > 0 &&
                actionWidth + inkWithGap + compactReceiptWidth + titleFloor <= available
            val inlineWidth = if (inlineInk) inkWithGap else 0
            (inkSlot.layoutParams as LinearLayout.LayoutParams).apply {
                width = inlineWidth
                weight = if (inkWidth > 0) 1f else 0f
            }
            // Named sketches keep the title and actions together at the right. The temporary
            // sheets retain their original title/actions placement at the left.
            (receiptGap.layoutParams as LinearLayout.LayoutParams).weight = if (inkWidth > 0) 0f else 1f
            val rowRoom = available - inlineWidth
            compactReceipt = actionWidth + titleWidth + fullReceiptWidth > rowRoom
            val receiptWidth = if (compactReceipt) compactReceiptWidth else fullReceiptWidth
            val beside = inlineInk || actionWidth + titleWidth + receiptWidth <= rowRoom
            start.orientation = if (beside) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            val identityGravity = if (!beside && inkWidth > 0) Gravity.END else Gravity.START
            start.gravity = identityGravity or Gravity.CENTER_VERTICAL
            title.gravity = identityGravity or Gravity.CENTER_VERTICAL
            val left = if (inlineInk) minOf(titleWidth, rowRoom - actionWidth - receiptWidth)
                else if (beside) titleWidth
                else maxOf(actionWidth, rowRoom - receiptWidth)
            title.reserve(left, titleLabels)
            val rest = rowRoom - left - (if (beside) actionWidth else 0)
            receipt.reserve(minOf(receiptWidth, maxOf(receipt.minWidth, rest)), receiptLabels.values)
            updateReceiptText()
        }
        row.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        if (inkWidth > 0) {
            inkStrip.measure(MeasureSpec.makeMeasureSpec(inkWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(inkStrip.layoutParams.height, MeasureSpec.EXACTLY))
        }
        val stripHeight = if (inkWidth == 0) 0 else inkStrip.measuredHeight
        val chromeHeight = if (inlineInk) maxOf(row.measuredHeight, stripHeight) else row.measuredHeight + stripHeight
        setMeasuredDimension(resolveSize(available + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(chromeHeight + paddingTop + paddingBottom, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val stripShown = inkStrip.visibility != View.GONE
        val stripHeight = if (stripShown) inkStrip.measuredHeight else 0
        val rowHeight = row.measuredHeight
        val inlineHeight = maxOf(rowHeight, stripHeight)
        val rowTop = paddingTop + if (inlineInk) (inlineHeight - rowHeight) / 2 else stripHeight
        row.layout(paddingLeft, rowTop, paddingLeft + row.measuredWidth, rowTop + rowHeight)
        if (!stripShown) return
        val stripLeft = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) row.right - inkStrip.measuredWidth
            else row.left
        // Match the measured action row rather than centering the two groups independently.
        // A wrapped sketch name can make the chrome taller than the buttons.
        val stripTop = if (inlineInk) row.top + start.top + actions.top else paddingTop
        inkStrip.layout(stripLeft, stripTop, stripLeft + inkStrip.measuredWidth, stripTop + inkStrip.measuredHeight)
    }
}

/** A single polite status node; only the outlined failure receipt is a button. */
internal class EditorReceipt(context: Context, attrs: AttributeSet) : TextView(context, attrs) {
    override fun getAccessibilityClassName(): CharSequence =
        if (isClickable) Button::class.java.name else super.getAccessibilityClassName()
}
