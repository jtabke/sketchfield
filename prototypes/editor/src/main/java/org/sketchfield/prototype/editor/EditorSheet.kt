package org.sketchfield.prototype.editor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import org.sketchfield.core.document.StrokeDocument

/** The toolbar and session need one editable page, not a particular input or display backend. */
internal interface EditorPane {
    val page: EditorPage
    fun display(document: StrokeDocument?) = page.display(document)
    fun cancelGesture() = page.cancelGesture()
    fun overview() = page.overview()
    fun menuVisible(visible: Boolean) = Unit
    fun penDiagnostics(): String? = null
}

internal class EditorSheet(context: Context, attrs: AttributeSet) : View(context, attrs), EditorPane {
    override val page = EditorPage(this, ::invalidate)

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelGesture()
    }

    @SuppressLint("ClickableViewAccessibility") // Continuous input; toolbar actions are Buttons.
    override fun onTouchEvent(event: MotionEvent) = page.touch(event)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        page.draw(canvas)
    }
}
