package org.sketchfield.prototype.editor

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.ceil

/** Keep Overview and More one tap away. Measure labels in the actual window and system font. */
internal class EditorToolbar(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    var needsRetry = false
        set(value) {
            if (field != value) { field = value; requestLayout() }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        fun preferredWidth(button: View): Int {
            button.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
            return button.measuredWidth
        }
        val status = findViewById<TextView>(R.id.status)
        // Leave room for at least the ordinary save state. Longer labels can ellipsize.
        val labelWidth = ceil(status.paint.measureText(resources.getString(R.string.unsaved))).toInt()
        val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight -
            findViewById<View>(R.id.more).layoutParams.width
        val overview = findViewById<Button>(R.id.overview)
        // Even if the scaled word itself is too long, keep More on screen and both targets >= 48 dp.
        val limit = maxOf(overview.minWidth, available)
        if (overview.maxWidth != limit) overview.maxWidth = limit
        var space = available - preferredWidth(overview) - labelWidth
        fun place(id: Int, whenRoom: Int = VISIBLE) {
            val button = findViewById<View>(id)
            val width = preferredWidth(button)
            button.visibility = if (width <= space) {
                space -= width
                whenRoom
            } else GONE // Still available from More.
        }
        place(R.id.undo)
        place(R.id.redo)
        // Reserve the slot when it fits so a save failure does not move the other buttons.
        place(R.id.retry, if (needsRetry) VISIBLE else INVISIBLE)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
