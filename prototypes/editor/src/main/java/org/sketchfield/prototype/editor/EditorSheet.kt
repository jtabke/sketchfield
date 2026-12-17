package org.sketchfield.prototype.editor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.util.AttributeSet
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.document.StrokeDocument

/** The toolbar and session need one editable page, not a particular input or display backend. */
internal interface EditorPane {
    val page: EditorPage
    fun display(document: StrokeDocument?) = page.display(document)
    fun cancelGesture() = page.cancelGesture()
    fun overview() = page.overview()
    fun menuVisible(visible: Boolean) = Unit
    fun inkSettingsChanged() = Unit
    fun fullRefresh() = Unit
    fun penDiagnostics(): String? = null
    fun inkTimingDiagnostics(): String? = null
}

internal class EditorSheet(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs), EditorPane {
    override val page: EditorPage = EditorPage(this) { redrawScene(null) }
    private var fastInk: EditorFastInk? = null
    private var navOverlay: FrameLayout? = null
    private var navImage: ImageView? = null
    private var navOverlayActive = false
    internal var onStylusHover: ((MotionEvent, Boolean) -> Unit)? = null
    internal var onStylusTouchStart: (() -> Unit)? = null

    init {
        setWillNotDraw(false)
        page.redrawDamage = ::redrawScene
        page.strokeSelection.redrawDamage = ::redrawScene
        page.strokeSelection.firmwareLassoActive = { fastInk?.active == true }
        page.canRepairDraft = { fastInk?.let { !it.active && !it.androidOnly } == true }
        page.onShapeRecognized = {
            fastInk?.releaseForShape()
            page.front?.finish()
        }
        page.onNavigationChanged = ::handleNavigationChanged
    }

    private fun ensureNavOverlay(): Pair<FrameLayout, ImageView> {
        val existing = navOverlay
        val existingImg = navImage
        if (existing != null && existingImg != null) return existing to existingImg
        val img = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val box = FrameLayout(context).apply {
            setBackgroundColor(Color.WHITE)
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
            addView(img, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        addView(box, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        navOverlay = box
        navImage = img
        return box to img
    }

    private fun handleNavigationChanged(active: Boolean) {
        val ink = fastInk
        if (active) {
            val bmp = page.navigationSnapshot()
            if (bmp != null && width > 0 && height > 0) {
                val (box, img) = ensureNavOverlay()
                box.bringToFront()
                img.setImageBitmap(bmp)
                page.applyNavigationTransform(img, width, height)
                box.visibility = View.VISIBLE
                navOverlayActive = true
                ink?.navigating(true, box)
            } else {
                ink?.navigating(true, null)
            }
        } else {
            val box = navOverlay
            navOverlayActive = false
            // Let fastInk synchronously post the crisp vector frame underneath before hiding overlay.
            ink?.navigating(false, box)
            box?.visibility = View.GONE
            navImage?.setImageDrawable(null)
            if (ink == null || ink.androidOnly) invalidate()
        }
    }

    private fun redrawScene(bounds: InkBounds?) {
        if (navOverlayActive && page.isNavigating) {
            val box = navOverlay
            val img = navImage
            if (box != null && img != null && page.applyNavigationTransform(img, width, height)) {
                fastInk?.onNavigationFrame(box)
                return
            }
        }
        val ink = fastInk
        if (ink == null || ink.androidOnly) invalidate()
        else if (bounds != null || !ink.active) ink.sceneChanged(bounds)
    }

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
    override fun inkTimingDiagnostics() = fastInk?.timingDiagnostics()
    override fun menuVisible(visible: Boolean) {
        fastInk?.menuVisible(visible)
        if (visible && page.front != null) cancelGesture()
    }
    override fun inkSettingsChanged() { fastInk?.windowFocusRestored() }
    override fun fullRefresh() { fastInk?.fullRefresh() ?: invalidate() }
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
        // Pre-register unbuffered pointer dispatch once on API 30+ so stylus ACTION_DOWN and every
        // tool bypass VSync batching without per-event calls.
        if (Build.VERSION.SDK_INT >= 30) requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)
        fastInk?.attached(true)
    }
    override fun onDetachedFromWindow() {
        cancelGesture()
        fastInk?.attached(false)
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelGesture() else fastInk?.windowFocusRestored()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (fastInk != null || page.front != null) {
            if (!isVisible) cancelGesture() else redrawScene(null)
        }
    }

    @SuppressLint("ClickableViewAccessibility") // Continuous input; toolbar actions are Buttons.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            if (Build.VERSION.SDK_INT < 30 && event.actionMasked == MotionEvent.ACTION_DOWN) {
                requestUnbufferedDispatch(event)
            }
            onStylusTouchStart?.invoke()
        }
        return fastInk?.touch(event) ?: page.touch(event)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        fastInk?.hover(event)
        onStylusHover?.invoke(event, fastInk?.androidOnly != false)
        return super.onHoverEvent(event)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) fastInk?.geometryChanged()
    }

    internal fun recordCachedSceneDraw() {
        sceneDraws++
    }

    internal fun drawScene(canvas: Canvas) {
        sceneDraws++
        page.draw(canvas, showDraft = page.front?.active != true)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (fastInk?.androidOnly != false) drawScene(canvas)
    }
}
