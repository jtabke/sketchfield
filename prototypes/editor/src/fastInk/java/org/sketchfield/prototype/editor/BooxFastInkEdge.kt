package org.sketchfield.prototype.editor

import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.MotionEvent
import android.view.View
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import com.onyx.android.sdk.rx.RxManager

internal enum class FastInkSignal { BEGIN, LIST, END, REFRESH, ERASE }

internal interface FastInkEdge {
    fun open(host: View, limit: Rect, width: Float, signal: (FastInkSignal) -> Unit)
    fun feed(event: MotionEvent): Boolean
    fun repaint(host: View)
    fun close()
}

// Instrumentation replaces only the vendor edge, not startup, contact, or document handling.
internal var fastInkEdge: () -> FastInkEdge? = {
    if (listOf(Build.MANUFACTURER, Build.BRAND).any {
            it.contains("onyx", ignoreCase = true) || it.contains("boox", ignoreCase = true)
        }) BooxFastInkEdge() else null
}

private class BooxFastInkEdge : FastInkEdge {
    private var helper: TouchHelper? = null

    override fun open(host: View, limit: Rect, width: Float, signal: (FastInkSignal) -> Unit) {
        RxManager.Builder.initAppContext(host.context.applicationContext)
        val callback = object : RawInputCallback() {
            override fun onBeginRawDrawing(flag: Boolean, pt: TouchPoint?) = signal(FastInkSignal.BEGIN)
            override fun onRawDrawingTouchPointListReceived(list: TouchPointList?) = signal(FastInkSignal.LIST)
            override fun onEndRawDrawing(outside: Boolean, pt: TouchPoint?) = signal(FastInkSignal.END)
            override fun onPenUpRefresh(rect: RectF?) = signal(FastInkSignal.REFRESH)
            override fun onBeginRawErasing(flag: Boolean, pt: TouchPoint?) = signal(FastInkSignal.ERASE)
            override fun onEndRawErasing(outside: Boolean, pt: TouchPoint?) = Unit
            override fun onRawErasingTouchPointListReceived(list: TouchPointList?) = Unit
            override fun onRawErasingTouchPointMoveReceived(pt: TouchPoint?) = Unit
            override fun onRawDrawingTouchPointMoveReceived(pt: TouchPoint?) = Unit
        }
        // Public Draw/standalone sequence: SF track + manual APP feed, APP listener off.
        val pen = TouchHelper.create(host, TouchHelper.FEATURE_ALL_TOUCH_RENDER, callback, false)
        helper = pen // Close even if a later step throws.
        pen.setStrokeWidth(width)
        pen.enableFingerTouch(false)
        pen.onlyEnableFingerTouch(false)
        pen.setStrokeColor(Color.BLACK).setLimitRect(limit, emptyList()).openRawDrawing()
        pen.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL).setStrokeWidth(width).setStrokeColor(Color.BLACK)
        pen.setRawDrawingRenderEnabled(false)
        pen.setRawDrawingEnabled(true)
        check(pen.isRawDrawingCreated && pen.isRawDrawingInputEnabled && pen.isRawDrawingRenderEnabled)
    }

    override fun feed(event: MotionEvent) = checkNotNull(helper).onTouchEvent(event)

    override fun repaint(host: View) = EpdController.invalidate(host, UpdateMode.HAND_WRITING_REPAINT_MODE)

    override fun close() {
        val pen = helper ?: return
        helper = null
        try { pen.setRawDrawingEnabled(false) } finally { pen.closeRawDrawing() }
    }
}
