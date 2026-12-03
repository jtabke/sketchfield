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
    override val page: EditorPage = EditorPage(this) {
        if (fastInk?.active != true) {
            fastInk?.sceneChanged()
            invalidate()
        }
    }
    private var fastInk: EditorFastInk? = null

    fun enableNamedInk() {
        fastInk = editorFastInk(this)
        if (fastInk?.androidOnly != false) enableAndroidInk()
    }

    fun enableAndroidInk() {
        if (page.front == null && android.os.Build.VERSION.SDK_INT >= 31) page.front = LiveStrokeSurface(this)
    }

    internal var sceneDraws = 0L
        private set
    fun setEditorResumed(resumed: Boolean) { fastInk?.resumed(resumed) }
    override fun penDiagnostics() = fastInk?.diagnostics()
    override fun menuVisible(visible: Boolean) {
        fastInk?.menuVisible(visible)
        if (visible && page.front != null) cancelGesture()
    }
    override fun display(document: StrokeDocument?) {
        if (page.document !== document) fastInk?.interrupt()
        page.display(document)
    }
    override fun cancelGesture() {
        fastInk?.interrupt()
        page.cancelGesture()
    }
    override fun overview() {
        if (!page.hasPenContact) fastInk?.interrupt()
        page.overview()
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        fastInk?.attached(true)
    }
    override fun onDetachedFromWindow() {
        cancelGesture()
        fastInk?.attached(false)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelGesture() else if (fastInk != null) invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (fastInk != null || page.front != null) {
            if (!isVisible) cancelGesture() else invalidate()
        }
    }

    @SuppressLint("ClickableViewAccessibility") // Continuous input; toolbar actions are Buttons.
    override fun onTouchEvent(event: MotionEvent) = fastInk?.touch(event) ?: page.touch(event)

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) fastInk?.geometryChanged()
    }

    override fun draw(canvas: Canvas) {
        // Includes the opaque View background, not just the document in onDraw.
        if (fastInk?.active != true) super.draw(canvas)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        sceneDraws++
        page.draw(canvas, showDraft = page.front?.active != true)
    }
}
