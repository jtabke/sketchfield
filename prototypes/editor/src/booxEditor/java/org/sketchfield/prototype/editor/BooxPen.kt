package org.sketchfield.prototype.editor

import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.view.View
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList

/** Replace just this connection in the instrumentation test, not the page, input handoff or surface. */
internal interface PenPreview {
    val pressureMax: Float
    fun open(view: View, limit: Rect, width: Float, input: RawContact)
    fun render(enabled: Boolean)
    fun close()
}

internal fun devicePreview(): PenPreview? =
    if (listOf(Build.MANUFACTURER, Build.BRAND).any {
            it.contains("onyx", ignoreCase = true) || it.contains("boox", ignoreCase = true)
        }) BooxPen() else null

/** Same SF-only reader/renderer and close order as the separate lab at a4ad4fa. */
private class BooxPen : PenPreview {
    private var helper: TouchHelper? = null
    override val pressureMax get() = EpdController.getMaxTouchPressure()
    private fun TouchPoint.point() = PenPoint(x, y, pressure, timestamp)

    override fun open(view: View, limit: Rect, width: Float, input: RawContact) {
        val callback = object : RawInputCallback() {
            override fun onBeginRawDrawing(flag: Boolean, pt: TouchPoint?) = input.begin(false, pt?.point())
            override fun onRawDrawingTouchPointMoveReceived(pt: TouchPoint?) { pt?.let { input.move(false, it.point()) } }
            override fun onRawDrawingTouchPointListReceived(list: TouchPointList?) {
                list?.points?.let { input.list(false, it.asSequence().map { p -> p.point() }.asIterable()) }
            }
            override fun onEndRawDrawing(outside: Boolean, pt: TouchPoint?) = input.end(false, pt?.point(), outside)

            override fun onBeginRawErasing(flag: Boolean, pt: TouchPoint?) = input.begin(true, pt?.point())
            override fun onRawErasingTouchPointMoveReceived(pt: TouchPoint?) { pt?.let { input.move(true, it.point()) } }
            override fun onRawErasingTouchPointListReceived(list: TouchPointList?) {
                list?.points?.let { input.list(true, it.asSequence().map { p -> p.point() }.asIterable()) }
            }
            override fun onEndRawErasing(outside: Boolean, pt: TouchPoint?) = input.end(true, pt?.point(), outside)
        }
        val h = TouchHelper.create(view, TouchHelper.FEATURE_SF_TOUCH_RENDER, callback, false)
        helper = h // own cleanup even if open throws
        h.setLimitRect(limit, emptyList()).openRawDrawing()
        h.forceSetRawDrawingEnabled(false)
        h.setPenUpRefreshEnabled(false)
        h.resetPenDefaultRawDrawing() // firmware pencil, no hardware erasure of the underlying scene
        h.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL).setStrokeWidth(width).setStrokeColor(Color.BLACK)
        h.setRawInputReaderEnable(true)
        render(true)
        check(h.isRawDrawingCreated && h.isRawDrawingInputEnabled)
    }

    override fun render(enabled: Boolean) {
        val h = checkNotNull(helper)
        h.setRawDrawingRenderEnabled(enabled)
        check(h.isRawDrawingRenderEnabled == enabled)
    }

    override fun close() {
        val h = helper ?: return
        helper = null
        try { h.forceSetRawDrawingEnabled(false) } finally { h.closeRawDrawing() }
    }
}
