package org.sketchfield.probe

import org.junit.Assert.*
import org.junit.Test

class ReferenceTrialTest {
    private val a = Nib(2f, 5f, 30f, 10)
    private val b = a.copy(x = 9f, timeMs = 18)

    @Test fun referenceIsOptInAndInvalidModesNeverSelectIt() {
        assertEquals(TrialMode.Surface, TrialMode.parse(null))
        assertNull(TrialMode.parse("raw"))
        assertEquals(TrialMode.entries, TrialMode.entries.map { TrialMode.parse(it.arg) })
        assertTrue(TrialMode.Reference.hardwarePreview)
        assertFalse(TrialMode.RawOff.hardwarePreview)
    }

    @Test fun commitAtEndButPublishOnlyOnceAndOnlyWhenBothSourcesAreIdle() {
        val ink = TrialInk(); val g = ink.newSession(); val lift = ReferenceLift()
        ink.takeFrame(true)
        fun stroke(point: Nib) {
            ink.begin(g, point, false); ink.move(g, b, false)
            assertNull(ink.takeFrame(true)) // no software live frame
            ink.list(g, listOf(point, b)); assertTrue(ink.end(g, b, false))
            assertFalse(ink.end(g, b, false)); lift.committed()
        }
        lift.androidDown(); stroke(a)
        assertEquals(1, ink.count); assertFalse(lift.takeIfIdle(false))
        lift.androidUp(); lift.androidDown()
        lift.refreshOrTimeout()
        assertFalse(lift.takeIfIdle(false)) // rapid Android recontact, even before SDK BEGIN
        stroke(b.copy(y = 3f))
        assertFalse(lift.takeIfIdle(false)) // a new lift awaits its own repaint
        lift.refreshOrTimeout()
        assertFalse(lift.takeIfIdle(true)) // a new SDK BEGIN also holds the frame
        assertTrue(lift.takeIfIdle(false)) // SDK END suffices even if Android omitted its UP
        val frame = ink.takeFrame(true)!!
        assertEquals(2, frame.committed); assertEquals(4L, ink.sampleCount)
        lift.refreshOrTimeout() // timer followed by the SDK notification, or vice versa
        assertFalse(lift.takeIfIdle(false)); assertNull(ink.takeFrame(true))
    }

    @Test fun cleanCancelRetiresPendingPostAndRejectsLateDataWithoutBlockingNextDot() {
        val ink = TrialInk(); val old = ink.newSession(); val lift = ReferenceLift()
        ink.begin(old, a, false); ink.end(old, a, false); lift.committed()
        ink.begin(old, b, false)
        val current = ink.newSession(); lift.reset(); lift.refreshOrTimeout()
        assertFalse(lift.takeIfIdle(false)); assertFalse(ink.end(old, b, false))
        ink.begin(current, b, false); assertTrue(ink.end(current, b, false))
        lift.committed(); lift.refreshOrTimeout(); assertTrue(lift.takeIfIdle(false))
        assertEquals(2, ink.takeFrame(true)!!.committed); assertEquals(1L, ink.discardedDrafts)
    }

    @Test fun eraseBeginDropsAnUnfinishedPenButDoesNotCreateOrFinishInk() {
        val ink = TrialInk(); val g = ink.newSession()
        ink.begin(g, a, false); assertTrue(ink.discardDraft(g))
        assertFalse(ink.end(g, b, false)); assertEquals(0L, ink.sampleCount)
        assertFalse(ink.discardDraft(g)); ink.begin(g, a, false); ink.end(g, a, false)
        assertEquals(1, ink.takeFrame(true)!!.committed)
    }
}
