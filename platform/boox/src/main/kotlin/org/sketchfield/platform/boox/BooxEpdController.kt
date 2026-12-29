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
        // BOOX exitAnimationUpdate resets the EPD waveform back to ~300 ms Regal; restore
        // app-scope FAST_QUALITY immediately so subsequent strokes stay ~6 ms!
        if (isAvailable()) runCatching { EpdController.setAppScopeRefreshMode(UpdateOption.FAST_QUALITY) }
        return true
    }

    fun onWysiwygContactChanged(active: Boolean, target: View? = null) {
        if (!isAvailable() || epdMode is EpdMode.FastNavigation) return
        epdMode = if (active) EpdMode.FastWysiwyg else EpdMode.Normal
        // Ensure fast BSR update mode is active before the first interactive frame draws
        // (handwritingRepaint on prior settle/undo/fill flips the view back to ~300 ms Regal).
        if (active && target != null) {
            runCatching { EpdController.setViewDefaultUpdateMode(target, UpdateMode.ANIMATION_QUALITY) }
        }
    }

    fun exitFastWysiwyg(target: View?) {
        if (epdMode !is EpdMode.FastWysiwyg) return
        epdMode = EpdMode.Normal
        if (target != null) runCatching { EpdDeviceManager.resetUpdateMode(target) }
        if (isAvailable()) runCatching { EpdController.setAppScopeRefreshMode(UpdateOption.FAST_QUALITY) }
    }

    private fun postHandwritingRepaintAndRestoreFast(host: View, rect: Rect) {
        host.postOnAnimation {
            if (epdMode !is EpdMode.FastNavigation) {
                runCatching { EpdController.handwritingRepaint(host, rect) }
                // handwritingRepaint leaves host in ~300 ms Regal mode on BOOX; restore
                // ANIMATION_QUALITY on the next frame so subsequent draws stay ~5 ms!
                host.postOnAnimation {
                    if (epdMode !is EpdMode.FastNavigation) {
                        runCatching { EpdController.setViewDefaultUpdateMode(host, UpdateMode.ANIMATION_QUALITY) }
                    }
                }
            }
        }
    }

    fun onFramePosted(host: View, signal: FastInkBridge.FrameSignal) {
        if (!isAvailable() || epdMode is EpdMode.FastNavigation) return
        when (signal) {
            FastInkBridge.FrameSignal.Idle -> Unit
            FastInkBridge.FrameSignal.SettleFullScreen -> {
                postHandwritingRepaintAndRestoreFast(host, Rect(0, 0, host.width, host.height))
            }
            FastInkBridge.FrameSignal.InteractiveFullScreen,
            is FastInkBridge.FrameSignal.InteractiveRegion,
            -> {
                // The canvas View already runs on fast BSR UpdateMode.ANIMATION_QUALITY (set on bind);
                // avoid redundant per-frame regional refresh IPC inside onDraw().
            }
            is FastInkBridge.FrameSignal.CommitRegion -> {
                if (!signal.rect.isEmpty) {
                    postHandwritingRepaintAndRestoreFast(host, Rect(signal.rect))
                }
            }
        }
    }

    fun settleRegion(host: View, rect: Rect?) {
        if (!isAvailable() || epdMode is EpdMode.FastNavigation) return
        val r = rect?.let { Rect(it) } ?: Rect(0, 0, host.width, host.height)
        if (r.isEmpty) return
        postHandwritingRepaintAndRestoreFast(host, r)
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
