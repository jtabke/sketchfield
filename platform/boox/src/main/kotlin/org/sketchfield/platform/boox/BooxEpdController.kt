package org.sketchfield.platform.boox

import android.graphics.Rect
import android.view.View
import com.onyx.android.sdk.api.device.EpdDeviceManager
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.api.device.epd.UpdateOption
import org.sketchfield.platform.android.FastInkBridge

/**
 * Dedicated BOOX EPD refresh & settle controller, isolated from hardware `TouchHelper` raw-ink
 * session lifecycle. Post-draw hooks accept only typed [FastInkBridge.FrameSignal] values and
 * are structurally restricted to regional refresh / post-swap repaint (never `View.invalidate()`).
 */
internal class BooxEpdController(private val isAvailable: () -> Boolean) {
    private sealed interface EpdMode {
        data object Normal : EpdMode
        data object FastNavigation : EpdMode
        data object FastWysiwyg : EpdMode
    }

    private var epdMode: EpdMode = EpdMode.Normal

    fun onAppResumed(resumed: Boolean, host: View?) {
        if (!resumed) {
            exitFastWysiwyg(host)
            exitFastNav(clear = false)
            // Always restore BOOX app-scope EPD state on pause so we never leak into other apps.
            if (isAvailable()) runCatching { EpdController.clearAppScopeUpdate(false) }
        } else {
            // Official BOOX app-scope BSR balanced-fast mode so UI chrome, popovers, and sliders
            // feel as snappy as BOOX Notes instead of defaulting to ~300 ms Regal.
            if (isAvailable()) runCatching { EpdController.setAppScopeRefreshMode(UpdateOption.FAST_QUALITY) }
        }
    }

    fun enterFastNav() {
        if (!isAvailable()) return
        exitFastWysiwyg(null)
        if (epdMode !is EpdMode.FastNavigation) {
            epdMode = EpdMode.FastNavigation
            // Official BOOX EpdDeviceManager animation lifecycle (device-tuned BSR/A2).
            runCatching { EpdDeviceManager.enterAnimationUpdate(true) }
        }
    }

    fun exitFastNav(clear: Boolean): Boolean {
        if (epdMode !is EpdMode.FastNavigation) return false
        epdMode = EpdMode.Normal
        runCatching { EpdDeviceManager.exitAnimationUpdate(clear) }
        return true
    }

    fun onWysiwygContactChanged(active: Boolean) {
        if (!isAvailable() || epdMode is EpdMode.FastNavigation) return
        // Do NOT enter global EpdDeviceManager.enterAnimationUpdate(true) for WYSIWYG tools like
        // Marker: global animation mode washes out Kaleido 3 colors during drag and causes a dark
        // color jump on pen lift. Instead, onFramePosted drives tight regional
        // ANIMATION_QUALITY refreshes for Marker/White and ANIMATION_X for full-screen wireframes.
        epdMode = if (active) EpdMode.FastWysiwyg else EpdMode.Normal
    }

    fun exitFastWysiwyg(target: View?) {
        if (epdMode !is EpdMode.FastWysiwyg) return
        epdMode = EpdMode.Normal
        if (target != null) runCatching { EpdDeviceManager.resetUpdateMode(target) }
    }

    fun onFramePosted(host: View, signal: FastInkBridge.FrameSignal) {
        if (!isAvailable() || epdMode is EpdMode.FastNavigation) return
        when (signal) {
            FastInkBridge.FrameSignal.Idle -> Unit
            FastInkBridge.FrameSignal.SettleFullScreen -> {
                host.postOnAnimation {
                    runCatching {
                        EpdController.handwritingRepaint(host, Rect(0, 0, host.width, host.height))
                    }
                }
            }
            FastInkBridge.FrameSignal.InteractiveFullScreen -> {
                if (host.width > 0 && host.height > 0) {
                    runCatching {
                        EpdController.refreshScreenRegion(
                            host, 0, 0, host.width, host.height, UpdateMode.ANIMATION_X,
                        )
                    }
                }
            }
            is FastInkBridge.FrameSignal.InteractiveRegion -> {
                if (!signal.rect.isEmpty) {
                    val r = Rect(signal.rect)
                    runCatching {
                        EpdController.refreshScreenRegion(
                            host, r.left, r.top, r.right, r.bottom, UpdateMode.ANIMATION_QUALITY,
                        )
                    }
                }
            }
            is FastInkBridge.FrameSignal.CommitRegion -> {
                if (!signal.rect.isEmpty) {
                    val r = Rect(signal.rect)
                    host.postOnAnimation {
                        runCatching { EpdController.handwritingRepaint(host, r) }
                    }
                }
            }
        }
    }

    fun settleRegion(host: View, rect: Rect?) {
        if (!isAvailable() || epdMode is EpdMode.FastNavigation) return
        val r = rect?.let { Rect(it) } ?: Rect(0, 0, host.width, host.height)
        if (r.isEmpty) return
        host.postOnAnimation {
            if (epdMode !is EpdMode.FastNavigation) {
                runCatching { EpdController.handwritingRepaint(host, r) }
            }
        }
    }

    fun configureFastUiChrome(view: View) {
        if (!isAvailable()) return
        // Switch chrome bars (left rail, top bar, selection pill, overlays) off slow ~300 ms Regal
        // onto fast crisp BSR ANIMATION_QUALITY (~45 ms) so every button tap responds immediately.
        runCatching { EpdController.setViewDefaultUpdateMode(view, UpdateMode.ANIMATION_QUALITY) }
    }

    fun pulseUiView(view: View) {
        if (!isAvailable()) return
        // Trigger EPD refresh AFTER Android draws the new state without queuing a second redundant
        // RenderThread SwapBuffers frame or blocking Choreographer with synchronous TouchHelper IPC.
        view.postOnAnimation {
            runCatching { EpdController.invalidate(view, UpdateMode.ANIMATION_QUALITY) }
        }
    }

    fun fullRefresh(host: View) {
        runCatching { EpdController.applyGCOnce() }
        runCatching { EpdController.invalidate(host, UpdateMode.GC) }
    }

    fun release(host: View?) {
        exitFastWysiwyg(host)
        exitFastNav(clear = false)
        if (isAvailable()) runCatching { EpdController.clearAppScopeUpdate(false) }
    }
}
