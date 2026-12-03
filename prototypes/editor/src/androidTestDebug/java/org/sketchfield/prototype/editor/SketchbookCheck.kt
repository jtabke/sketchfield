package org.sketchfield.prototype.editor

import android.app.Activity
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.os.Process
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.widget.TextView
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.FutureTask
import kotlin.math.roundToInt

/** Test APK only. Launch the same list and named sheets a user does, with test-private storage. */
class SketchbookCheck : RedrawCheck() {
    private var phase: String? = null
    private val ui by lazy { EditorUi(this) }
    private val targetSize get() = (48 * targetContext.resources.displayMetrics.density).roundToInt()

    override fun onCreate(arguments: Bundle?) {
        phase = arguments?.getString("check")
        super.onCreate(arguments)
    }

    override fun onStart() {
        try {
            val result = when (phase) {
                "draw", "reopen" -> checkSketchbook(cold = phase == "reopen")
                "named-backup", "named-backup-reopen" -> checkNamedBackup(cold = phase == "named-backup-reopen")
                "backup-roundtrip", "backup-reopen" -> checkBackup(coldReopen = phase == "backup-reopen")
                else -> error("Unknown Sketchbook check")
            }
            finish(Activity.RESULT_OK, message("PASS: $result (pid=${Process.myPid()})"))
        } catch (e: Exception) {
            finish(Activity.RESULT_CANCELED, message("FAIL: ${(e.cause ?: e).stackTraceToString()}"))
        }
    }

    private fun checkSketchbook(cold: Boolean): String {
        val original = freshSheet()
        StatusChanges(this, original).use { it.await(R.string.new_sheet) }
        val list = openBook(original)
        if (!cold) {
            ui.await("empty Sketchbook") { it.text?.toString() == text(R.string.sketchbook_empty) }
            val first = create(FIRST)
            checkEditor(first, FIRST, R.string.new_sheet)
            val line = mark(first, first = true)
            drawWithPendingBack(first, line)
            expect("first sketch before return", listOf(line), listOf(mark(first, first = false)))
            returnToList(first, list)

            val second = create(SECOND)
            checkEditor(second, SECOND, R.string.new_sheet)
            val dot = mark(second, first = false)
            expect("second sketch starts blank", emptyList(), listOf(mark(second, first = true), dot))
            editAndSave(second) { contact(NIB, dot) }
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            ui.awaitEditor(list)
        }

        for ((title, first) in listOf(FIRST to true, SECOND to false)) {
            val editor = open(NamedEditorActivity::class.java) { selectTarget(title) }
            checkEditor(editor, title, R.string.saved)
            expect("${if (cold) "cold" else "warm"} $title",
                listOf(mark(editor, first)), listOf(mark(editor, !first)))
            returnToList(editor, list)
        }
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.awaitEditor(original)
        StatusChanges(this, original).use { it.await(R.string.new_sheet) }
        expect("original untouched by named sketches", emptyList(), listOf(mark(original, true), mark(original, false)))
        return if (cold) "cold list, titles and isolated ink on both sketches" else
            "create, draw, pending Back, Saved and reopen both named sketches"
    }

