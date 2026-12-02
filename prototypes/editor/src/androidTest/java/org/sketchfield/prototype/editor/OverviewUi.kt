package org.sketchfield.prototype.editor

import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.MotionEvent.TOOL_TYPE_ERASER as ERASER
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.widget.TextView
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import org.sketchfield.prototype.editor.RedrawCheck.Pointer
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.roundToInt

/** The three test marks occupy disjoint columns. Find them across the entire composed sheet,
 * without reading camera, samples or model bounds. An empty result means the whole sheet is blank. */
private fun RedrawCheck.screenMarks(sheet: Rect, count: Int): List<Rect> {
    waitForIdleSync()
    val pixels = IntArray(sheet.width() * sheet.height())
    val deadline = SystemClock.uptimeMillis() + 3_000
    do {
        val image = checkNotNull(uiAutomation.takeScreenshot())
        try {
            image.getPixels(pixels, 0, sheet.width(), sheet.left, sheet.top, sheet.width(), sheet.height())
        } finally { image.recycle() }
        val marks = ArrayList<Rect>()
        for (x in 0 until sheet.width()) {
            var first = sheet.height()
            var last = -1
            for (y in 0 until sheet.height()) if (Color.red(pixels[y * sheet.width() + x]) < 128) {
                first = minOf(first, y); last = y
            }
            if (last < 0) continue
            val column = sheet.left + x
            val mark = marks.lastOrNull()
            if (mark != null && mark.right == column) mark.union(column, sheet.top + first, column + 1, sheet.top + last + 1)
            else marks.add(Rect(column, sheet.top + first, column + 1, sheet.top + last + 1))
        }
        if (marks.size == count) return marks
        if (SystemClock.uptimeMillis() >= deadline) error("Expected $count visible marks; found $marks")
        SystemClock.sleep(40)
    } while (true)
}

