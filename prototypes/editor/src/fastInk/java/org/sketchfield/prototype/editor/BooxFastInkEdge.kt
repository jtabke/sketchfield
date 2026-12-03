package org.sketchfield.prototype.editor

import android.graphics.Color
import android.os.Build
import android.view.View
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.device.Device
import com.onyx.android.sdk.device.SDMDevice
import com.onyx.android.sdk.pen.EpdPenManager

internal interface DirectEdge {
    fun state(): Int
    fun start(host: View, width: Float)
    fun first(host: View, x: Float, y: Float, width: Float, pressure: Float)
    fun point(host: View, x: Float, y: Float, pressure: Float)
    fun up()
    fun pause()
    fun stop()
    fun repaint(host: View)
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
    override fun state() = EpdController.getPenState()
    override fun start(host: View, width: Float) {
        pen.setHostView(host)
        pen.startDrawing()
        pen.setStrokeStyle(EpdController.STROKE_STYLE_BRUSH)
        EpdPenManager.setStrokeColor(Color.BLACK)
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
    override fun repaint(host: View) = EpdController.invalidate(host, UpdateMode.HAND_WRITING_REPAINT_MODE)
}
