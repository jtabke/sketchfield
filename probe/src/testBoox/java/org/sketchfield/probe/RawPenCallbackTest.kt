package org.sketchfield.probe

import android.app.Application
import android.view.MotionEvent
import android.view.View
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import org.junit.Assert.*
import org.junit.Test

class RawPenCallbackTest {
    private val ink = TrialInk()
    private val counts = SdkCounts()
    private val frameRequests = mutableListOf<Boolean>()
    private val lift = ReferenceLift()
    private val a = TouchPoint(1f, 2f, 3f, 0f, 10L)
    private val b = TouchPoint(4f, 5f, 6f, 0f, 20L)

    // Drive the shipped callback without changing the APK. Mask 0 gives the pinned SDK no APP
    // or SF backend. The test controls the lift signals; there is no Android Looper or frame.
    private fun attach(epoch: Long, setup: TouchHelper.() -> Unit = {}): Pair<RawPen, RawInputCallback> {
        val view = View(Application())
        val pen = RawPen(view, ink, epoch, TrialMode.Reference, counts, {}, {
            frameRequests += it; lift.committed()
        }, lift::refreshOrTimeout)
        val callback = RawPen::class.java.getDeclaredField("callback").apply { isAccessible = true }
            .get(pen) as RawInputCallback
        RawPen::class.java.getDeclaredField("helper").apply { isAccessible = true }
            .set(pen, TouchHelper.create(view, 0, callback, false).apply(setup))
        return pen to callback
    }

    // The helper never reads this mockable-android.jar event. Start at feed(), not window dispatch.
    private fun event() = MotionEvent::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun assertReported(vararg fields: String) {
        val report = counts.report().split(' ')
        for (field in fields) assertTrue("$field missing from $report", field in report)
    }

    @Test fun feedWithoutCallbacksDoesNotStartOrCommitInk() {
        val (pen, _) = attach(ink.newSession()) {
            openRawDrawing().setRawDrawingRenderEnabled(true).setRawInputReaderEnable(true)
        }
        val flags = pen.diagnostics().split(' ')
        assertTrue("$flags", flags.containsAll(listOf("helperCreated=true", "helperInput=true", "helperRender=true")))
        lift.androidDown(); pen.feed(event()); lift.androidUp(); pen.feed(event())
        assertReported("fed=2", "handled=0", "sdkBegin=0", "sdkEnd=0")
        assertFalse(ink.down); assertEquals(0, ink.count); assertTrue(frameRequests.isEmpty())
    }

    @Test fun emptyEndAndLateCallbacksAfterCloseCannotFinishANewDraft() {
        val (old, callback) = attach(ink.newSession())
        callback.onBeginRawDrawing(false, null); callback.onEndRawDrawing(false, null)
        assertEquals(1L, counts.ends); assertFalse(ink.down); assertEquals(0, ink.count)
        callback.onBeginRawDrawing(false, a); callback.onRawDrawingTouchPointMoveReceived(b)
        assertTrue(ink.down); assertEquals(0L, ink.sampleCount); assertTrue(frameRequests.isEmpty())

        val next = ink.newSession() // revoke before close, as on cancel/focus loss
        old.close()
        val (_, current) = attach(next)
        current.onBeginRawDrawing(false, b)
        callback.onRawDrawingTouchPointListReceived(TouchPointList(listOf(a)))
        callback.onEndRawDrawing(false, a); callback.onPenUpRefresh(null)
        assertReported("sdkBegin=3", "sdkList=0", "sdkEnd=1", "penUpRefresh=0") // sheet totals, not per epoch
        assertTrue(ink.down); assertTrue(frameRequests.isEmpty())
        current.onEndRawDrawing(false, b)
        assertEquals(1L, ink.discardedDrafts); assertEquals(1L, ink.sampleCount)
        assertEquals(1, ink.count); assertEquals(listOf(true), frameRequests)
    }

    @Test fun reproduceTwoContactsWithTheFirstSdkEndMissing() {
        val (pen, callback) = attach(ink.newSession())
        lift.androidDown(); pen.feed(event()); callback.onBeginRawDrawing(false, a)
        lift.androidUp(); pen.feed(event()) // no SDK END for this contact
        assertTrue(ink.down); assertEquals(0, ink.count)
        lift.androidDown(); pen.feed(event()); callback.onBeginRawDrawing(false, b)
        callback.onRawDrawingTouchPointListReceived(TouchPointList(listOf(b)))
        lift.androidUp(); pen.feed(event()); callback.onEndRawDrawing(false, b)
        assertReported("fed=4", "sdkBegin=2", "sdkEnd=1", "sdkListPoints=1")
        assertEquals(1, ink.count); assertEquals(1, ink.listCount); assertEquals(0L, ink.discardedDrafts)
        assertEquals("second one-point list should be its own dot", 1, ink.takeFrame(true)!!.strokes.single().points.size)
    }

    @Test fun earlierVectorIsStillAvailableAfterAnEmptyRecontact() {
        val (_, callback) = attach(ink.newSession())
        callback.onBeginRawDrawing(false, a); callback.onEndRawDrawing(false, a)
        lift.androidDown(); callback.onBeginRawDrawing(false, null)
        lift.refreshOrTimeout(); assertFalse(lift.takeIfIdle(ink.down)) // A's timer fires during B
        lift.androidUp(); assertFalse(lift.takeIfIdle(ink.down)) // Android B UP precedes SDK B END
        callback.onEndRawDrawing(false, null)
        assertReported("sdkBegin=2", "sdkEnd=2", "penUpRefresh=0"); assertFalse(ink.down)
        // Inspect the retained vector; this is not a window post. Both wakeups ran before B ended.
        assertEquals(1, ink.takeFrame(true)!!.strokes.single().points.size)
    }

    @Test fun aCommittedStrokeSurvivesCallbackSilentRecontactAndLateRefresh() {
        val (_, callback) = attach(ink.newSession())
        callback.onBeginRawDrawing(false, a)
        repeat(4) { callback.onRawDrawingTouchPointMoveReceived(b) }
        callback.onRawDrawingTouchPointListReceived(TouchPointList(listOf(a, b)))
        assertReported("sdkMove=4", "sdkListPoints=2")
        assertTrue(frameRequests.isEmpty()); assertEquals(0, ink.count)
        callback.onEndRawDrawing(false, b); callback.onEndRawDrawing(false, b)
        assertReported("sdkEnd=2"); assertEquals(listOf(true), frameRequests); assertTrue(lift.pending)
        lift.androidDown(); lift.refreshOrTimeout() // deliver the one-shot timeout while the tip is back down
        assertFalse(lift.takeIfIdle(ink.down))
        lift.androidUp(); assertTrue(lift.takeIfIdle(ink.down)) // no second SDK stroke
        assertEquals(1, ink.listCount); assertEquals(2L, ink.sampleCount)
        assertEquals(2, ink.takeFrame(true)!!.strokes.single().points.size)
        callback.onPenUpRefresh(null)
        assertReported("penUpRefresh=1"); assertFalse(lift.takeIfIdle(ink.down)); assertNull(ink.takeFrame(true))
    }
}