internal fun RedrawCheck.checkOverview(): String {
    val app = targetContext.applicationContext as UiCheckApplication
    app.overviewTrial = true
    val dir = app.sketchDirectory()
    val file = dir.resolve(PrototypeCheckpoint.NAME)
    Files.deleteIfExists(file)
    val activity = freshSheet()
    StatusChanges(this, activity).use { it.await(R.string.new_sheet) }
    // Deliberately asymmetric in this trial only. Fitting the display, the whole View or an area
    // starting at (0,0) instead of the padded writable rectangle must not pass the pixel check.
    runOnMainSync { activity.findViewById<View>(R.id.sheet).setPadding(13, 17, 53, 61) }
    waitForIdleSync()
    val sheet = bounds(activity, R.id.sheet)
    val writable = Rect(sheet.left + 13, sheet.top + 17, sheet.right - 53, sheet.bottom - 61)
    val toolbar = bounds(activity, R.id.toolbar)
    val ui = EditorUi(this)
    fun overview(accessibilityClick: Boolean = false) {
        val label = targetContext.getString(R.string.overview)
        val node = ui.await(label) {
            (it.contentDescription ?: it.text)?.toString().equals(label, ignoreCase = true) &&
                it.isVisibleToUser && it.isClickable && it.isEnabled && it.className == "android.widget.Button"
        }
        val button = Rect().also(node::getBoundsInScreen)
        val target = (targetContext.resources.displayMetrics.density * 48).roundToInt()
        check(toolbar.contains(button) && button.bottom <= sheet.top && button.width() >= target && button.height() >= target) {
            "Unusable Overview target: $button in $toolbar"
        }
        if (accessibilityClick) check(node.performAction(Node.ACTION_CLICK)) else tap(button)
        waitForIdleSync()
    }
    fun undo() = ui.toolbarAction(activity, R.id.undo, R.string.undo)
    fun redo() = ui.toolbarAction(activity, R.id.redo, R.string.redo)
    fun edit(change: () -> Unit) = editAndSave(activity, change)
    fun stored() = checkNotNull(PrototypeCheckpoint.recover(dir)).snapshot()
    val at = grid(activity)
    val dot = at(2, 4)
    edit { contact(NIB, at(7, 3), at(7, 5)) } // ID 1: vertical line
    movePair(at(1, 8), at(3, 8), at(8, 8), at(10, 8))
    edit { contact(NIB, dot) } // ID 2: full-pressure dot left of world zero
    edit { contact(NIB, at(8, 7), at(10, 7), beforeLift = {
        overview(accessibilityClick = true) // Neither cancel the new line nor move ink under its nib.
        expect("Overview during nib contact", listOf(dot, at(8, 7)), emptyList())
    }) } // ID 3: horizontal line between the other marks
    edit { contact(NIB, at(1, 10)) } // An outlier which is NOT part of this Overview.
    edit(::undo)
    val baseline = stored()
    val order = baseline.strokes.map { it.id to it.samples }
    check(order.map { it.first } == listOf(1L, 2L, 3L) && order[1].second.first().x < 0)
    val before = Files.readAllBytes(file)
    check(before.contentEquals(exportedBytes(dir, baseline.revision)))

    val events = SheetEvents(activity)
    val rubber = Pointer(12, ERASER, dot)
    events.send(MotionEvent.ACTION_DOWN, rubber)
    overview(accessibilityClick = true)
    expect("Overview leaves the erase preview and its camera alone", listOf(at(9, 7)), listOf(dot))
    events.send(MotionEvent.ACTION_CANCEL, rubber)
    expect("canceled erase restores the dot", listOf(dot, at(9, 7)), emptyList())
    movePair(at(1, 8), at(3, 8), at(7, 8), at(11, 8)) // Pinch to 2× and pan, then leave all three behind.
    movePair(at(2, 9), at(4, 9), at(9, 9), at(11, 9))
    screenMarks(sheet, 0)
    overview() // Tap the actual button located by its accessible name.
    val marks = screenMarks(sheet, 3)
    val (round, horizontal, vertical) = marks
    check(abs(round.width() - round.height()) <= 1 && round.width() >= 3 &&
        horizontal.width() > 3 * horizontal.height() && vertical.height() > 3 * vertical.width()) { "Wrong marks: $marks" }
    val ink = Rect(round).apply { union(horizontal); union(vertical) }
    val margin = minOf(writable.width(), writable.height()) * 0.05
    // Width limits this scene. Allow two pixels for antialiasing and integer edge rounding.
    check(abs((ink.left - writable.left) - margin) <= 2 && abs((writable.right - ink.right) - margin) <= 2 &&
        ink.top - writable.top >= margin - 2 && writable.bottom - ink.bottom >= margin - 2 &&
        abs(ink.exactCenterY() - writable.exactCenterY()) <= 2) { "Paint $ink not fitted to $writable" }
    var savedWithRedo = false
    var redoInMenu = false
    runOnMainSync {
        val redoButton = activity.findViewById<View>(R.id.redo)
        redoInMenu = !redoButton.isShown
        savedWithRedo = app.session.acknowledged == baseline.revision && redoButton.isEnabled &&
            activity.findViewById<TextView>(R.id.status).text.toString() == targetContext.getString(R.string.saved)
    }
    check(savedWithRedo) { "Overview changed the save state or cleared Redo" }
    check(before.contentEquals(Files.readAllBytes(file)) && before.contentEquals(exportedBytes(dir, baseline.revision)))
    edit(::redo)
    val redone = stored()
    check(redone.revision == baseline.revision + 1 && redone.strokes.map { it.id } == listOf(1L, 2L, 3L, 4L))
    edit(::undo)
    val hit = Point(round.centerX(), round.centerY()) // From composed pixels, not the transform under test.
    val keep = listOf(horizontal, vertical).map { Point(it.centerX(), it.centerY()) }
    edit { contact(ERASER, hit) }
    expect("erase the fitted middle ID only", keep, listOf(hit))
    check(stored().strokes.map { it.id } == listOf(1L, 3L))
    edit(::undo)
    expect("Undo at the fitted camera", keep + hit, emptyList())
    check(stored().strokes.map { it.id to it.samples } == order)
    return "one-tap Overview of off-screen ink, fitted erase/ordered Undo and unchanged navigation-only saves " +
        "(writable=$writable, ink=$ink; Redo in ${if (redoInMenu) "More" else "row"})"
}