    private fun checkNamedBackup(cold: Boolean): String {
        val app = targetContext.applicationContext as UiCheckApplication
        val original = freshSheet()
        StatusChanges(this, original).use { it.await(R.string.new_sheet) }
        var list = openBook(original)
        awaitTarget(text(R.string.sketchbook_new))
        fun directory(editor: NamedEditorActivity) = app.sketchbook.publishedDirectory(main { checkNotNull(editor.namedSketch) })
        fun bytes(dir: Path) = Files.readAllBytes(dir.resolve(PrototypeCheckpoint.NAME))
        fun openNamed(title: String) = open(NamedEditorActivity::class.java) { selectTarget(title) }
        fun assertLaterInk(editor: NamedEditorActivity, copy: Boolean) {
            expect(if (copy) "restored copy edit" else "source later edit",
                listOf(mark(editor, true), laterDot(editor, copy)),
                listOf(mark(editor, false), laterDot(editor, !copy)))
        }

        if (cold) {
            for ((title, copy) in listOf(SOURCE to false, COPY to true)) {
                val editor = openNamed(title)
                checkEditor(editor, title, R.string.saved)
                verifyRevision(directory(editor), SELECTED + 1, 4, 1, 3)
                assertLaterInk(editor, copy)
                returnToList(editor, list)
            }
        } else {
            val first = create(SOURCE)
            checkEditor(first, SOURCE, R.string.new_sheet)
            ui.checkMenuItem(first, text(R.string.export_disabled), enabled = false)
            val line = mark(first, true)
            editAndSave(first) { contact(NIB, Point(line.x - 26, line.y), Point(line.x + 26, line.y), via = line) }
            editAndSave(first) { contact(NIB, mark(first, false)) }
            editAndSave(first) { ui.undo(first) }
            val sourceDir = directory(first)
            val selected = bytes(sourceDir)
            verifyRevision(sourceDir, SELECTED, 3, 1) // Undo did not unallocate ID 2.
            returnToList(first, list)

            val other = create(OTHER)
            checkEditor(other, OTHER, R.string.new_sheet)
            val dot = mark(other, false)
            repeat(3) { i -> editAndSave(other) { contact(NIB, Point(dot.x + 18 * i, dot.y)) } }
            val otherDir = directory(other)
            check(sourceDir != otherDir)
            val otherAtSameRevision = bytes(otherDir)
            verifyRevision(otherDir, SELECTED, 4, 1, 2, 3)
            check(!otherAtSameRevision.contentEquals(selected))
            returnToList(other, list)

            val source = openNamed(SOURCE)
            checkEditor(source, SOURCE, R.string.saved)
            ui.more(source)
            selectTarget(targetContext.getString(R.string.export_saved, SELECTED))
            ui.chooseTestRoot()
            val name = ui.filename(SELECTED)
            val recreated = open(NamedEditorActivity::class.java) {
                runOnMainSync { source.recreate() }
                ui.select("Save")
            }
            check(recreated !== source && directory(recreated) == sourceDir)
            ui.awaitBackupNotice(targetContext.getString(R.string.export_ok, SELECTED))
            ui.verifyPickedBytes(name, selected)
            editAndSave(recreated) { contact(NIB, laterDot(recreated, copy = false)) }
            val later = bytes(sourceDir)
            verifyRevision(sourceDir, SELECTED + 1, 4, 1, 3)
            check(!later.contentEquals(selected))
            assertLaterInk(recreated, copy = false)
            returnToList(recreated, list)

            fun slots() = Files.newDirectoryStream(sourceDir.parent).use { it.toSet() }
            val beforeRestore = slots()
            pickRestore(COPY)
            ui.cancelPicker(list)
            ui.awaitBackupNotice(text(R.string.picker_canceled))
            awaitTarget(text(R.string.sketchbook_new))
            check(slots() == beforeRestore && !hasText(uiAutomation.rootInActiveWindow, COPY))

            pickRestore(COPY)
            ui.chooseTestRoot()
            val beforeRecreation = list
            list = open(SketchbookActivity::class.java) {
                runOnMainSync { beforeRecreation.recreate() }
                ui.select(name)
            }
            check(list !== beforeRecreation) // The explicit name survived the open picker.
            ui.awaitBackupNotice(targetContext.getString(R.string.sketchbook_restore_ok, SELECTED, COPY))
            val copy = openNamed(COPY) // Successful restore leaves the list open, with a new row.
            checkEditor(copy, COPY, R.string.saved)
            val copyDir = directory(copy)
            check(copyDir !in beforeRestore && slots() == beforeRestore + setOf(copyDir))
            check(selected.contentEquals(bytes(copyDir))) { "Restore did not preserve the selected checkpoint bytes" }
            verifyRevision(copyDir, SELECTED, 3, 1)
            expect("restored selected ink", listOf(mark(copy, true)),
                listOf(mark(copy, false), laterDot(copy, false), laterDot(copy, true)))
            main { check(!copy.findViewById<View>(R.id.undo).isEnabled) }
            editAndSave(copy) { contact(NIB, laterDot(copy, copy = true)) }
            verifyRevision(copyDir, SELECTED + 1, 4, 1, 3)
            assertLaterInk(copy, copy = true)
            check(later.contentEquals(bytes(sourceDir)) && otherAtSameRevision.contentEquals(bytes(otherDir)))
            ui.verifyPickedBytes(name, selected)
            returnToList(copy, list)
        }

        check(Sheet.entries.none { Files.exists(app.sketchDirectory(it).resolve(PrototypeCheckpoint.NAME)) })
        return if (cold) "cold named source and restored copy at r4, next ID 4, independent ink" else
            "named Saved r3 backup and restore across picker recreation, exact bytes and next ID, no entry on cancel"
    }

    private fun verifyRevision(dir: Path, revision: Long, nextId: Long, vararg ids: Long) {
        val doc = checkNotNull(PrototypeCheckpoint.recover(dir)).snapshot()
        check(doc.revision == revision && doc.nextId == nextId && doc.strokes.map { it.id } == ids.toList()) {
            "Expected r$revision next ID $nextId and IDs ${ids.toList()}, got r${doc.revision} next ID ${doc.nextId} and IDs ${doc.strokes.map { it.id }}"
        }
    }

    private fun laterDot(activity: Activity, copy: Boolean) = bounds(activity, R.id.sheet).let {
        Point(it.left + if (copy) 225 else 105, it.top + 300)
    }

    private fun openBook(original: Activity) = open(SketchbookActivity::class.java) {
        ui.more(original)
        selectTarget(text(R.string.sketchbook))
    }

    private fun create(title: String): NamedEditorActivity {
        enterName(R.string.sketchbook_new, title)
        return open(NamedEditorActivity::class.java) { selectTarget(text(R.string.sketchbook_create)) }
    }

