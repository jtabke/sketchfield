package org.sketchfield.prototype.editor

import android.content.Context
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import org.sketchfield.prototype.checkpoint.EditorSession.Status

/** Slim single-row editor header with quiet status receipt that never shifts layout. */
internal class EditorToolbar(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private val title by lazy { findViewById<TextView>(R.id.sheet_title) }
    private val receipt by lazy { findViewById<EditorReceipt>(R.id.status) }
    private val overview by lazy { findViewById<View>(R.id.overview) }
    private val more by lazy { findViewById<View>(R.id.more) }
    private val drawingTool by lazy { rootView.findViewById<ImageButton>(R.id.drawing_tool) }
    private val labels by lazy { Status.entries.associateWith { resources.getText(label(it)) } }
    private val compactLabels by lazy {
        labels + (Status.STROKE_LIMIT to resources.getText(R.string.stroke_limit_compact))
    }

    private var identity = R.string.temporary_sketch
    private var namedTitle: String? = null
    private var penLabel: CharSequence? = null
    private var state = Status.OPENING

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
        namedTitle = name
        drawingTool?.visibility = View.VISIBLE
        setTitle(name)
        showNibTool(eraseWithNib, false)
    }

    fun showNibTool(eraser: Boolean, line: Boolean, partial: Boolean = false, lasso: Boolean = false) {
        val name = namedTitle ?: return
        setTitle(name)
        val tool = when {
            lasso -> R.string.sketchbook_lasso
            partial -> R.string.sketchbook_partial_erase
            eraser -> R.string.sketchbook_eraser
            line -> R.string.sketchbook_line
            else -> R.string.sketchbook_pen
        }
        val label = resources.getString(R.string.editor_drawing_tool, resources.getText(tool))
        val target = drawingTool ?: return
        if (!TextUtils.equals(target.contentDescription, label)) {
            target.contentDescription = label
            target.tooltipText = label
        }
    }

    fun showPenLabel(label: Int?) {
        penLabel = label?.let(resources::getText)
        updateTitle()
    }

    private fun updateTitle() {
        if (namedTitle == null) setTitle(titleText(identity, penLabel))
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
            receipt.setTextColor(context.getColor(if (failed) R.color.editor_ink else R.color.editor_disabled))
            receipt.gravity = (if (failed) Gravity.CENTER_HORIZONTAL else Gravity.END) or Gravity.CENTER_VERTICAL
        }
        val name = if (limited) resources.getText(R.string.stroke_limit_accessibility) else null
        if (!TextUtils.equals(receipt.contentDescription, name)) receipt.contentDescription = name
        val text = compactLabels.getValue(state)
        if (!TextUtils.equals(receipt.text, text)) receipt.text = text
    }
}

/** A single polite status node; only the outlined failure receipt is a button. */
internal class EditorReceipt(context: Context, attrs: AttributeSet) : TextView(context, attrs) {
    override fun getAccessibilityClassName(): CharSequence =
        if (isClickable) Button::class.java.name else super.getAccessibilityClassName()
}
