package org.sketchfield.probe

import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import com.onyx.android.sdk.rx.RxManager

/** Sheet totals. In the pinned SDK the SF callback posts to the host View. No point logging. */
internal class SdkCounts {
    var activePoints = 0L; var begins = 0L; var moves = 0L; var lists = 0L; var listPoints = 0L; var ends = 0L
    var eraseBegins = 0L; var eraseMoves = 0L; var eraseLists = 0L; var eraseEnds = 0L
    var fed = 0L; var handled = 0L; var refreshes = 0L

    fun report() = "fed=$fed handled=$handled sdkActivePoints=$activePoints sdkBegin=$begins sdkMove=$moves " +
        "sdkList=$lists sdkListPoints=$listPoints sdkEnd=$ends penUpRefresh=$refreshes " +
        "eraseBegin=$eraseBegins eraseMove=$eraseMoves eraseList=$eraseLists eraseEnd=$eraseEnds"
}

/** The only class that knows the OEM SDK. One helper and callback epoch per attachment. */
internal class RawPen(
    private val view: View,
    private val ink: TrialInk,
    private val epoch: Long,
    private val mode: TrialMode,
    private val counts: SdkCounts,
    private val penBegan: () -> Unit,
    private val requestFrame: (immediate: Boolean) -> Unit,
    private val retryPendingLift: () -> Unit,
    private val penUpRefresh: () -> Unit,
) {
    private var helper: TouchHelper? = null
    private val softwarePreview = !mode.hardwarePreview
    private val features = if (mode == TrialMode.Reference) TouchHelper.FEATURE_ALL_TOUCH_RENDER
        else TouchHelper.FEATURE_SF_TOUCH_RENDER
    private fun TouchPoint.nib() = Nib(x, y, pressure, timestamp)
    private inline fun attached(action: () -> Unit) { if (helper != null) action() }

    private val callback = object : RawInputCallback() {
        override fun onPenActive(pt: TouchPoint?) = attached { counts.activePoints++ }

        override fun onBeginRawDrawing(flag: Boolean, pt: TouchPoint?) = attached {
            counts.begins++
            if (ink.begin(epoch, pt?.nib(), softwarePreview)) {
                penBegan()
                if (softwarePreview) requestFrame(false)
            }
        }

        override fun onRawDrawingTouchPointMoveReceived(pt: TouchPoint?) = attached {
            counts.moves++
            if (pt != null) ink.move(epoch, pt.nib(), softwarePreview)
            if (softwarePreview) requestFrame(false)
        }

        override fun onRawDrawingTouchPointListReceived(list: TouchPointList?) = attached {
            counts.lists++
            list?.points?.let { pts ->
                counts.listPoints += pts.size
                ink.list(epoch, pts.asSequence().map { it.nib() }.asIterable())
            }
        }

        override fun onEndRawDrawing(flag: Boolean, pt: TouchPoint?) = attached {
            counts.ends++
            if (ink.end(epoch, pt?.nib(), softwarePreview)) requestFrame(true)
            // An empty END can unblock an older, ready frame. Don't signal a lift or arm a timer.
            else if (mode == TrialMode.Reference) retryPendingLift()
        }

        override fun onPenUpRefresh(rect: RectF?) = attached { counts.refreshes++; penUpRefresh() }

        // This is a pen-only trial. An eraser or side-button erase is not a blank pen stroke.
        override fun onBeginRawErasing(flag: Boolean, pt: TouchPoint?) = attached {
            counts.eraseBegins++
            penBegan() // suppress palm navigation here too
            if (ink.discardDraft(epoch) && softwarePreview) requestFrame(false)
        }
        override fun onEndRawErasing(flag: Boolean, pt: TouchPoint?) = attached { counts.eraseEnds++ }
        override fun onRawErasingTouchPointMoveReceived(pt: TouchPoint?) = attached { counts.eraseMoves++ }
        override fun onRawErasingTouchPointListReceived(list: TouchPointList?) = attached { counts.eraseLists++ }
    }

    fun open(limit: Rect) {
        if (mode == TrialMode.Reference) RxManager.Builder.initAppContext(view.context.applicationContext)
        // Last argument controls the APP touch listener, NOT whether this is a raw reader.
        val h = TouchHelper.create(view, features, callback, false)
        helper = h // a partial attach must still be closable
        val width = (PEN_WIDTH * ink.pose.scale).toFloat()
        if (mode == TrialMode.Reference) {
            h.setStrokeWidth(width)
            h.enableFingerTouch(false)
            h.onlyEnableFingerTouch(false)
            h.setStrokeColor(Color.BLACK).setLimitRect(limit, emptyList()).openRawDrawing()
            h.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL).setStrokeWidth(width).setStrokeColor(Color.BLACK)
            h.setRawDrawingRenderEnabled(false)
            // Combined enable sets render, then reader, then resets brush/eraser defaults.
            h.setRawDrawingEnabled(true)
        } else {
            // The original matched SF-only raw-on/off setup, including its order.
            h.setLimitRect(limit, emptyList()).openRawDrawing()
            h.forceSetRawDrawingEnabled(false)
            h.setPenUpRefreshEnabled(false)
            h.resetPenDefaultRawDrawing()
            h.setStrokeStyle(TouchHelper.STROKE_STYLE_PENCIL).setStrokeWidth(width).setStrokeColor(Color.BLACK)
            h.setRawInputReaderEnable(true)
            h.setRawDrawingRenderEnabled(mode.hardwarePreview)
        }
        check(h.isRawDrawingCreated && h.isRawDrawingInputEnabled && h.isRawDrawingRenderEnabled == mode.hardwarePreview) {
            "SDK did not enter the requested mode"
        }
    }

    /** Reference only. No Android point from this event goes into TrialInk. In 1.5.9 with
     * listener=false the APP branch processes the event but does not forward point callbacks. */
    fun feed(event: MotionEvent, contactDown: Boolean = false, contactUp: Boolean = false) {
        val h = helper ?: return
        if (contactDown) ink.contactDown(epoch)
        if (contactUp) ink.contactUp(epoch)
        counts.fed++
        if (h.onTouchEvent(event)) counts.handled++ // handled is not proof of a mark
    }

    fun requestWindowRepaint() = EpdController.invalidate(view, UpdateMode.HAND_WRITING_REPAINT_MODE)

    fun diagnostics() = "featureMask=$features helperCreated=${helper?.isRawDrawingCreated} " +
        "helperInput=${helper?.isRawDrawingInputEnabled} helperRender=${helper?.isRawDrawingRenderEnabled}"

    fun preview(on: Boolean) { if (mode == TrialMode.RawOn) helper?.setRawDrawingRenderEnabled(on) }

    fun close() {
        val h = helper ?: return
        helper = null // queued SF callbacks, including a pen-up repaint, are now stale
        try { h.setRawDrawingEnabled(false) } finally { h.closeRawDrawing() }
    }
}
