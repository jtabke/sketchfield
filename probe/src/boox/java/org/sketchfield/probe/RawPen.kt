package org.sketchfield.probe

import android.graphics.Color
import android.graphics.Rect
import android.view.View
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList

/** The only class that knows the OEM SDK. One helper and callback epoch per attachment. */
internal class RawPen(
    private val view: View,
    private val ink: TrialInk,
    private val epoch: Long,
    private val hardware: Boolean,
    private val penBegan: () -> Unit,
    private val requestFrame: (immediate: Boolean) -> Unit,
) {
    private var helper: TouchHelper? = null
    private fun TouchPoint.nib() = Nib(x, y, pressure, timestamp)

    private val callback = object : RawInputCallback() {
        override fun onBeginRawDrawing(flag: Boolean, pt: TouchPoint?) {
            if (ink.begin(epoch, pt?.nib(), !hardware)) {
                penBegan()
                if (!hardware) requestFrame(false)
            }
        }

        override fun onRawDrawingTouchPointMoveReceived(pt: TouchPoint?) {
            if (pt != null) ink.move(epoch, pt.nib(), !hardware)
            if (!hardware) requestFrame(false)
        }

        override fun onRawDrawingTouchPointListReceived(list: TouchPointList?) {
            list?.points?.let { pts -> ink.list(epoch, pts.asSequence().map { it.nib() }.asIterable()) }
        }

        override fun onEndRawDrawing(flag: Boolean, pt: TouchPoint?) {
            if (ink.end(epoch, pt?.nib(), !hardware)) requestFrame(true)
        }

        override fun onBeginRawErasing(flag: Boolean, pt: TouchPoint?) = Unit
        override fun onEndRawErasing(flag: Boolean, pt: TouchPoint?) = Unit
        override fun onRawErasingTouchPointMoveReceived(pt: TouchPoint?) = Unit
        override fun onRawErasingTouchPointListReceived(list: TouchPointList?) = Unit
    }

    fun open(limit: Rect) {
        // Just the firmware reader / display track. ALL also installs the Android-event
        // renderer; that would introduce a second possible source of pen callbacks.
        val h = TouchHelper.create(view, TouchHelper.FEATURE_SF_TOUCH_RENDER, callback, false)
        helper = h // a partial attach must still be closable
        h.setLimitRect(limit, emptyList()).openRawDrawing()
        // open resets the SDK's cached flags. Establish a known off state in the backend too.
        h.forceSetRawDrawingEnabled(false)
        h.setPenUpRefreshEnabled(false) // END schedules the final post; no delayed SDK callback needed
        h.resetPenDefaultRawDrawing()
        h.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL)
            .setStrokeWidth((PEN_WIDTH * ink.pose.scale).toFloat()).setStrokeColor(Color.BLACK)
        h.setRawInputReaderEnable(true)
        h.setRawDrawingRenderEnabled(hardware)
        check(h.isRawDrawingCreated && h.isRawDrawingInputEnabled && h.isRawDrawingRenderEnabled == hardware) {
            "SDK did not enter the requested mode"
        }
    }

    fun preview(on: Boolean) { if (hardware) helper?.setRawDrawingRenderEnabled(on) }

    fun close() {
        val h = helper ?: return
        helper = null
        try { h.setRawDrawingEnabled(false) } finally { h.closeRawDrawing() }
    }
}