    private fun pickRestore(title: String) {
        enterName(R.string.sketchbook_restore, title)
        selectTarget(text(R.string.sketchbook_choose_file))
        ui.documents()
    }

    private fun enterName(action: Int, title: String) {
        selectTarget(text(action))
        val input = ui.await("name field") { it.className == "android.widget.EditText" && it.isVisibleToUser }
        check(input.performAction(Node.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, title)
        }))
    }

    private fun drawWithPendingBack(editor: NamedEditorActivity, mark: Point) {
        val status = main { editor.findViewById<TextView>(R.id.status) }
        var stayed = false
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun afterTextChanged(s: Editable?) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (s?.toString() != text(R.string.unsaved)) return
                // The real lift posted its capture. This callback tests the Back handler before
                // the main queue can dispatch that capture, with no fake writer or timing race.
                editor.onBackPressed()
                stayed = !editor.isFinishing
            }
        }
        runOnMainSync { status.addTextChangedListener(watcher) }
        try {
            StatusChanges(this, editor).use {
                contact(NIB, Point(mark.x - 26, mark.y), Point(mark.x + 26, mark.y), via = mark)
                it.await(R.string.unsaved)
                check(main { stayed }) { "Back abandoned a pending save" }
                it.await(R.string.saved)
            }
        } finally {
            runOnMainSync { status.removeTextChangedListener(watcher) }
        }
        sendStatus(0, message("Back stayed on $FIRST while capture was pending; then Saved"))
    }

    private fun returnToList(editor: NamedEditorActivity, list: SketchbookActivity) {
        ui.more(editor)
        val back = awaitTarget(text(R.string.sketchbook_return))
        check(listOf(R.string.restore_copy, R.string.open_copy, R.string.back_to_original).none {
            hasText(uiAutomation.rootInActiveWindow, text(it))
        }) { "Named editor exposed a different slot" }
        check(back.performAction(Node.ACTION_CLICK))
        ui.awaitEditor(list)
    }

    private fun checkEditor(editor: NamedEditorActivity, name: String, status: Int) {
        StatusChanges(this, editor).use { it.await(status) }
        main {
            val title = editor.findViewById<TextView>(R.id.sheet_title)
            check(title.text.toString() == editor.getString(R.string.sketchbook_editor_title, name, text(R.string.temporary_sketch)))
            val layout = checkNotNull(title.layout)
            check(layout.height <= title.height && layout.getLineEnd(layout.lineCount - 1) == title.length()) {
                "Clipped named toolbar title: ${title.text}"
            }
            val targets = listOf(R.id.undo, R.id.overview, R.id.more).map { editor.findViewById<View>(it) }
            check(targets.all { it.top == targets[0].top && it.width >= targetSize && it.height >= targetSize })
        }
        sendStatus(0, message("$name: visible test-only title, one action strip, ${text(status)}"))
    }

    private fun mark(activity: Activity, first: Boolean): Point {
        val box = bounds(activity, R.id.sheet)
        check(box.width() > 250 && box.height() > 250)
        return if (first) Point(box.left + 105, box.top + 100) else Point(box.left + 225, box.top + 200)
    }

    private fun <T : Activity> open(type: Class<T>, action: () -> Unit): T {
        val monitor = addMonitor(type.name, null, false)
        action()
        val activity = checkNotNull(type.cast(waitForMonitorWithTimeout(monitor, 8_000))) {
            "${type.simpleName} did not open"
        }
        ui.awaitEditor(activity)
        return activity
    }

    private fun selectTarget(label: String) = check(awaitTarget(label).performAction(Node.ACTION_CLICK))

    private fun awaitTarget(label: String): Node {
        // Opening a popup can expose a partially clipped accessibility node during its reveal.
        var target: Node? = null
        ui.await("$label (at least 48 dp)") { node ->
            if (!node.isVisibleToUser || !node.text?.toString().equals(label, ignoreCase = true)) return@await false
            var candidate: Node? = node
            while (candidate != null && !candidate.isClickable) candidate = candidate.parent
            if (candidate == null || !candidate.isEnabled || !candidate.isVisibleToUser) return@await false
            val box = Rect().also(candidate::getBoundsInScreen)
            if (box.width() < targetSize || box.height() < targetSize) return@await false
            target = candidate
            true
        }
        return checkNotNull(target)
    }

    private fun hasText(node: Node?, wanted: String): Boolean = node != null &&
        (node.text?.toString() == wanted || (0 until node.childCount).any { hasText(node.getChild(it), wanted) })

    private fun <T> main(block: () -> T): T = FutureTask { block() }.also(::runOnMainSync).get()
    private fun text(id: Int) = targetContext.getString(id)
    private fun message(text: String) = Bundle().apply { putString(REPORT_KEY_STREAMRESULT, "\n$text\n") }

    private companion object {
        const val FIRST = "Hinge / north"
        const val SECOND = "Bracket west"
        const val SOURCE = "Panel / east"
        const val OTHER = "Tray west"
        const val COPY = "Panel spare"
        const val SELECTED = 3L
    }
}
