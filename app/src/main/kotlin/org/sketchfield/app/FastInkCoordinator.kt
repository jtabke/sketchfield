package org.sketchfield.app

import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import org.sketchfield.platform.android.FastInkBridge
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.LiveSnapPreview
import org.sketchfield.v2.tools.ShapeRecognizer
import org.sketchfield.v2.tools.StylusToolController

/**
 * Coordinates the [FastInkBridge] lifecycle, chrome exclusion insets, raw-ink capability/bypass
 * sync, fast UI chrome configuration, EPD frame signaling, and raw-ink stroke commit / live-snap
 * callbacks on behalf of [SketchCanvasView].
 */
internal class FastInkCoordinator(
    private val canvasView: SketchCanvasView,
    private val bridge: FastInkBridge,
    private val stylusController: StylusToolController,
    private val renderPipeline: CanvasRenderPipeline,
) {
    /** Insets covered by floating top/side toolbars, mirrored into [FastInkBridge] exclusion rects. */
    val chromeInsets = Rect()

    fun bind() {
        bridge.bind(canvasView, object : FastInkBridge.Callbacks {
            override fun onRawStrokeCommitted(
                brush: ProductBrush,
                color: PaletteColor,
                widthScale: Float,
                samples: PackedSamples,
                alreadySnappedLive: Boolean,
            ) {
                stylusController.liveSnapPreview = LiveSnapPreview.None
                val snapped = if (!alreadySnappedLive && canvasView.shapeRecognition) {
                    ShapeRecognizer.recognizeHoldSnap(samples, canvasView.camera.scale)
                } else null
                val finalSamples = snapped ?: samples
                val added = canvasView.document.addStroke(brush, color, widthScale, finalSamples)
                if (added != null) {
                    renderPipeline.invalidateScene(clearNavBackdrop = true)
                    if (alreadySnappedLive || snapped != null) {
                        val dmg = added.bounds.union(WorldBounds.ofPoints(samples, brush.maxRadius(widthScale)))
                        if (alreadySnappedLive) {
                            renderPipeline.requestAntiGhostSettle()
                            canvasView.requestRedraw(dmg)
                        } else {
                            bridge.onExternalSceneEdit(dmg)
                        }
                    }
                    canvasView.onDocumentMutated?.invoke()
                }
            }

            override fun onRawLiveShapeSnapped(
                brush: ProductBrush,
                color: PaletteColor,
                widthScale: Float,
                samples: PackedSamples?,
            ) {
                if (samples == null) {
                    stylusController.liveSnapPreview = LiveSnapPreview.None
                    return
                }
                val isFirstSnap = stylusController.liveSnapPreview is LiveSnapPreview.None
                stylusController.liveSnapPreview = LiveSnapPreview.Visible(brush, color, widthScale, samples)
                if (isFirstSnap) {
                    // Immediate crisp settle when transitioning from wobbly raw ink to snapped shape!
                    renderPipeline.requestAntiGhostSettle()
                    canvasView.requestRedraw(null)
                } else {
                    renderPipeline.scheduleInteractiveRedraw(null, canvasView.camera, canvasView.width, canvasView.height)
                }
            }

            override fun onRequestRepaint(bounds: WorldBounds?) {
                canvasView.requestRedraw(bounds)
            }
        })
    }

    fun mustBypassRawInk(): Boolean =
        canvasView.mode != EditorMode.DRAW ||
            canvasView.ruler.visible ||
            canvasView.symmetry.active ||
            stylusController.hasSelection

    fun sync() {
        bridge.onToolStateChanged(
            canvasView.toolState,
            canvasView.camera,
            canvasView.document,
            forceBypass = mustBypassRawInk(),
        )
    }

    fun tryDispatchRawTouch(event: MotionEvent, allowRawInk: Boolean): Boolean {
        if (!allowRawInk || mustBypassRawInk()) return false
        return bridge.dispatchTouch(event, canvasView.toolState, canvasView.camera, canvasView.document, forceBypass = false)
    }

    /** Update exclusion insets covered by floating toolbars; returns true when insets changed. */
    fun setChromeInsets(insets: Rect): Boolean {
        if (chromeInsets == insets) return false
        chromeInsets.set(insets)
        bridge.setChromeInsets(insets)
        return true
    }

    fun setShapeRecognition(enabled: Boolean) = bridge.setShapeRecognition(enabled)
    fun configureFastUiChrome(view: View) = bridge.configureFastUiChrome(view)
    fun pulseUiView(view: View) = bridge.pulseUiView(view)
    fun settleRegion(rect: Rect?) = bridge.settleRegion(canvasView, rect)
    fun onHostResumed(resumed: Boolean) = bridge.onResumed(resumed)
    fun onOverlayVisible(visible: Boolean) = bridge.onOverlayVisible(visible)
    fun fullRefresh() = bridge.fullRefresh(canvasView)

    fun onWindowFocusChanged(hasWindowFocus: Boolean) = bridge.onWindowFocus(hasWindowFocus)

    /**
     * Pause BOOX raw ink on detach without releasing resources, so transient reparenting
     * (such as swapping Tool Rail Side) never freezes the canvas.
     */
    fun onDetachedFromWindow() = bridge.onResumed(false)

    /** Permanently release bridge resources on Activity destruction. */
    fun release() = bridge.release()

    fun onExternalSceneEdit(bounds: WorldBounds?) = bridge.onExternalSceneEdit(bounds)
    fun onNavigationChanged(active: Boolean) = bridge.onNavigationChanged(active, canvasView)
    fun onNavigationFrame() = bridge.onNavigationFrame(canvasView)
    fun onWysiwygContactChanged(active: Boolean) = bridge.onWysiwygContactChanged(active, canvasView)

    fun onWysiwygFramePosted(reqRect: Rect?, activeInteractive: Boolean) {
        bridge.onWysiwygFramePosted(canvasView, renderPipeline.buildFrameSignal(reqRect, activeInteractive))
    }
}
