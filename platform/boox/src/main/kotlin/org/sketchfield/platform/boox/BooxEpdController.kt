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
    private var appFastScopeActive = false
    private val fastChromeViews = WeakHashMap<View, Boolean>()
    private var fastNavTarget: View? = null
    private var fastWysiwygTarget: View? = null
    private var idleSettleHost: View? = null
    private var idlePowerSaveHost: View? = null
    private var pendingSettleRect: Rect? = null

    private val idleSettleRunnable = Runnable {
        val host = idleSettleHost
        val rect = pendingSettleRect
        idleSettleHost = null
        pendingSettleRect = null
        if (host == null || rect == null || rect.isEmpty) return@Runnable
        if (!isAvailable() || epdMode !is EpdMode.Normal || !host.isAttachedToWindow) return@Runnable
        postHandwritingRepaintAndRestoreFast(host, rect)
        scheduleIdlePowerSave(host)
    }

    private val idlePowerSaveRunnable = Runnable {
        val host = idlePowerSaveHost
        idlePowerSaveHost = null
        if (host == null || !isAvailable() || epdMode !is EpdMode.Normal || !host.isAttachedToWindow) {
            return@Runnable
        }
        if (appFastScopeActive) {
            appFastScopeActive = false
            runCatching { EpdController.clearAppScopeUpdate(false) }
        }
    }

    private fun ensureFastAppScope() {
        if (!isAvailable() || appFastScopeActive) return
        appFastScopeActive = true
        runCatching { EpdController.setAppScopeRefreshMode(UpdateOption.FAST_QUALITY) }
    }

    fun onAppResumed(resumed: Boolean, host: View?) {
        if (!resumed) {
            cancelIdleSettle()
            cancelIdlePowerSave()
            exitFastWysiwyg(host)
            exitFastNav(clear = false, target = host)
            // Always restore BOOX app-scope EPD state on pause so we never leak into other apps.
            appFastScopeActive = false
            if (isAvailable()) runCatching { EpdController.clearAppScopeUpdate(false) }
        } else {
            // Official BOOX app-scope BSR balanced-fast mode so UI chrome, popovers, and sliders
            // feel as snappy as BOOX Notes instead of defaulting to ~300 ms Regal.
            if (isAvailable()) {
                ensureFastAppScope()
                if (host != null) {
                    configureFastUiChrome(host)
                    scheduleIdlePowerSave(host)
                }
            }
        }
    }

    fun enterFastNav(target: View? = null) {
        if (!isAvailable()) return
        cancelIdleSettle()
        ensureFastAppScope()
        exitFastWysiwyg(target)
        if (epdMode !is EpdMode.FastNavigation) {
            epdMode = EpdMode.FastNavigation
            fastNavTarget = target
            // Official BOOX EpdDeviceManager animation lifecycle (device-tuned BSR/A2).
            runCatching { EpdDeviceManager.enterAnimationUpdate(true) }
            if (target != null) {
                runCatching { EpdController.setViewDefaultUpdateMode(target, UpdateMode.ANIMATION_X) }
            }
        } else if (target != null && fastNavTarget !== target) {
            fastNavTarget = target
            runCatching { EpdController.setViewDefaultUpdateMode(target, UpdateMode.ANIMATION_X) }
        }
    }

    fun exitFastNav(clear: Boolean, target: View? = null): Boolean {
        if (epdMode !is EpdMode.FastNavigation) return false
        val view = target ?: fastNavTarget
        fastNavTarget = null
        epdMode = EpdMode.Normal
        runCatching { EpdDeviceManager.exitAnimationUpdate(clear) }
        // BOOX exitAnimationUpdate resets the EPD waveform back to ~300 ms Regal; restore
        // app-scope FAST_QUALITY and view ANIMATION_QUALITY immediately so subsequent strokes stay ~6 ms!
        if (isAvailable()) {
            appFastScopeActive = true
            runCatching { EpdController.setAppScopeRefreshMode(UpdateOption.FAST_QUALITY) }
            if (view != null) {
                runCatching { EpdController.setViewDefaultUpdateMode(view, UpdateMode.ANIMATION_QUALITY) }
            }
        }
        return true
    }

    fun onWysiwygContactChanged(active: Boolean, target: View? = null) {
        if (!isAvailable() || epdMode is EpdMode.FastNavigation) return
        if (active) {
            cancelIdleSettle()
            ensureFastAppScope()
            epdMode = EpdMode.FastWysiwyg
            if (target != null) {
                fastWysiwygTarget = target
                // Switch canvas default update mode to ANIMATION_X (~12–16 ms true 60 Hz BSR)
                // while interactive drag/erase/brush contact is live.
                runCatching { EpdController.setViewDefaultUpdateMode(target, UpdateMode.ANIMATION_X) }
            }
        } else {
            val view = target ?: fastWysiwygTarget
            fastWysiwygTarget = null
            epdMode = EpdMode.Normal
            if (view != null) {
                runCatching { EpdController.setViewDefaultUpdateMode(view, UpdateMode.ANIMATION_QUALITY) }
            }
        }
    }

    fun exitFastWysiwyg(target: View?) {
        if (epdMode !is EpdMode.FastWysiwyg) return
        val view = target ?: fastWysiwygTarget
        fastWysiwygTarget = null
        epdMode = EpdMode.Normal
        // Restore canvasView to crisp fast UpdateMode.ANIMATION_QUALITY rather than leaving it in
        // ANIMATION_X or resetting back to ~300 ms Regal on overlay/pan/focus transitions.
        if (isAvailable()) {
            if (view != null) {
                runCatching { EpdController.setViewDefaultUpdateMode(view, UpdateMode.ANIMATION_QUALITY) }
            }
            appFastScopeActive = true
            runCatching { EpdController.setAppScopeRefreshMode(UpdateOption.FAST_QUALITY) }
        }
    }

    fun cancelIdleSettle() {
        idleSettleHost?.removeCallbacks(idleSettleRunnable)
        idleSettleHost = null
        pendingSettleRect = null
        cancelIdlePowerSave()
    }

    private fun scheduleIdlePowerSave(host: View) {
        cancelIdlePowerSave()
        idlePowerSaveHost = host
        host.postDelayed(idlePowerSaveRunnable, IDLE_POWER_SAVE_MS)
    }

    private fun cancelIdlePowerSave() {
        idlePowerSaveHost?.removeCallbacks(idlePowerSaveRunnable)
        idlePowerSaveHost = null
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
                    if (epdMode is EpdMode.Normal) {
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
                ensureFastAppScope()
                scheduleIdleSettle(host, Rect(0, 0, host.width, host.height))
            }
            FastInkBridge.FrameSignal.InteractiveFullScreen,
            is FastInkBridge.FrameSignal.InteractiveRegion,
            -> {
                cancelIdleSettle()
                ensureFastAppScope()
                // The canvas View already runs on fast BSR UpdateMode.ANIMATION_QUALITY (set on bind);
                // avoid redundant per-frame regional refresh IPC inside onDraw().
            }
            is FastInkBridge.FrameSignal.CommitRegion -> {
                if (!signal.rect.isEmpty) {
                    ensureFastAppScope()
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
        cancelIdlePowerSave()
        fastChromeViews.clear()
        exitFastWysiwyg(host)
        exitFastNav(clear = false, target = host)
        fastNavTarget = null
        fastWysiwygTarget = null
        appFastScopeActive = false
        if (isAvailable()) runCatching { EpdController.clearAppScopeUpdate(false) }
    }

    companion object {
        internal const val IDLE_SETTLE_DELAY_MS = 1400L
        internal const val IDLE_POWER_SAVE_MS = 12_000L
    }
}
