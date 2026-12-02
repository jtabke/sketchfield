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
    private val frames = mutableListOf<SheetFrame>() // accepted at the handoff, not window posts
    private fun submitLiftIfIdle() { if (lift.takeIfIdle(ink.down)) frames += ink.takeFrame(true)!! }
    private fun settle() { lift.refreshOrTimeout(); submitLiftIfIdle() }
    private val a = TouchPoint(1f, 2f, 3f, 0f, 10L)
    private val b = TouchPoint(4f, 5f, 6f, 0f, 20L)

    // Drive the shipped callback without changing the APK. Mask 0 gives the pinned SDK no APP
    // or SF backend. The test controls the lift signals; there is no Android Looper or frame.
    private fun attach(epoch: Long, setup: TouchHelper.() -> Unit = {}): Pair<RawPen, RawInputCallback> {
        val view = View(Application())
        val pen = RawPen(view, ink, epoch, TrialMode.Reference, counts, {}, {
            frameRequests += it; lift.committed(ink.recontactBeforeBegin)
        }, ::submitLiftIfIdle, ::settle)
        val callback = RawPen::class.java.getDeclaredField("callback").apply { isAccessible = true }
            .get(pen) as RawInputCallback
        RawPen::class.java.getDeclaredField("helper").apply { isAccessible = true }
            .set(pen, TouchHelper.create(view, 0, callback, false).apply(setup))
        return pen to callback
    }

    // The helper never reads this mockable-android.jar event. Start at feed(), not window dispatch.
    private fun event() = MotionEvent::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()

    private fun RawPen.down() { lift.androidDown(); feed(event(), contactDown = true) }
    private fun RawPen.up() { lift.androidUp(); feed(event(), contactUp = true); submitLiftIfIdle() }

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
        pen.down(); pen.up()
        assertReported("fed=2", "handled=0", "sdkBegin=0", "sdkEnd=0")
        assertFalse(ink.down); assertEquals(0, ink.count); assertTrue(frameRequests.isEmpty())
    }

    @Test fun emptyEndAndLateCallbacksAfterCloseCannotFinishANewDraft() {
        val (old, callback) = attach(ink.newSession())
        callback.onBeginRawDrawing(false, null); callback.onEndRawDrawing(false, null)
        assertEquals(1L, counts.ends); assertFalse(ink.down); assertEquals(0, ink.count)
        old.down(); callback.onBeginRawDrawing(false, a); callback.onRawDrawingTouchPointMoveReceived(b)
        assertTrue(ink.down); assertEquals(0L, ink.sampleCount); assertTrue(frameRequests.isEmpty())
        old.up(); old.down() // old draft still eligible for END at the instant of revocation

        val next = ink.newSession() // revoke before close, as on cancel/focus loss
        lift.reset(); old.close()
        val (_, current) = attach(next)
        current.onBeginRawDrawing(false, b)
        callback.onRawDrawingTouchPointListReceived(TouchPointList(listOf(a)))
        callback.onEndRawDrawing(false, a); callback.onPenUpRefresh(null)
        assertReported("sdkBegin=3", "sdkList=0", "sdkEnd=1", "penUpRefresh=0") // sheet totals, not per epoch
        assertTrue(ink.down); assertTrue(frameRequests.isEmpty())
        current.onEndRawDrawing(false, b)
        assertEquals(1L, ink.discardedDrafts); assertEquals(1L, ink.sampleCount)
        assertEquals(1, ink.count); assertEquals(listOf(true), frameRequests)
        current.onPenUpRefresh(null)
        assertEquals(listOf(Sample(4.0, 5.0, 6f, 20)), frames.single().strokes.single().points)
    }

    @Test fun endAfterAndroidRecontactButBeforeNextSdkBeginCommitsBothVectors() {
        val (pen, sdk) = attach(ink.newSession())
        val a2 = TouchPoint(2f, 3f, 4f, 0f, 12L)
        val b2 = TouchPoint(7f, 8f, 9f, 0f, 30L)
        pen.down(); sdk.onBeginRawDrawing(false, a)
        sdk.onRawDrawingTouchPointListReceived(TouchPointList(listOf(a, a2))); pen.up()
        pen.down(); assertEquals(0, ink.count); assertTrue(frameRequests.isEmpty())
        sdk.onEndRawDrawing(false, a2); sdk.onPenUpRefresh(null)
        assertTrue("A's refresh published over B's Android DOWN", frames.isEmpty()); assertTrue(lift.pending)
        sdk.onBeginRawDrawing(false, b)
        sdk.onRawDrawingTouchPointListReceived(TouchPointList(listOf(b, b2))); pen.up()
        sdk.onEndRawDrawing(false, b2); sdk.onPenUpRefresh(null); settle()
        assertEquals(listOf(
            listOf(Sample(1.0, 2.0, 3f, 10), Sample(2.0, 3.0, 4f, 12)),
            listOf(Sample(4.0, 5.0, 6f, 20), Sample(7.0, 8.0, 9f, 30)),
        ), frames.single().strokes.map { it.points })
        assertReported("fed=4", "sdkBegin=2", "sdkList=2", "sdkListPoints=4", "sdkEnd=2")
        assertEquals(2, ink.listCount); assertEquals(0L, ink.discardedDrafts)
        assertEquals(listOf(true, true), frameRequests); assertFalse(lift.pending)
    }

    @Test fun reproduceTwoContactsWithTheFirstSdkEndMissing() {
        val (pen, callback) = attach(ink.newSession())
        pen.down(); callback.onBeginRawDrawing(false, a)
        pen.up() // no SDK END for this contact
        assertTrue(ink.down); assertEquals(0, ink.count)
        pen.down(); assertFalse(ink.down); assertEquals(0L, ink.discardedDrafts)
        callback.onBeginRawDrawing(false, b)
        callback.onRawDrawingTouchPointListReceived(TouchPointList(listOf(b)))
        pen.up(); callback.onEndRawDrawing(false, b)
        assertReported("fed=4", "sdkBegin=2", "sdkEnd=1", "sdkListPoints=1")
        callback.onEndRawDrawing(false, b); callback.onPenUpRefresh(null); settle()
        assertEquals(1, ink.count); assertEquals(1, ink.listCount); assertEquals(1L, ink.discardedDrafts)
        assertEquals(listOf(true), frameRequests)
        assertEquals(listOf(Sample(4.0, 5.0, 6f, 20)), frames.single().strokes.single().points)
    }

    @Test fun sdkBeginAndListBeforeAndroidRecontactKeepOnlyTheNewSuffixAndEarlierCommit() {
        val (pen, callback) = attach(ink.newSession())
        callback.onBeginRawDrawing(false, a); callback.onEndRawDrawing(false, a) // valid SDK-only dot
        pen.down(); callback.onBeginRawDrawing(false, a); pen.up() // missing END
        callback.onBeginRawDrawing(false, null)
        callback.onRawDrawingTouchPointListReceived(TouchPointList(listOf(b)))
        pen.down(); pen.up(); callback.onEndRawDrawing(false, null)
        callback.onPenUpRefresh(null)
        assertEquals(1L, ink.discardedDrafts); assertEquals(1, ink.listCount)
        assertEquals(listOf(true, true), frameRequests)
        assertEquals(listOf(Sample(1.0, 2.0, 3f, 10), Sample(4.0, 5.0, 6f, 20)),
            frames.single().strokes.map { it.points.single() })
    }

    @Test fun earlySdkBeginKeepsItsMovesButNotThePreviousContactsList() {
        val (pen, callback) = attach(ink.newSession())
        pen.down(); callback.onBeginRawDrawing(false, a)
        callback.onRawDrawingTouchPointListReceived(TouchPointList(listOf(a))); pen.up()
        callback.onBeginRawDrawing(false, b)
        callback.onRawDrawingTouchPointMoveReceived(TouchPoint(7f, 8f, 9f, 0f, 30L))
        pen.down(); callback.onEndRawDrawing(false, null); pen.up(); settle()
        assertEquals(0, ink.listCount); assertEquals(1L, ink.discardedDrafts)
        assertEquals(listOf(Sample(4.0, 5.0, 6f, 20), Sample(7.0, 8.0, 9f, 30)),
            frames.single().strokes.single().points)
    }

    @Test fun sdkFirstContactAndRepeatedBeginWithoutRecontactKeepTheMoveStream() {
        val (pen, callback) = attach(ink.newSession())
        callback.onBeginRawDrawing(false, a); callback.onRawDrawingTouchPointMoveReceived(b)
        pen.down(); callback.onBeginRawDrawing(false, b)
        pen.up(); callback.onBeginRawDrawing(false, b) // queued repeat, not a confirmed new contact
        callback.onEndRawDrawing(false, b); callback.onPenUpRefresh(null)
        assertEquals(0L, ink.discardedDrafts); assertEquals(listOf(true), frameRequests)
        assertEquals(listOf(Sample(1.0, 2.0, 3f, 10), Sample(4.0, 5.0, 6f, 20)),
            frames.single().strokes.single().points)
    }

    @Test fun callbackSilentRecontactCanReleaseAnOlderReadyFrameWithoutSettlingTheRetainedDraft() {
        val (pen, sdk) = attach(ink.newSession())
        sdk.onBeginRawDrawing(false, b); sdk.onEndRawDrawing(false, b) // earlier committed dot
        pen.down(); sdk.onBeginRawDrawing(false, a); pen.up() // still no END
        pen.down(); settle() // callback-silent recontact; the dot is ready but the tip is down
        assertTrue(frames.isEmpty()); assertTrue(lift.pending)
        pen.up()
        assertFalse("an old SDK draft stranded the ready dot", lift.pending)
        assertEquals(listOf(Sample(4.0, 5.0, 6f, 20)), frames.single().strokes.single().points)
        assertEquals(0L, ink.discardedDrafts); assertEquals(listOf(true), frameRequests)
    }

    @Test fun emptyEndReleasesAnAlreadyReadyFrameOnce() {
        val (pen, callback) = attach(ink.newSession())
        callback.onBeginRawDrawing(false, a); callback.onEndRawDrawing(false, a)
        pen.down(); callback.onBeginRawDrawing(false, null)
        settle() // A's one-shot timeout fires during B
        pen.up() // B's SDK draft is still open
        assertTrue(lift.pending); assertTrue(frames.isEmpty())
        callback.onEndRawDrawing(false, null)
        assertFalse(ink.down); assertFalse("empty END left A's ready frame pending", lift.pending)
        callback.onEndRawDrawing(false, null); callback.onPenUpRefresh(null)
        assertReported("sdkBegin=2", "sdkEnd=3", "penUpRefresh=1")
        assertEquals(listOf(true), frameRequests) // only A committed / armed a timeout
        assertEquals(1, frames.single().strokes.single().points.size)
    }

    @Test fun emptyEndBeforeALiftSignalDoesNotPublishEarly() {
        val (_, callback) = attach(ink.newSession())
        callback.onBeginRawDrawing(false, a); callback.onEndRawDrawing(false, a)
        callback.onBeginRawDrawing(false, null); callback.onEndRawDrawing(false, null)
        assertTrue(lift.pending); assertTrue(frames.isEmpty()); assertEquals(listOf(true), frameRequests)
        callback.onPenUpRefresh(null)
        assertFalse(lift.pending); assertEquals(1, frames.single().committed)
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
