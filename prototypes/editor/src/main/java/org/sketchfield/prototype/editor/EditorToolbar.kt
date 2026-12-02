package org.sketchfield.prototype.editor

import android.content.Context
import android.text.Layout
import android.text.StaticLayout
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.sketchfield.prototype.checkpoint.EditorSession.Status
import kotlin.math.ceil

/** Reserve the receipt and its action before fitting the less-used history actions. */
internal class EditorToolbar(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    private val status by lazy { findViewById<TextView>(R.id.status) }
    private val retry by lazy { findViewById<Button>(R.id.retry) }
    private val overview by lazy { findViewById<Button>(R.id.overview) }
    private val more by lazy { findViewById<View>(R.id.more) }
    private val labels by lazy { Status.entries.map { resources.getText(label(it)) } }
    private val singleLineWidth by lazy { labels.maxOf { ceil(Layout.getDesiredWidth(it, status.paint)).toInt() } }
    private val overviewLabelWidth by lazy { preferredWidth(overview) }
    private var iconOnly = false
    private var receiptWidth = -1

    private fun label(state: Status) = when (state) {
        Status.INACTIVE -> R.string.inactive
        Status.OPENING -> R.string.opening
        Status.OPEN_FAILED -> R.string.open_failed
        Status.NEW -> R.string.new_sheet
        Status.UNSAVED -> R.string.unsaved
        Status.SAVE_FAILED -> R.string.save_failed
        Status.SAVED -> R.string.saved
    }

    fun display(state: Status) {
        val text = resources.getText(label(state))
        if (!TextUtils.equals(status.text, text)) status.text = text
        val failed = state == Status.OPEN_FAILED || state == Status.SAVE_FAILED
        val returnFocus = !failed && retry.hasFocus()
        retry.isEnabled = failed
        retry.visibility = if (failed) VISIBLE else INVISIBLE
        if (returnFocus) (if (overview.isEnabled) overview else more).requestFocus()
    }

    private fun preferredWidth(button: View): Int {
        button.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        return button.measuredWidth
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight - more.layoutParams.width
        // Retry may wrap in very tight windows, but never give its target or Overview's to history.
        val retryLimit = maxOf(retry.minWidth, available - overview.minWidth - retry.minWidth)
        val retryWidth = minOf(preferredWidth(retry), retryLimit)
        retry.layoutParams.width = retryWidth
        val useIcon = available - retryWidth - overviewLabelWidth < singleLineWidth
        if (useIcon != iconOnly) {
            iconOnly = useIcon
            val name = resources.getText(R.string.overview)
            overview.text = if (useIcon) null else name
            overview.contentDescription = if (useIcon) name else null
            overview.foreground = if (useIcon) context.getDrawable(R.drawable.ic_overview)?.apply {
                setTintList(overview.textColors)
            } else null
        }
        val overviewWidth = if (useIcon) overview.minWidth else overviewLabelWidth
        overview.layoutParams.width = overviewWidth
        var space = available - retryWidth - overviewWidth
        var overflow = false
        for (id in intArrayOf(R.id.undo, R.id.redo)) {
            val button = findViewById<View>(id)
            val width = preferredWidth(button)
            overflow = overflow || space - width < singleLineWidth // Overflow Redo before Undo.
            button.visibility = if (overflow) GONE else VISIBLE
            if (!overflow) space -= width
        }

        // Measure every label with the status font at the width it gets. Fix both dimensions
        // of this slot so wrapping or different glyph heights never move the writable sheet.
        val width = maxOf(1, space)
        if (receiptWidth != width) {
            receiptWidth = width
            status.layoutParams.height = labels.maxOf { text ->
                StaticLayout.Builder.obtain(text, 0, text.length, status.paint, width)
                    .setIncludePad(status.includeFontPadding)
                    .setUseLineSpacingFromFallbacks(status.isFallbackLineSpacing)
                    .setBreakStrategy(status.breakStrategy)
                    .setHyphenationFrequency(status.hyphenationFrequency)
                    .build().height
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
