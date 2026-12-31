package org.sketchfield.platform.boox

import android.graphics.Rect
import android.view.View
import com.onyx.android.sdk.api.device.EpdDeviceManager
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.api.device.epd.UpdateOption
import java.util.WeakHashMap
import org.sketchfield.platform.android.FastInkBridge

/**
 * Dedicated BOOX EPD refresh & settle controller, isolated from hardware `TouchHelper` raw-ink
 * session lifecycle. Keeps the canvas and chrome permanently in fast BSR mode (`FAST_QUALITY` +
 * `ANIMATION_QUALITY`) and debounces anti-ghost `handwritingRepaint` settles until the user is
 * idle ([IDLE_SETTLE_DELAY_MS]), cancelling immediately on any new interactive activity.
 */
internal class BooxEpdController(private val isAvailable: () -> Boolean) {
    private sealed interface EpdMode {
        data object Normal : EpdMode
        data object FastNavigation : EpdMode
        data object FastWysiwyg : EpdMode
    }

    private var epdMode: EpdMode = EpdMode.Normal
    private val fastChromeViews = WeakHashMap<View, Boolean>()
    private var idleSettleHost: View? = null
    private var pendingSettleRect: Rect? = null

    private val idleSettleRunnable = Runnable {
        val host = idleSettleHost
        val rect = pendingSettleRect
        idleSettleHost = null
        pendingSettleRect = null
        if (host == null || rect == null || rect.isEmpty) return@Runnable
        if (!isAvailable() || epdMode !is EpdMode.Normal || !host.isAttachedToWindow) return@Runnable
        postHandwritingRepaintAndRestoreFast(host, rect)
    }

    fun onAppResumed(resumed: Boolean, host: View?) {
        if (!resumed) {
            cancelIdleSettle()
            exitFastWysiwyg(host)
            exitFastNav(clear = false)
            // Always restore BOOX app-scope EPD state on pause so we never leak into other apps.
            if (isAvailable()) runCatching { EpdController.clearAppScopeUpdate(false) }
        } else {
            // Official BOOX app-scope BSR balanced-fast mode so UI chrome, popovers, and sliders
            // feel as snappy as BOOX Notes instead of defaulting to ~300 ms Regal.
            if (isAvailable()) {
                runCatching { EpdController.setAppScopeRefreshMode(UpdateOption.FAST_QUALITY) }
                if (host != null) {
                    configureFastUiChrome(host)
                }
            }
        }
    }

    fun enterFastNav() {
        if (!isAvailable()) return
        cancelIdleSettle()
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
        if (active) cancelIdleSettle()
        epdMode = if (active) EpdMode.FastWysiwyg else EpdMode.Normal
        // Ensure fast BSR update mode is active before the first interactive frame draws
        // (handwritingRepaint on prior idle settle flips the view back to ~300 ms Regal).
        if (active && target != null) {
            runCatching { EpdController.setViewDefaultUpdateMode(target, UpdateMode.ANIMATION_QUALITY) }
        }
    }

    fun exitFastWysiwyg(@Suppress("UNUSED_PARAMETER") target: View?) {
        if (epdMode !is EpdMode.FastWysiwyg) return
        epdMode = EpdMode.Normal
        // Keep canvasView permanently on UpdateMode.ANIMATION_QUALITY rather than resetting the
        // view update mode back to ~300 ms Regal on every overlay/pan/focus transition.
        if (isAvailable()) runCatching { EpdController.setAppScopeRefreshMode(UpdateOption.FAST_QUALITY) }
    }

    fun cancelIdleSettle() {
        idleSettleHost?.removeCallbacks(idleSettleRunnable)
        idleSettleHost = null
        pendingSettleRect = null
    }

    private fun scheduleIdleSettle(host: View, rect: Rect) {
        if (rect.isEmpty) return
        if (idleSettleHost !== host) {
            cancelIdleSettle()
            idleSettleHost = host
        } else {
            host.removeCallbacks(idleSettleRunnable)
        }
        val existing = pendingSettleRect
        pendingSettleRect = if (existing == null) Rect(rect) else Rect(existing).apply { union(rect) }
        host.postDelayed(idleSettleRunnable, IDLE_SETTLE_DELAY_MS)
    }

    private fun postHandwritingRepaintAndRestoreFast(host: View, rect: Rect) {
        host.postOnAnimation {
            if (epdMode is EpdMode.Normal) {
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
                scheduleIdleSettle(host, Rect(0, 0, host.width, host.height))
            }
            FastInkBridge.FrameSignal.InteractiveFullScreen,
            is FastInkBridge.FrameSignal.InteractiveRegion,
            -> {
                cancelIdleSettle()
                // The canvas View already runs on fast BSR UpdateMode.ANIMATION_QUALITY (set on bind);
                // avoid redundant per-frame regional refresh IPC inside onDraw().
            }
            is FastInkBridge.FrameSignal.CommitRegion -> {
                if (!signal.rect.isEmpty) {
                    scheduleIdleSettle(host, Rect(signal.rect))
                }
            }
        }
    }

    fun settleRegion(host: View, rect: Rect?) {
        if (!isAvailable() || epdMode is EpdMode.FastNavigation) return
        val r = rect?.let { Rect(it) } ?: Rect(0, 0, host.width, host.height)
        if (r.isEmpty) return
        scheduleIdleSettle(host, r)
    }

    fun configureFastUiChrome(view: View) {
        if (!isAvailable()) return
        // Switch chrome bars (left rail, top bar, selection pill, overlays) off slow ~300 ms Regal
        // onto fast crisp BSR ANIMATION_QUALITY (~45 ms) so every button tap responds immediately.
        runCatching { EpdController.setViewDefaultUpdateMode(view, UpdateMode.ANIMATION_QUALITY) }
        fastChromeViews[view] = true
    }

    fun pulseUiView(view: View) {
        if (!isAvailable()) return
        // Views already configured with ANIMATION_QUALITY via configureFastUiChrome() refresh on
        // their normal Android draw pass; avoid posting a redundant second-frame EpdController
        // invalidate that causes a double SwapBuffers (+16–32 ms).
        if (fastChromeViews.containsKey(view)) return
        configureFastUiChrome(view)
    }

    fun fullRefresh(host: View) {
        cancelIdleSettle()
        runCatching { EpdController.applyGCOnce() }
        runCatching { EpdController.invalidate(host, UpdateMode.GC) }
    }

    fun release(host: View?) {
        cancelIdleSettle()
        fastChromeViews.clear()
        exitFastWysiwyg(host)
        exitFastNav(clear = false)
        if (isAvailable()) runCatching { EpdController.clearAppScopeUpdate(false) }
    }

    companion object {
        internal const val IDLE_SETTLE_DELAY_MS = 1400L
    }
}
