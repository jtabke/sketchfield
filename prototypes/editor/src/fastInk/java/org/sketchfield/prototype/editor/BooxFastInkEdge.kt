package org.sketchfield.prototype.editor

import android.graphics.Rect
import android.os.Build
import android.view.View
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.device.Device
import com.onyx.android.sdk.device.SDMDevice
import com.onyx.android.sdk.pen.EpdPenManager
import org.sketchfield.core.ink.InkStyle

/** Native preview only: the document and Android finalizer keep the original InkStyle. */
internal enum class BooxStrokeStyle(val sdkStyle: Int, val followsPressure: Boolean) {
    BRUSH(EpdController.STROKE_STYLE_BRUSH, true),
    FIXED_BRUSH(EpdController.STROKE_STYLE_PENCIL, false),
    MARKER(EpdController.STROKE_STYLE_MARKER, false),
    CHARCOAL(EpdController.STROKE_STYLE_CHARCOAL, true),
    NEO_BRUSH(EpdController.STROKE_STYLE_NEO_BRUSH, true),
    DASH(5, false); // TouchHelper.STROKE_STYLE_DASH = 5 in Onyx SDK 1.5.9.

    fun pressure(sample: Float) = if (followsPressure) sample.coerceIn(0f, 1f) else .5f

    companion object {
        fun from(style: InkStyle) = when (style) {
            InkStyle.PEN -> BRUSH
            InkStyle.FINELINER -> FIXED_BRUSH
            InkStyle.HIGHLIGHTER -> MARKER
            InkStyle.PENCIL -> CHARCOAL
            InkStyle.BRUSH -> NEO_BRUSH
        }
    }
}

internal interface DirectEdge {
    // An edge may opt out if it does not support SDK Marker and Charcoal.
    val supportsDryMediaPreview: Boolean get() = true
    fun start(host: View, width: Float, argb: Int, style: BooxStrokeStyle)
    fun first(host: View, x: Float, y: Float, width: Float, pressure: Float)
    fun point(host: View, x: Float, y: Float, pressure: Float)
    fun up()
    fun pause()
    fun stop()
    fun repaint(host: View, region: Rect?)
    fun setFastNavigation(host: View, enabled: Boolean) = Unit
    fun repaintFast(host: View) = Unit
    fun fullRefresh(host: View) = Unit
}

internal data class DirectSelection(val capability: String, val edge: DirectEdge? = null)

// Keep SDK initialization behind the vendor build and brand check. No TouchHelper, raw reader or Rx.
internal var selectDirectPen: () -> DirectSelection = {
    if (listOf(Build.MANUFACTURER, Build.BRAND).any {
            it.contains("onyx", ignoreCase = true) || it.contains("boox", ignoreCase = true)
        }) {
        // Run before Device.currentDevice() initializes the SDK, and only on BOOX.
        BooxHandwritingAccess.unavailable?.let { DirectSelection(it) } ?: sdkDirectSelection()
    } else DirectSelection("not-boox")
}

internal fun sdkDirectSelection(): DirectSelection {
    val device = Device.currentDevice()
    // BaseDevice has no-op point commands. The SDM implementation checks the actual START
    // method for supportScreenHandWriting(); it does NOT attest to MOVE support or pigment.
    if (device !is SDMDevice) return DirectSelection("unsupported-" + Device.currentDeviceIndex().name)
    if (!device.supportScreenHandWriting()) return DirectSelection("SDM-no-pen-state-method")
    return DirectSelection("SDM-pressure-handwriting", BooxDirectEdge())
}

internal class BooxDirectEdge : DirectEdge {
    private val pen = EpdPenManager()
    override fun start(host: View, width: Float, argb: Int, style: BooxStrokeStyle) {
        pen.setHostView(host)
        pen.startDrawing()
        pen.setStrokeStyle(style.sdkStyle)
        EpdPenManager.setStrokeColor(argb)
        EpdController.setStrokeWidth(width)
        pen.resumeDrawing()
    }
    override fun first(host: View, x: Float, y: Float, width: Float, pressure: Float) =
        EpdController.moveTo(host, x, y, width, pressure)
    override fun point(host: View, x: Float, y: Float, pressure: Float) =
        EpdController.quadTo(host, x, y, UpdateMode.DU, pressure)
    override fun up() = pen.penUp()
    override fun pause() = pen.pauseDrawing()
    override fun stop() = pen.quitDrawing()
    override fun repaint(host: View, region: Rect?) {
        val mode = UpdateMode.HAND_WRITING_REPAINT_MODE
        if (region != null && BooxHandwritingAccess.supportsRegionalRepaint) {
            EpdController.invalidate(host, region.left, region.top, region.right, region.bottom, mode)
        } else EpdController.invalidate(host, mode)
    }
    override fun setFastNavigation(host: View, enabled: Boolean) {
        val mode = BooxHandwritingAccess.fastNavigationMode
        runCatching {
            if (enabled) {
                EpdController.enableA2ForSpecificView(host)
                EpdController.setViewDefaultUpdateMode(host, mode)
                EpdController.applyTransientUpdate(mode)
            } else {
                EpdController.disableA2ForSpecificView(host)
                EpdController.resetViewUpdateMode(host)
                EpdController.clearTransientUpdate(false)
            }
        }
    }
    override fun repaintFast(host: View) {
        runCatching { EpdController.invalidate(host, BooxHandwritingAccess.fastNavigationMode) }
    }
    override fun fullRefresh(host: View) {
        runCatching { EpdController.invalidate(host, UpdateMode.GC) }
    }
}
