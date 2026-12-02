package org.sketchfield.prototype.editor

import android.graphics.Point
import android.view.MotionEvent
import android.view.MotionEvent.TOOL_TYPE_ERASER as ERASER
import android.view.MotionEvent.TOOL_TYPE_FINGER as FINGER
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import org.sketchfield.prototype.backup.PortableBackup
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import org.sketchfield.prototype.editor.RedrawCheck.Pointer
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.math.abs

private fun Point.shift(dx: Int, dy: Int) = Point(x + dx, y + dy)

/** Observe the real sheet after a combined pinch/pan. Read only this runner's synthetic Saved file. */
internal fun RedrawCheck.checkZoom(): String {
    val app = targetContext.applicationContext as UiCheckApplication
    app.zoomTrial = true
    val dir = app.sketchDirectory()
    val file = dir.resolve(PrototypeCheckpoint.NAME)
    Files.deleteIfExists(file)
    val activity = freshSheet()
    StatusChanges(this, activity).use { it.await(R.string.new_sheet) }
    fun edit(change: () -> Unit) = StatusChanges(this, activity).use { status ->
        change(); status.await(R.string.unsaved); status.await(R.string.saved)
    }
    fun stored() = checkNotNull(PrototypeCheckpoint.recover(dir)).snapshot()
    fun backup(revision: Long): ByteArray {
        val bytes = ByteArrayOutputStream()
        PortableBackup.export(dir, revision, { bytes.toByteArray().inputStream() }, { bytes })
        return bytes.toByteArray()
    }

    val at = grid(activity)
    val origin = bounds(activity, R.id.sheet)
    val undo = bounds(activity, R.id.undo)
    val redo = bounds(activity, R.id.redo)
    val old = at(3, 4)
    val now = at(7, 7)
    val keep = now.shift(12, 14) // At 2×, full-pressure ink radius 6 + eraser radius 8 = 14 view px.
    val hit = now.shift(-10, 8)  // Distance ~12.8 px; keep is ~18.4 px. Only hit should be erased.
    edit { contact(NIB, at(2, 4), at(4, 4), via = old) } // ID 1: horizontal
    edit { contact(NIB, old.shift(6, 7)) }               // ID 2: survivor interleaved with hits
    edit { contact(NIB, at(3, 3), at(3, 5), via = old) } // ID 3: vertical
    edit { contact(NIB, old.shift(-5, 4)) }              // ID 4: inside the scaled erase reach
    edit { contact(NIB, at(4, 5)) }
    edit { tap(undo) } // A real Redo entry to protect during navigation.
    val before = Files.readAllBytes(file)
    val revision = stored().revision
    val exported = backup(revision)
    check(exported.contentEquals(before)) { "Baseline backup differs from its Saved checkpoint" }
    expect("marked crossing", listOf(old, at(2, 4), at(3, 5)), listOf(now))
    movePair(at(2, 4), at(4, 4), at(5, 7), at(9, 7)) // System-injected contacts: double span and move centroid.
    val crossing = listOf(now, at(5, 7), at(9, 7), at(7, 5), at(7, 9), at(6, 7).shift(0, 4), hit)
    expect("2× crossing, thick edge and dots at the new centroid", crossing + keep + keep.shift(4, 0), listOf(old, at(2, 4)))

    val events = SheetEvents(activity)
    val down2 = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    val down3 = MotionEvent.ACTION_POINTER_DOWN or (2 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    val up2 = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
    val palm = Pointer(5, FINGER, at(1, 10))
    val other = Pointer(9, FINGER, at(4, 10))
    val palmMoved = palm.copy(p = at(3, 9))
    val otherMoved = other.copy(p = at(10, 10))
    fun liftRestingFingers() {
        events.send(MotionEvent.ACTION_MOVE, other, palm) // Reverse both the pan and pinch with no pen remaining.
        events.send(up2, other, palm)
        events.send(MotionEvent.ACTION_UP, other)
    }
    // Three fingers pause navigation. Lift the middle array entry; seed the two survivors there.
    val third = Pointer(14, FINGER, at(6, 3))
    events.send(MotionEvent.ACTION_DOWN, palm)
    events.send(down2, palm, other)
    events.send(down3, palm, other, third)
    events.send(MotionEvent.ACTION_MOVE, otherMoved, third, palmMoved)
    events.send(up2, third, otherMoved, palmMoved)
    events.send(MotionEvent.ACTION_MOVE, palmMoved.copy(p = palmMoved.p.shift(24, 32)), third.copy(p = third.p.shift(24, 32)))
    expect("replacement pair translates from its own baseline", listOf(now.shift(24, 32)), listOf(now))
    events.send(up2, third, palmMoved) // Settle at the actual lift positions, back at the 2× crossing.
    events.send(MotionEvent.ACTION_UP, third)
    expect("reordered pair settles on lift", crossing + keep, listOf(old))

    fun interrupted(label: String, stop: () -> Unit) {
        events.send(MotionEvent.ACTION_DOWN, palm)
        events.send(down2, palm, other)
        stop()
        events.send(MotionEvent.ACTION_MOVE, otherMoved, palmMoved)
        val last = otherMoved.copy(p = otherMoved.p.shift(15, 21))
        events.send(MotionEvent.ACTION_MOVE, palmMoved, last)
        events.send(up2, palmMoved, last)
        events.send(MotionEvent.ACTION_UP, palmMoved)
        expect("$label discards the navigation baseline", crossing + keep, listOf(old))
    }
    interrupted("CANCEL") { events.send(MotionEvent.ACTION_CANCEL, other, palm) }
    interrupted("focus loss") { runOnMainSync {
        val sheet = activity.findViewById<View>(R.id.sheet)
        sheet.onWindowFocusChanged(false); sheet.onWindowFocusChanged(true)
    } }
    interrupted("pause") { runOnMainSync { callActivityOnPause(activity); callActivityOnResume(activity) } }
    runOnMainSync {
        check(app.session.acknowledged == revision)
        check(activity.findViewById<View>(R.id.undo).isEnabled && activity.findViewById<View>(R.id.redo).isEnabled)
    }
    check(before.contentEquals(Files.readAllBytes(file)) && exported.contentEquals(backup(revision))) {
        "Navigation changed the Saved checkpoint or the exported backup"
    }
    edit { tap(redo) }
    expect("Redo still adds the same world dot", crossing + keep + at(9, 9), listOf(old))
    edit { tap(undo) }
    expect("Undo removes only the redone dot", crossing + keep, listOf(at(9, 9)))

    val nib = Pointer(11, NIB, now, 0.25f)
    val bend = nib.copy(p = at(8, 6), pressure = 0.375f)
    val end = nib.copy(p = at(9, 6), pressure = 1.25f)
    var downTime = -1L
    var liftTime = -1L
    edit {
        downTime = events.send(MotionEvent.ACTION_DOWN, nib)
        events.send(down2, nib, palm)
        events.send(down3, nib, palm, other)
        // The bend exists only in history. Follow the nib's ID across changing indices, not either finger.
        events.send(MotionEvent.ACTION_MOVE, otherMoved, bend, palmMoved, batchEnd = arrayOf(otherMoved, end, palmMoved))
        expect("moving fingers do not move the crossing under live nib ink", crossing + keep + bend.p + end.p,
            listOf(palmMoved.p, otherMoved.p, old))
        liftTime = events.send(up2, otherMoved, end, palmMoved)
        liftRestingFingers()
    }
    val drawn = stored().strokes.map { it.id to it.samples }
    check(drawn.map { it.first } == listOf(1L, 2L, 3L, 4L, 6L)) { "Unexpected ink IDs after nib/palm: ${drawn.map { it.first }}" }
    val samples = drawn.last().second
    fun wx(p: Point) = old.x - origin.left + (p.x - now.x) / 2.0
    fun wy(p: Point) = old.y - origin.top + (p.y - now.y) / 2.0
    check(samples.first().timeMs == downTime && samples.last().timeMs == liftTime) { "Lost raw nib event times" }
    val route = listOf(nib, bend, end)
    val indices = samples.map { s -> route.indexOfFirst { p ->
        abs(s.x - wx(p.p)) < 0.0001 && abs(s.y - wy(p.p)) < 0.0001 && s.pressure == p.pressure
    } }
    check(indices.distinct() == listOf(0, 1, 2) && indices == indices.sorted()) {
        "Nib did not follow its world route and raw pressures in order: $samples"
    }
    val atLift = Files.readAllBytes(file)
    contact(ERASER, old)
    expect("eraser at the pre-pinch crossing misses", crossing + keep + end.p, listOf(old))
    check(atLift.contentEquals(Files.readAllBytes(file)))

    val rubber = Pointer(12, ERASER, now)
    val removed = crossing + bend.p + end.p
    edit {
        events.send(MotionEvent.ACTION_DOWN, palm)
        events.send(down2, palm, other)
        events.send(down3, other, palm, rubber) // Eraser interrupts an already established finger pair.
        events.send(MotionEvent.ACTION_MOVE, palmMoved, rubber, otherMoved)
        expect("pen eraser freezes the camera and hides only scaled hits", listOf(keep), removed + otherMoved.p)
        events.send(up2, palmMoved, rubber, otherMoved)
        liftRestingFingers()
    }
    expect("resting fingers neither moved the surviving dot nor made marks", listOf(keep), removed + palm.p + other.p)
    check(stored().strokes.map { it.id } == listOf(2L))
    edit { tap(undo) }
    expect("one Undo restores the entire crossing and new nib mark", removed + keep, listOf(old))
    check(stored().strokes.map { it.id to it.samples } == drawn) { "Undo changed IDs, order or raw samples" }

    val freshDot = at(9, 10)
    edit { contact(NIB, freshDot) }
    expect("flip back to nib at 2×", removed + keep + freshDot, listOf(old))
    movePair(at(5, 7), at(9, 7), at(2, 4), at(4, 4)) // Fresh fingers can navigate after every palm lifts.
    fun home(p: Point) = Point(origin.left + wx(p).toInt(), origin.top + wy(p).toInt())
    expect("return to 1× replays the edits at their world positions", listOf(old, at(2, 4), home(end.p), home(freshDot)),
        listOf(now, end.p, freshDot))
    return "anchored crossing, scaled draw/erase, ordered Undo and unchanged navigation-only saves"
}
