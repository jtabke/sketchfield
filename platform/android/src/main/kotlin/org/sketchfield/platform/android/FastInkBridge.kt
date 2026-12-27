package org.sketchfield.platform.android

import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import org.sketchfield.v2.canvas.Camera
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.ToolState

/**
 * Platform boundary for hardware-accelerated E Ink pen pipelines (BOOX TouchHelper or generic Android).
 * Generic builds supply a zero-dependency no-op bridge; BOOX builds supply [BooxTouchHelperBridge].
 */
interface FastInkBridge {
    /** Typed post-draw EPD refresh signal emitted by [SketchCanvasView.onDraw]. */
    sealed interface FrameSignal {
        data object Idle : FrameSignal
        data class InteractiveRegion(val rect: Rect) : FrameSignal
        data object InteractiveFullScreen : FrameSignal
        data class CommitRegion(val rect: Rect) : FrameSignal
        data object SettleFullScreen : FrameSignal
    }

    val available: Boolean
    val rawActive: Boolean

    fun bind(host: View, callbacks: Callbacks)
    fun onResumed(resumed: Boolean)
    fun onWindowFocus(hasFocus: Boolean)
    fun onOverlayVisible(visible: Boolean)
    fun onToolStateChanged(state: ToolState, camera: Camera, document: SceneDocument, forceBypass: Boolean = false)
    fun setChromeInsets(insets: Rect)
    fun setShapeRecognition(enabled: Boolean)
    fun onExternalSceneEdit(bounds: WorldBounds?)
    fun onNavigationChanged(active: Boolean, target: View)
    fun onNavigationFrame(target: View)
    fun onWysiwygContactChanged(active: Boolean, target: View)
    fun onWysiwygFramePosted(host: View, signal: FrameSignal)
    fun settleRegion(host: View, rect: Rect?)
    fun configureFastUiChrome(view: View)
    fun pulseUiView(view: View)
    fun fullRefresh(host: View)
    fun dispatchTouch(event: MotionEvent, state: ToolState, camera: Camera, document: SceneDocument, forceBypass: Boolean = false): Boolean
    fun release()

    interface Callbacks {
        fun onRawStrokeCommitted(brush: ProductBrush, color: PaletteColor, widthScale: Float, samples: PackedSamples, alreadySnappedLive: Boolean = false)
        fun onRawLiveShapeSnapped(brush: ProductBrush, color: PaletteColor, widthScale: Float, samples: PackedSamples?)
        fun onRequestRepaint(bounds: WorldBounds?)
    }
}

/** Portable fallback bridge with zero vendor SDK dependencies. */
class NoOpFastInkBridge : FastInkBridge {
    override val available: Boolean = false
    override val rawActive: Boolean = false
    override fun bind(host: View, callbacks: FastInkBridge.Callbacks) = Unit
    override fun onResumed(resumed: Boolean) = Unit
    override fun onWindowFocus(hasFocus: Boolean) = Unit
    override fun onOverlayVisible(visible: Boolean) = Unit
    override fun onToolStateChanged(state: ToolState, camera: Camera, document: SceneDocument, forceBypass: Boolean) = Unit
    override fun setChromeInsets(insets: Rect) = Unit
    override fun setShapeRecognition(enabled: Boolean) = Unit
    override fun onExternalSceneEdit(bounds: WorldBounds?) = Unit
    override fun onNavigationChanged(active: Boolean, target: View) = Unit
    override fun onNavigationFrame(target: View) = Unit
    override fun onWysiwygContactChanged(active: Boolean, target: View) = Unit
    override fun onWysiwygFramePosted(host: View, signal: FastInkBridge.FrameSignal) = Unit
    override fun settleRegion(host: View, rect: Rect?) = Unit
    override fun configureFastUiChrome(view: View) = Unit
    override fun pulseUiView(view: View) = Unit
    override fun fullRefresh(host: View) { host.invalidate() }
    override fun dispatchTouch(event: MotionEvent, state: ToolState, camera: Camera, document: SceneDocument, forceBypass: Boolean): Boolean = false
    override fun release() = Unit
}
