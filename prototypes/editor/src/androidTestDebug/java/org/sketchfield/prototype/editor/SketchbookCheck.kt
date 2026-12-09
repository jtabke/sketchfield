package org.sketchfield.prototype.editor

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.os.Bundle
import android.os.Process
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.MotionEvent.TOOL_TYPE_FINGER as FINGER
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo as Node
import android.widget.TextView
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.InkColor
import org.sketchfield.prototype.checkpoint.Draft0
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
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
                "view-png" -> checkViewPng()
                "images", "images-reopen" -> checkImages(cold = phase == "images-reopen")
                "nib-tools" -> checkNibTools()
                "shape-tools" -> checkShapeTools()
                "brush-cut" -> checkBrushCut()
                "styles-colors" -> checkStylesAndColors()
                "live-surface" -> checkLiveSurface()
                "last-view", "last-view-reopen" -> checkLastView(cold = phase == "last-view-reopen")
                "rename", "rename-reopen" -> checkRename(cold = phase == "rename-reopen")
                "backup-roundtrip", "backup-reopen" -> checkBackup(coldReopen = phase == "backup-reopen")
                else -> error("Unknown Sketchbook check")
            }
            finish(Activity.RESULT_OK, message("PASS: $result (pid=${Process.myPid()})"))
        } catch (e: Exception) {
            finish(Activity.RESULT_CANCELED, message("FAIL: ${(e.cause ?: e).stackTraceToString()}"))
        }
    }

    private fun checkSketchbook(cold: Boolean): String {
        val list = openBook()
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
        val app = targetContext.applicationContext as EditorApplication
        check(Sheet.entries.none { Files.exists(app.sketchDirectory(it).resolve(PrototypeCheckpoint.NAME)) })
        return if (cold) "cold list, titles and isolated ink on both sketches" else
            "create, draw, pending Back, Saved and reopen both named sketches"
    }

    /** Requires a real AndroidX front buffer. A working legacy fallback is not a pass here. */
    private fun checkLiveSurface(): String {
        val list = openBook()
        val title = "Ink surface"
        val editor = create(title)
        checkEditor(editor, title, R.string.new_sheet)
        check(entry(editor).storage == Sketchbook.Storage.SQLITE)
        val sheet = main { editor.findViewById<EditorSheet>(R.id.sheet) }
        val front = main { checkNotNull(sheet.page.front) }
        fun ready() {
            val end = android.os.SystemClock.uptimeMillis() + 4000
            while (!main { front.ready } && android.os.SystemClock.uptimeMillis() < end) Thread.sleep(16)
            check(main { front.ready }) { "No ready AndroidX surface" }
        }
        ready()
        val box = bounds(editor, R.id.sheet)
        fun p(x: Int, y: Int, pressure: Float) = Pointer(3, NIB, Point(box.left + x, box.top + y), pressure)
        val a = p(60, 90, 0.5f) // Radius two: the sampled pixel is inside the antialiased rim.
        val b = p(160, 90, 1f)
        val c = p(160, 170, 0.5f)
        val d = p(230, 170, 0.25f)
        val other = p(240, 280, 1f)
        val events = SheetEvents(editor)
        events.send(MotionEvent.ACTION_DOWN, a)
        expect("front dot before lift", listOf(a.p), listOf(b.p))
        val replay = main { check(front.active); sheet.sceneDraws }
        val downBatch = main { front.submitted }
        events.send(MotionEvent.ACTION_MOVE, b, batchEnd = arrayOf(c))
        val thickEdge = Point(box.left + 100, a.p.y - 2)
        expect("front history and pressure", listOf(a.p, b.p, c.p, thickEdge),
            listOf(Point(thickEdge.x, thickEdge.y - 2), d.p))
        check(main { front.active && front.submitted == downBatch + 1 && sheet.sceneDraws == replay &&
            sheet.page.document?.strokeCount == 0 }) { "MOVE replayed the sheet or bypassed the front" }

        // Start a new contact immediately after UP; cancel it without publishing a second edit.
        main {
            sheet.setOnTouchListener { _, up ->
                check(up.actionMasked == MotionEvent.ACTION_UP)
                sheet.setOnTouchListener(null)
                sheet.onTouchEvent(up)
                // Same main-thread turn: no window frame can have covered the old front yet.
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL)) {
                    val props = MotionEvent.PointerProperties().apply { id = 3; toolType = NIB }
                    val pos = MotionEvent.PointerCoords().apply {
                        x = (other.p.x - box.left).toFloat(); y = (other.p.y - box.top).toFloat()
                        pressure = other.pressure
                    }
                    val next = MotionEvent.obtain(up.eventTime, up.eventTime, action, 1, arrayOf(props),
                        arrayOf(pos), 0, 0, 1f, 1f, up.deviceId, 0, up.source, 0)
                    try { sheet.dispatchTouchEvent(next) } finally { next.recycle() }
                    check(!front.active && sheet.page.hasPenContact == (action == MotionEvent.ACTION_DOWN))
                }
                true
            }
        }
        editAndSave(editor) { events.send(MotionEvent.ACTION_UP, d) }
        val stored = verifyRevision(editor, 1, 2, 1)
        val samples = stored.strokes.single().samples
        check(samples.size == 4 && samples.zip(listOf(a, b, c, d)).all { (s, offered) ->
            s.x == (offered.p.x - box.left).toDouble() && s.y == (offered.p.y - box.top).toDouble() &&
                s.pressure == offered.pressure
        })
        expect("UP uses final vectors", listOf(a.p, c.p, d.p, thickEdge), listOf(other.p))
        ready()
        events.send(MotionEvent.ACTION_DOWN, other)
        expect("new independent front", listOf(other.p, d.p), emptyList())
        val withInk = main { check(front.active); sheet.sceneDraws }
        val tail = p(300, 280, 1f)
        events.send(MotionEvent.ACTION_MOVE, tail)
        expect("new segment over saved sheet", listOf(other.p, tail.p, d.p), emptyList())
        check(main { front.active && sheet.sceneDraws == withInk })
        events.send(MotionEvent.ACTION_CANCEL, tail)
        expect("cancel retired front", listOf(d.p), listOf(other.p, tail.p))

        ready()
        events.send(MotionEvent.ACTION_DOWN, other)
        check(main { front.active })
        val surface = main { (sheet.parent as android.view.ViewGroup).getChildAt(0) as android.view.SurfaceView }
        main { surface.visibility = View.INVISIBLE }
        events.send(MotionEvent.ACTION_MOVE, p(290, 280, 1f))
        expect("surface lost: retained View draft", listOf(other.p, Point(box.left + 270, other.p.y), d.p), emptyList())
        check(main { !front.active && sheet.page.hasPenContact })
        main { editor.findViewById<View>(R.id.more).performClick() }
        check(main { !sheet.page.hasPenContact })
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        main { surface.visibility = View.VISIBLE }
        ready()
        expect("menu discarded interrupted draft", listOf(d.p), listOf(other.p))

        val delta = 48
        movePair(Point(box.left + 80, box.top + 300), Point(box.left + 180, box.top + 300),
            Point(box.left + 80 + delta, box.top + 300), Point(box.left + 180 + delta, box.top + 300))
        val moved = Point(c.p.x + delta, c.p.y)
        expect("pan after lift", listOf(moved), listOf(a.p))
        movePair(Point(moved.x - 30, moved.y), Point(moved.x + 30, moved.y),
            Point(moved.x - 60, moved.y), Point(moved.x + 60, moved.y))
        check(main { sheet.page.camera.scale == 2.0 })
        ready()
        events.send(MotionEvent.ACTION_DOWN, other)
        expect("zoomed front matches 6px radius", listOf(Point(other.p.x + 4, other.p.y), moved),
            listOf(Point(other.p.x + 7, other.p.y)))
        check(main { front.active })
        events.send(MotionEvent.ACTION_CANCEL, other)
        ui.checkRedo(editor, enabled = false)
        editAndSave(editor) { tap(bounds(editor, R.id.undo)) }
        expect("Undo", emptyList(), listOf(moved))
        ui.checkRedo(editor, enabled = true)
        editAndSave(editor) { ui.redo(editor) }
        expect("Redo", listOf(moved), listOf(a.p))
        ui.checkRedo(editor, enabled = false)
        returnToList(editor, list)
        val reopen = open(NamedEditorActivity::class.java) { selectTarget(title) }
        check(verifyRevision(reopen, 3, 2, 1).strokes.single().samples == samples)
        expect("Saved SQLite reopen", listOf(moved), listOf(a.p))
        returnToList(reopen, list)
        return "real AndroidX draft (dot + batched MOVE), zero sheet replays on MOVE, exact four-sample lift, recontact/cancel, pan/Undo/Redo/Saved/reopen"
    }

    private fun checkRename(cold: Boolean): String {
        val app = targetContext.applicationContext as UiCheckApplication
        val list = openBook()
        val records = Files.createDirectories(app.noBackupFilesDir.toPath().resolve("rename-check"))
        val fixtures = listOf(RENAME_FROM to records.resolve("source"), RENAME_OTHER to records.resolve("other"))
        val files = listOf(Sketchbook.Storage.SQLITE.dataFile, "last-view")
        fun directory(editor: NamedEditorActivity) = app.sketchbook.publishedDirectory(main { checkNotNull(editor.namedSketch) })
        fun page(editor: NamedEditorActivity) = editor.findViewById<EditorSheet>(R.id.sheet).page
        fun checkpoint(dir: Path) = Files.readAllBytes(dir.resolve(PrototypeCheckpoint.NAME))
        fun checkFiles(dir: Path, before: Path, title: String) {
            check(Files.readAllLines(before.resolve("id")).single() == dir.fileName.toString()) { "Changed sketch ID for $title" }
            check(Files.readAllLines(dir.resolve(Sketchbook.Storage.SQLITE.titleFile)).single() == title)
            for (file in files) {
                check(Files.readAllBytes(before.resolve(file)).contentEquals(Files.readAllBytes(dir.resolve(file)))) {
                    "Rename changed $file for $title"
                }
            }
        }
        fun openTarget(title: String) = awaitTarget(title).also {
            check(it.contentDescription?.toString() == targetContext.getString(R.string.sketchbook_open_action, title))
        }

        if (!cold) {
            val dirs = fixtures.map { (title, before) ->
                val isSource = title == RENAME_FROM
                val editor = create(title)
                checkEditor(editor, title, R.string.new_sheet)
                val point = mark(editor, first = isSource)
                editAndSave(editor) { contact(NIB, point) }
                if (isSource) {
                    movePair(Point(point.x - 40, point.y), Point(point.x + 40, point.y),
                        Point(point.x - 80, point.y + 30), Point(point.x + 80, point.y + 30))
                    check(main { page(editor).camera.scale == 2.0 })
                }
                val dir = directory(editor)
                val selected = verifyRevision(editor, 1, 2, 1)
                returnToList(editor, list)
                awaitTarget(title) // Queued after the deliberate return's view write and close.
                Files.createDirectory(before)
                Files.write(before.resolve("id"), dir.fileName.toString().toByteArray())
                Files.write(before.resolve(PrototypeCheckpoint.NAME), portableBytes(selected))
                for (file in files) Files.copy(dir.resolve(file), before.resolve(file))
                dir
            }
            val (source, other) = dirs
            check(source != other && !checkpoint(fixtures[0].second).contentEquals(checkpoint(fixtures[1].second)))
            fun slots() = Files.newDirectoryStream(source.parent).use { it.toSet() }
            val beforeRename = slots()
            fun editTitle(name: String) {
                val openBox = Rect().also(openTarget(RENAME_FROM)::getBoundsInScreen)
                val action = targetContext.getString(R.string.sketchbook_row_actions, RENAME_FROM)
                val actions = awaitTarget(action, description = true)
                val actionsBox = Rect().also(actions::getBoundsInScreen)
                check(!Rect.intersects(openBox, actionsBox)) { "Open and row actions overlap" }
                tap(actionsBox)
                selectTarget(text(R.string.sketchbook_rename))
                val input = nameField()
                check(input.text?.toString() == RENAME_FROM) { "Rename did not prefill the current title" }
                setName(input, name)
            }

            editTitle("Discard this name")
            selectTarget(text(android.R.string.cancel))
            ui.awaitEditor(list)
            openTarget(RENAME_FROM)
            check(slots() == beforeRename)
            fixtures.zip(dirs).forEach { (fixture, dir) -> checkFiles(dir, fixture.second, fixture.first) }

            editTitle("  $RENAME_TO  ") // Same trimming rules as New and Restore.
            selectTarget(text(R.string.sketchbook_rename))
            openTarget(RENAME_TO)
            check(slots() == beforeRename) { "Rename created a sketch directory" }
        }

        awaitTarget(RENAME_TO)
        check(!hasText(uiAutomation.rootInActiveWindow, RENAME_FROM))
        for ((oldTitle, before) in fixtures) {
            val title = if (oldTitle == RENAME_FROM) RENAME_TO else oldTitle
            val editor = open(NamedEditorActivity::class.java) { tap(Rect().also(openTarget(title)::getBoundsInScreen)) }
            checkEditor(editor, title, R.string.saved)
            val dir = directory(editor)
            checkFiles(dir, before, title)
            val view = ByteBuffer.wrap(Files.readAllBytes(before.resolve("last-view")))
            val center = main { checkNotNull(page(editor).captureCenter()) }
            check(center.x == view.double && center.y == view.double && center.scale == view.double) { "Changed view for $title" }
            val mark = main { checkNotNull(page(editor).document)[0].samples.first() }
            val box = bounds(editor, R.id.sheet)
            val region = main { checkNotNull(page(editor).captureView()) }
            val point = Point(box.left + ((mark.x - region.left) * region.scale).roundToInt(),
                box.top + ((mark.y - region.top) * region.scale).roundToInt())
            expect("$title at remembered view", listOf(point), emptyList())

            if (cold && title == RENAME_TO) {
                ui.more(editor)
                selectTarget(targetContext.getString(R.string.export_saved, 1L))
                ui.chooseTestRoot()
                val filename = ui.filename(1)
                ui.select("Save")
                ui.awaitBackupNotice(targetContext.getString(R.string.export_ok, 1L))
                ui.verifyPickedBytes(filename, checkpoint(before))
                checkFiles(dir, before, title)
            }
            returnToList(editor, list)
        }
        check(Sheet.entries.none { Files.exists(app.sketchDirectory(it).resolve(PrototypeCheckpoint.NAME)) })
        return if (cold) "renamed sketch reopened cold with same ID, view and database; exact Saved backup and other sketch intact" else
            "separate Open and Rename targets; prefill, Cancel unchanged, renamed title with same ID, view and database"
    }

    private fun checkLastView(cold: Boolean): String {
        val app = targetContext.applicationContext as UiCheckApplication
        val list = openBook()
        val records = Files.createDirectories(app.noBackupFilesDir.toPath().resolve("last-view-check"))
        val titles = listOf("Far detail" to 1, "Near detail" to -1)
        fun page(editor: NamedEditorActivity) = editor.findViewById<EditorSheet>(R.id.sheet).page
        fun region(editor: NamedEditorActivity) = main { checkNotNull(page(editor).captureView()) }
        fun openNamed(title: String) = open(NamedEditorActivity::class.java) { selectTarget(title) }
        fun assertOrigin(editor: NamedEditorActivity) = with(region(editor)) {
            check(left == 0.0 && top == 0.0 && scale == 1.0) { "Unexpected starting view: $this" }
        }
        fun assertNoHistory(editor: NamedEditorActivity) = main {
            val doc = checkNotNull(page(editor).document)
            check(doc.revision == 1L && !doc.canUndo && !doc.canRedo)
        }

        if (!cold) for ((title, direction) in titles) {
            val editor = create(title)
            checkEditor(editor, title, R.string.new_sheet)
            assertOrigin(editor)
            val box = bounds(editor, R.id.sheet)
            val mark = Point(box.centerX(), box.centerY())
            val events = SheetEvents(editor) // Keep the pair's endpoints exact despite input resampling.
            fun pair(from: Point, to: Point, nextGap: Int = 40) {
                val a = Pointer(7, FINGER, Point(from.x - 40, from.y))
                val b = Pointer(9, FINGER, Point(from.x + 40, from.y))
                val nextA = a.copy(p = Point(to.x - nextGap, to.y))
                val nextB = b.copy(p = Point(to.x + nextGap, to.y))
                val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
                events.send(MotionEvent.ACTION_DOWN, a)
                events.send(MotionEvent.ACTION_POINTER_DOWN or second, a, b)
                events.send(MotionEvent.ACTION_MOVE, nextA, nextB)
                events.send(MotionEvent.ACTION_POINTER_UP or second, nextA, nextB)
                events.send(MotionEvent.ACTION_UP, nextA)
            }
            val dx = direction * (box.width() / 4)
            val dy = direction * (box.height() / 4)
            repeat(3) { pair(Point(mark.x + dx, mark.y + dy), Point(mark.x - dx, mark.y - dy)) }
            pair(mark, mark, if (direction > 0) 80 else 160)
            with(region(editor)) {
                check(if (direction > 0) scale == 2.0 && left > width else scale == 4.0 && left + width / scale < 0) {
                    "Expected $title to be off origin at non-default zoom; got $this"
                }
            }
            editAndSave(editor) { contact(NIB, mark) }
            val selected = portableBytes(verifyRevision(editor, 1, 2, 1))
            val shifted = Point(mark.x + 32, mark.y)
            StatusChanges(this, editor).use {
                it.await(R.string.saved)
                pair(mark, shifted)
                expect("$title after pan of Saved ink", listOf(shifted), listOf(mark))
                it.expectQuiet()
            }
            main {
                val doc = checkNotNull(page(editor).document)
                check(doc.revision == 1L && doc.canUndo && !doc.canRedo)
            }
            check(selected.contentEquals(portableBytes(saved(editor))))
            val view = region(editor)
            // Test-only baseline, captured without reading the local view file.
            Files.write(records.resolve("$title-region"), with(view) {
                "$width $height $left $top $scale".toByteArray(Charsets.UTF_8)
            })
            Files.write(records.resolve("$title-checkpoint"), selected)
            if (direction > 0) returnToList(editor, list) else {
                sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                ui.awaitEditor(list)
            }
        }

        var backup: String? = null
        for ((title, direction) in titles) {
            val (width, height, left, top, scale) = Files.readAllLines(records.resolve("$title-region"))
                .single().split(' ').map(String::toDouble)
            val selected = Files.readAllBytes(records.resolve("$title-checkpoint"))
            val editor = openNamed(title)
            checkEditor(editor, title, R.string.saved)
            val box = bounds(editor, R.id.sheet)
            val expected = ViewPng.Region(box.width(), box.height(),
                left + (width - box.width()) / (2 * scale), top + (height - box.height()) / (2 * scale), scale)
            check(region(editor) == expected) { "Expected $expected for $title, got ${region(editor)}" }
            val saved = saved(editor)
            check(selected.contentEquals(portableBytes(saved)))
            assertNoHistory(editor)
            val mark = saved.strokes.single().samples.first()
            val point = Point(box.left + ((mark.x - expected.left) * scale).roundToInt(),
                box.top + ((mark.y - expected.top) * scale).roundToInt())
            expect("$title ${width.toInt()}×${height.toInt()} → ${box.width()}×${box.height()} at ${scale}×",
                listOf(point), listOf(Point(box.centerX(), box.centerY())))

            if (!cold && direction > 0) {
                ui.more(editor)
                selectTarget(targetContext.getString(R.string.export_saved, 1L))
                ui.chooseTestRoot()
                val name = ui.filename(1)
                ui.select("Save")
                ui.awaitBackupNotice(targetContext.getString(R.string.export_ok, 1L))
                ui.verifyPickedBytes(name, selected)
                check(selected.contentEquals(portableBytes(saved(editor))))
                assertNoHistory(editor)
                backup = name
            }
            returnToList(editor, list)
        }
        backup?.let { name ->
            pickRestore("Far copy")
            ui.chooseTestRoot()
            ui.select(name)
            ui.awaitBackupNotice(targetContext.getString(R.string.sketchbook_restore_ok, 1L, "Far copy"))
            val copy = openNamed("Far copy")
            checkEditor(copy, "Far copy", R.string.saved)
            assertOrigin(copy)
            val box = bounds(copy, R.id.sheet)
            val center = Point(box.centerX(), box.centerY())
            expect("copy does not inherit the off-origin view", emptyList(), listOf(center))
            StatusChanges(this, copy).use {
                it.await(R.string.saved)
                ui.more(copy)
                selectTarget(text(R.string.overview))
                ui.awaitEditor(copy)
                expect("Overview finds the copy's off-origin ink", listOf(center), emptyList())
                it.expectQuiet()
            }
            check(Files.readAllBytes(records.resolve("Far detail-checkpoint")).contentEquals(portableBytes(saved(copy))))
            assertNoHistory(copy)
            returnToList(copy, list)
        }
        return if (cold) "cold per-sketch center, zoom and visible ink with exact checkpoint bytes" else
            "independent named views after Back/More, unchanged ink and backup, default restored copy and Overview"
    }

    private fun checkNamedBackup(cold: Boolean): String {
        val app = targetContext.applicationContext as EditorApplication
        val records = app.noBackupFilesDir.toPath().resolve("named-backup-check")
        val legacy = Sketchbook.Entry(UUID.fromString("15818280-5cd3-4d15-9ce8-bc4f37a338f2"), "Legacy bracket", Sketchbook.Storage.CHECKPOINT)
        val legacyDir = app.noBackupFilesDir.toPath().resolve("sketchbook-preview").resolve(legacy.id.toString())
        val legacyData = StrokeDocument().apply { addStroke(listOf(StrokeSample(85.0, 135.0, 42, 1f))) }.snapshot()
        if (!cold) {
            Files.createDirectories(records)
            Files.createDirectories(legacyDir)
            PrototypeCheckpoint.save(legacyDir, null, legacyData)
            Files.write(legacyDir.resolve(legacy.storage.titleFile), legacy.title.toByteArray())
        }
        val testInk = Sheet.entries.associateWith { slot ->
            val dot = if (slot == Sheet.ORIGINAL) StrokeSample(105.0, 100.0, 42, 1f)
                else StrokeSample(225.0, 200.0, 43, 1f)
            StrokeDocument().apply { addStroke(listOf(dot)) }.snapshot()
        }
        val testFiles = testInk.mapValues { (slot, ink) ->
            val dir = app.sketchDirectory(slot)
            if (!cold) PrototypeCheckpoint.save(Files.createDirectories(dir), null, ink)
            dir.resolve(PrototypeCheckpoint.NAME)
        }
        val testFileTimes = testFiles.mapValues { Files.getLastModifiedTime(it.value) }
        fun checkTestFiles() {
            for ((slot, file) in testFiles) {
                check(Files.readAllBytes(file).contentEquals(portableBytes(testInk.getValue(slot))) &&
                    Files.getLastModifiedTime(file) == testFileTimes.getValue(slot)) { "$slot test checkpoint changed" }
            }
        }

        var list = openBook()
        awaitTarget(text(R.string.sketchbook_new), description = true)
        checkTestFiles()
        sendStatus(0, message("The only launcher opens Sketchbook as the task root; test checkpoints untouched"))
        fun openNamed(title: String) = open(NamedEditorActivity::class.java) { selectTarget(title) }
        fun sqliteEntry(editor: NamedEditorActivity) = entry(editor).also { entry ->
            check(entry.storage == Sketchbook.Storage.SQLITE)
            val dir = app.sketchbook.publishedDirectory(entry)
            check(Files.isRegularFile(dir.resolve(entry.storage.dataFile)) && Files.notExists(dir.resolve(PrototypeCheckpoint.NAME)))
        }
        fun recordsFor(label: String, editor: NamedEditorActivity, snapshot: StrokeDocument.Snapshot) {
            Files.write(records.resolve("$label-id"), sqliteEntry(editor).id.toString().toByteArray())
            Files.write(records.resolve("$label-ink"), portableBytes(snapshot))
        }
        fun checkRecorded(label: String, editor: NamedEditorActivity, snapshot: StrokeDocument.Snapshot) {
            check(Files.readAllLines(records.resolve("$label-id")).single() == sqliteEntry(editor).id.toString())
            check(Files.readAllBytes(records.resolve("$label-ink")).contentEquals(portableBytes(snapshot)))
        }
        fun assertLaterInk(editor: NamedEditorActivity, copy: Boolean) {
            expect(if (copy) "restored SQLite copy edit" else "SQLite source later edit",
                listOf(mark(editor, true), mark(editor, false), laterDot(editor, copy)),
                listOf(laterDot(editor, !copy)))
        }

        val old = openNamed(legacy.title)
        check(entry(old) == legacy)
        checkEditor(old, legacy.title, R.string.saved)
        check(portableBytes(verifyRevision(old, 1, 2, 1)).contentEquals(portableBytes(legacyData)))
        returnToList(old, list)
        check(Files.readAllBytes(legacyDir.resolve(PrototypeCheckpoint.NAME)).contentEquals(portableBytes(legacyData)))
        check(Files.readAllLines(legacyDir.resolve(legacy.storage.titleFile)).single() == legacy.title)
        check(Files.notExists(legacyDir.resolve(Sketchbook.Storage.SQLITE.dataFile)))
        sendStatus(0, message("Published legacy checkpoint opened without changing its title or bytes"))

        if (cold) {
            for ((title, label) in listOf(SOURCE to "source", COPY to "copy", OTHER to "other")) {
                val editor = openNamed(title)
                checkEditor(editor, title, R.string.saved)
                val snap = if (title == OTHER) verifyRevision(editor, SELECTED, SELECTED + 1, *(1..SELECTED).toList().toLongArray())
                    else verifyRevision(editor, SELECTED + 1, 4, 1, 2, 3)
                checkRecorded(label, editor, snap)
                if (title != OTHER) assertLaterInk(editor, copy = title == COPY)
                returnToList(editor, list)
            }
        } else {
            val draft = "Panel draft"
            val first = create(draft)
            checkEditor(first, draft, R.string.new_sheet)
            ui.checkMenuItem(first, text(R.string.export_disabled), enabled = false)
            val initialEntry = sqliteEntry(first)
            val line = mark(first, true)
            val dot = mark(first, false)
            editAndSave(first) { contact(NIB, Point(line.x - 26, line.y), Point(line.x + 26, line.y), via = line) }
            verifyRevision(first, 1, 2, 1)
            editAndSave(first) { contact(NIB, dot) }
            val drawn = verifyRevision(first, 2, 3, 1, 2).strokes.map { it.id to it.samples }
            tap(bounds(first, R.id.drawing_tool))
            selectTarget(text(R.string.sketchbook_eraser))
            ui.awaitEditor(first)
            editAndSave(first) { contact(NIB, line, dot) } // One ordinary-nib sweep removes both.
            verifyRevision(first, 3, 3)
            editAndSave(first) { ui.undo(first) }
            check(verifyRevision(first, 4, 3, 1, 2).strokes.map { it.id to it.samples } == drawn)
            editAndSave(first) { ui.redo(first) }
            verifyRevision(first, 5, 3)
            editAndSave(first) { ui.undo(first) }
            val selected = verifyRevision(first, SELECTED, 3, 1, 2).also {
                check(it.strokes.map { row -> row.id to row.samples } == drawn)
            }.let(::portableBytes)
            check(uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            ui.await("Home") { it.packageName?.toString() != targetContext.packageName }
            launchFromIcon()
            ui.awaitEditor(first) // The launcher resumes the open editor, not a new list.
            sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            ui.awaitEditor(list)
            val rowActions = targetContext.getString(R.string.sketchbook_row_actions, draft)
            check(awaitTarget(rowActions, description = true).performAction(Node.ACTION_CLICK))
            selectTarget(text(R.string.sketchbook_rename))
            val input = nameField()
            check(input.text?.toString() == draft)
            setName(input, SOURCE)
            selectTarget(text(R.string.sketchbook_rename))
            awaitTarget(SOURCE)

            val other = create(OTHER)
            checkEditor(other, OTHER, R.string.new_sheet)
            val otherEntry = sqliteEntry(other)
            check(otherEntry.id != initialEntry.id)
            val otherBox = bounds(other, R.id.sheet)
            repeat(SELECTED.toInt()) { i -> editAndSave(other) { contact(NIB, Point(otherBox.centerX() + 18 * i, otherBox.top + 135)) } }
            val distinct = verifyRevision(other, SELECTED, SELECTED + 1, *(1..SELECTED).toList().toLongArray())
            val otherBytes = portableBytes(distinct)
            check(!otherBytes.contentEquals(selected))
            recordsFor("other", other, distinct)
            returnToList(other, list)

            val source = openNamed(SOURCE)
            checkEditor(source, SOURCE, R.string.saved)
            val sourceEntry = sqliteEntry(source)
            check(sourceEntry == initialEntry.copy(title = SOURCE))
            val sourceDir = app.sketchbook.publishedDirectory(sourceEntry)
            check(selected.contentEquals(portableBytes(saved(source))))
            checkNamedPng(source, SELECTED)
            ui.awaitEditor(source)
            // The test provider lists its last creation. Leave the backup, not the PNG, there for Restore.
            ui.more(source)
            selectTarget(targetContext.getString(R.string.export_saved, SELECTED))
            ui.chooseTestRoot()
            val name = ui.filename(SELECTED)
            val recreated = open(NamedEditorActivity::class.java) {
                runOnMainSync { source.recreate() }
                ui.select("Save")
            }
            check(recreated !== source && sqliteEntry(recreated) == sourceEntry)
            ui.awaitBackupNotice(targetContext.getString(R.string.export_ok, SELECTED))
            ui.verifyPickedBytes(name, selected)
            check(selected.contentEquals(portableBytes(saved(recreated))))

            editAndSave(recreated) { contact(NIB, laterDot(recreated, copy = false)) }
            val newer = verifyRevision(recreated, SELECTED + 1, 4, 1, 2, 3)
            val later = portableBytes(newer)
            check(!later.contentEquals(selected))
            recordsFor("source", recreated, newer)
            assertLaterInk(recreated, copy = false)
            returnToList(recreated, list)

            fun slots() = Files.newDirectoryStream(sourceDir.parent).use { it.toSet() }
            val beforeRestore = slots()
            pickRestore(COPY)
            ui.cancelPicker(list)
            ui.awaitBackupNotice(text(R.string.picker_canceled))
            awaitTarget(text(R.string.sketchbook_new), description = true)
            check(slots() == beforeRestore && !hasText(uiAutomation.rootInActiveWindow, COPY))

            pickRestore(COPY)
            ui.chooseTestRoot()
            val beforeRecreation = list
            list = open(SketchbookActivity::class.java) {
                runOnMainSync { beforeRecreation.recreate() }
                ui.select(name)
            }
            check(list !== beforeRecreation)
            ui.awaitBackupNotice(targetContext.getString(R.string.sketchbook_restore_ok, SELECTED, COPY))
            val copy = openNamed(COPY)
            checkEditor(copy, COPY, R.string.saved)
            val copyEntry = sqliteEntry(copy)
            val copyDir = app.sketchbook.publishedDirectory(copyEntry)
            check(copyDir !in beforeRestore && slots() == beforeRestore + setOf(copyDir))
            check(selected.contentEquals(portableBytes(verifyRevision(copy, SELECTED, 3, 1, 2))))
            expect("restored Saved SQLite ink", listOf(mark(copy, true), mark(copy, false)),
                listOf(laterDot(copy, false), laterDot(copy, true)))
            main { check(!copy.findViewById<View>(R.id.undo).isEnabled) }
            editAndSave(copy) { contact(NIB, laterDot(copy, copy = true)) }
            recordsFor("copy", copy, verifyRevision(copy, SELECTED + 1, 4, 1, 2, 3))
            assertLaterInk(copy, copy = true)
            check(later.contentEquals(portableBytes(saved(sourceEntry, SELECTED + 1))))
            check(otherBytes.contentEquals(portableBytes(saved(otherEntry, SELECTED))))
            ui.verifyPickedBytes(name, selected)
            returnToList(copy, list)
        }

        if (cold) visitTestSheets(list)
        checkTestFiles()
        return if (cold) "cold launcher, exact Saved SQLite and legacy ink; explicit test-sheet round trip, unchanged checkpoints" else
            "SQLite New, launcher resume and Back, erase/Undo/Redo, Rename and switch; exact Saved r6 backup and PNG; Restore as new independent SQLite"
    }

    private fun visitTestSheets(list: SketchbookActivity) {
        val original = open(EditorActivity::class.java) {
            ui.more(list)
            selectTarget(text(R.string.sketchbook_open_original))
        }
        StatusChanges(this, original).use { it.await(R.string.saved) }
        expect("original test sheet", listOf(mark(original, true)), listOf(mark(original, false)))
        val recovered = open(RecoveredActivity::class.java) {
            ui.more(original)
            val copy = awaitTarget(text(R.string.open_copy))
            check(!hasText(uiAutomation.rootInActiveWindow, text(R.string.sketchbook))) {
                "Original test sheet must return to its caller, not open another list"
            }
            check(copy.performAction(Node.ACTION_CLICK))
        }
        StatusChanges(this, recovered).use { it.await(R.string.saved) }
        expect("recovered test sheet", listOf(mark(recovered, false)), listOf(mark(recovered, true)))
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.awaitEditor(original)
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        ui.awaitEditor(list)
    }

    private fun checkImages(cold: Boolean): String {
        val list = openBook()
        val title = "Image markup"
        val duplicate = "Image duplicate"
        val restored = "Image restore"
        val app = targetContext.applicationContext as EditorApplication
        val records = app.noBackupFilesDir.resolve("image-check-record")
        fun openSketch(name: String) = open(NamedEditorActivity::class.java) { selectTarget(name) }
        fun more(editor: Activity, action: Int) { ui.more(editor); selectTarget(text(action)) }
        fun waitSaved(editor: Activity) = StatusChanges(this, editor).use { it.await(R.string.saved) }
        fun verify(snapshot: StrokeDocument.Snapshot) {
            val image = snapshot.images.single()
            check(image.layerId == snapshot.layers.last().id)
            check(snapshot.strokes.single().samples.isNotEmpty() && snapshot.strokes.single().layerId == image.layerId)
            check(portableBytes(snapshot).contentEquals(records.readBytes()))
        }
        if (cold) {
            for (name in listOf(title, duplicate, restored)) {
                val editor = openSketch(name)
                checkEditor(editor, name, R.string.saved)
                verify(saved(editor))
                val box = bounds(editor, R.id.sheet)
                expect("editable annotation after cold reopen", listOf(Point(box.centerX(), box.centerY())), emptyList())
                returnToList(editor, list)
            }
            return "cold reopen of source, duplicate and restored image with exact editable ink and raster"
        }

        // Reuse the existing disposable DocumentsUI provider; no access to the user's Downloads.
        val seed = create("Raster source")
        editAndSave(seed) { contact(NIB, mark(seed, true)) }
        more(seed, R.string.export_view_png)
        ui.chooseTestRoot()
        val sourceName = ui.filename(1, ".png")
        ui.select("Save")
        ui.awaitBackupNotice(targetContext.getString(R.string.png_export_ok, 1))
        val resolver = targetContext.contentResolver
        val uri = ui.pickedUri(sourceName)
        val raster = Bitmap.createBitmap(100, 60, Bitmap.Config.ARGB_8888)
        raster.eraseColor(Color.CYAN)
        checkNotNull(resolver.openOutputStream(uri, "wt")).use { check(raster.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        raster.recycle()
        returnToList(seed, list)

        val editor = create(title)
        val page = main { page(editor) }
        val box = bounds(editor, R.id.sheet)
        val center = Point(box.centerX(), box.centerY())
        editAndSave(editor) { main { page.commitEdit { it.addLayer("Photo and ink") } } }
        val target = main { checkNotNull(page.document).activeLayerId }
        more(editor, R.string.image_insert)
        ui.chooseTestRoot()
        editAndSave(editor) {
            val file = ui.await("image in DocumentsUI") {
                it.text?.toString() == sourceName || it.contentDescription?.toString()?.startsWith("$sourceName,") == true
            }
            check(file.performAction(Node.ACTION_CLICK))
        }
        val first = saved(editor).images.single()
        check(first.layerId == target && main { page.imageSelection.enabled })
        check(first.bounds.left + first.bounds.right == box.width().toDouble())
        check(first.bounds.top + first.bounds.bottom == box.height().toDouble())
        val corner = Point(box.left + first.bounds.right.roundToInt(), box.top + first.bounds.bottom.roundToInt())
        editAndSave(editor) { contact(FINGER, corner, Point(corner.x - 54, corner.y - 32)) }
        val smaller = saved(editor).images.single()
        check(smaller.bounds.left == first.bounds.left && smaller.bounds.right < first.bounds.right)
        editAndSave(editor) { contact(FINGER, center, Point(center.x + 16, center.y + 12)) }
        val moved = saved(editor).images.single()
        check(moved.bounds.left == smaller.bounds.left + 16 && moved.bounds.top == smaller.bounds.top + 12)
        editAndSave(editor) { ui.undo(editor) }
        check(saved(editor).images.single().bounds == smaller.bounds)
        editAndSave(editor) { ui.redo(editor) }
        check(saved(editor).images.single().bounds == moved.bounds)

        val clipboard = targetContext.getSystemService(ClipboardManager::class.java)
        try {
            main { clipboard.setPrimaryClip(ClipData.newUri(resolver, "Test image", uri)) }
            editAndSave(editor) { more(editor, R.string.image_paste) }
            check(saved(editor).images.map { it.layerId } == listOf(target, target))
            editAndSave(editor) { ui.undo(editor) }
            check(saved(editor).images.single().id == first.id)
        } finally { main { clipboard.clearPrimaryClip() } }
        tap(bounds(editor, R.id.drawing_tool)) // Return to the drawing tool, not the layer underneath.
        check(main { !page.imageSelection.enabled })
        editAndSave(editor) { contact(NIB, center) }
        val final = saved(editor)
        check(final.strokes.single().layerId == target)
        records.writeBytes(portableBytes(final))
        verify(final)
        expect("annotation over image", listOf(center), emptyList())

        // The lower layer remains independently editable, but is composited under the image.
        val layered = StrokeDocument(final.revision, final.nextId, final.strokes, final.layers, final.images)
        val lower = layered.layers.first().id
        layered.selectLayer(lower)
        layered.addStroke(listOf(StrokeSample(center.x - box.left + 24.0, center.y - box.top.toDouble(), 0L, 1f)))
        fun sample(snapshot: StrokeDocument.Snapshot): Int {
            val png = ByteArrayOutputStream()
            ViewPng.write(ViewPng.Region(box.width(), box.height(), 0.0, 0.0, 1.0), snapshot,
                { ByteArray(0).inputStream() }, { png })
            val bitmap = checkNotNull(BitmapFactory.decodeByteArray(png.toByteArray(), 0, png.size()))
            return try { bitmap.getPixel(box.width() / 2 + 24, box.height() / 2) } finally { bitmap.recycle() }
        }
        check(sample(layered.snapshot()) == Color.CYAN)
        layered.setLayerLocked(target, true)
        check(layered.editableImage(first.id) == null && sample(layered.snapshot()) == Color.CYAN)
        layered.setLayerVisible(target, false)
        check(sample(layered.snapshot()) == Color.BLACK)

        more(editor, R.string.export_view_png)
        ui.chooseTestRoot()
        val viewName = ui.filename(final.revision, ".png")
        ui.select("Save")
        ui.awaitBackupNotice(targetContext.getString(R.string.png_export_ok, final.revision))
        checkNotNull(resolver.openInputStream(ui.pickedUri(viewName))).use { input ->
            val bitmap = checkNotNull(BitmapFactory.decodeStream(input))
            try {
                check(bitmap.getPixel(box.width() / 2, box.height() / 2) == Color.BLACK)
                check(bitmap.getPixel(box.width() / 2 + 24, box.height() / 2) == Color.CYAN)
                check(bitmap.getPixel(4, 4) == Color.WHITE)
            } finally { bitmap.recycle() }
        }
        val preview = CompletableFuture<Bitmap>()
        main { app.sketchbook.preview(checkNotNull(editor.namedSketch)) { result ->
            result.onSuccess(preview::complete).onFailure(preview::completeExceptionally)
        } }
        preview.get(10, SECONDS).let { bitmap ->
            try { check(bitmap.getPixel(bitmap.width / 2 + 16, bitmap.height / 2) == Color.CYAN) }
            finally { bitmap.recycle() }
        }
        ui.more(editor)
        selectTarget(targetContext.getString(R.string.export_saved, final.revision))
        ui.chooseTestRoot()
        val backup = ui.filename(final.revision)
        ui.select("Save")
        ui.awaitBackupNotice(targetContext.getString(R.string.export_ok, final.revision))
        ui.verifyPickedBytes(backup, records.readBytes())
        waitSaved(editor)
        returnToList(editor, list)

        val actions = targetContext.getString(R.string.sketchbook_row_actions, title)
        check(awaitTarget(actions, description = true).performAction(Node.ACTION_CLICK))
        enterName(R.string.sketchbook_duplicate, duplicate)
        val copied = open(NamedEditorActivity::class.java) { selectTarget(text(R.string.sketchbook_make_copy)) }
        checkEditor(copied, duplicate, R.string.saved)
        verify(saved(copied))
        returnToList(copied, list)
        pickRestore(restored)
        ui.chooseTestRoot()
        ui.select(backup)
        ui.awaitBackupNotice(targetContext.getString(R.string.sketchbook_restore_ok, final.revision, restored))
        val copy = openSketch(restored)
        checkEditor(copy, restored, R.string.saved)
        verify(saved(copy))
        returnToList(copy, list)
        return "image picker and clipboard, layer placement, resize/move, Undo/Redo, editable ink, PNG and preview pixels, Duplicate and Restore"
    }

    private fun checkNamedPng(editor: NamedEditorActivity, revision: Long) {
        val box = bounds(editor, R.id.sheet)
        ui.more(editor)
        selectTarget(text(R.string.export_view_png))
        ui.chooseTestRoot()
        val name = ui.filename(revision, ".png")
        ui.select("Save")
        ui.awaitBackupNotice(targetContext.getString(R.string.png_export_ok, revision))
        val uri = ui.pickedUri(name)
        val resolver = targetContext.contentResolver
        check(resolver.getType(uri) == "image/png")
        val bitmap = checkNotNull(resolver.openInputStream(uri)).use { checkNotNull(BitmapFactory.decodeStream(it)) }
        try {
            check(bitmap.width == box.width() && bitmap.height == box.height())
            for (first in listOf(true, false)) {
                val p = mark(editor, first)
                check(bitmap.getPixel(p.x - box.left, p.y - box.top) == Color.BLACK)
            }
            check(bitmap.getPixel(box.width() / 2, 135) == Color.WHITE) // The other r6 sheet has ink here.
        } finally {
            bitmap.recycle()
        }
    }

    private fun checkViewPng(): String {
        val app = targetContext.applicationContext as UiCheckApplication
        val list = openBook()
        awaitTarget(text(R.string.sketchbook_new), description = true)
        fun directory(editor: NamedEditorActivity) = app.sketchbook.publishedDirectory(main { checkNotNull(editor.namedSketch) })
        fun bytes(dir: Path) = Files.readAllBytes(dir.resolve(Sketchbook.Storage.SQLITE.dataFile))
        fun page(editor: NamedEditorActivity) = editor.findViewById<EditorSheet>(R.id.sheet).page

        // Both named files reach r5. The wrong sheet's row of dots would be in the selected crop.
        val other = create("Other image")
        val otherBox = bounds(other, R.id.sheet)
        repeat(PNG_REVISION.toInt()) { i ->
            editAndSave(other) { contact(NIB, Point(otherBox.left + 160 + 16 * i, otherBox.top + 170)) }
        }
        val otherDir = directory(other)
        val otherBytes = bytes(otherDir)
        verifyRevision(other, PNG_REVISION, 6, 1, 2, 3, 4, 5)
        returnToList(other, list)

        val source = create("Crop / detail")
        checkEditor(source, "Crop / detail", R.string.new_sheet)
        val pngLabel = text(R.string.export_view_png)
        ui.checkMenuItem(source, pngLabel, enabled = false)
        val box = bounds(source, R.id.sheet)
        check(box.width() > 450 && box.height() > 450)
        fun at(x: Int, y: Int) = Point(box.left + x, box.top + y)
        val start = Pointer(7, NIB, at(45, 130), 0f)
        val events = SheetEvents(source)
        editAndSave(source) {
            events.send(MotionEvent.ACTION_DOWN, start)
            events.send(MotionEvent.ACTION_MOVE, start.copy(p = at(185, 130)))
            events.send(MotionEvent.ACTION_UP, start.copy(p = at(270, 130), pressure = 1f))
        }
        editAndSave(source) { contact(NIB, at(210, 215)) } // Isolated cap/dot in view.
        editAndSave(source) { contact(NIB, at(32, 35)) } // Offscreen after navigation.
        editAndSave(source) { contact(NIB, at(300, 270)) }
        editAndSave(source) { ui.undo(source) } // Keep a nonempty Undo and Redo history at selection.
        val sourceDir = directory(source)
        val selected = bytes(sourceDir)
        verifyRevision(source, PNG_REVISION, 5, 1, 2, 3)
        val doc = main { checkNotNull(page(source).document) }
        movePair(at(150, 180), at(210, 180), at(140, 240), at(260, 240))
        val region = main { checkNotNull(page(source).captureView()) }
        check(region == ViewPng.Region(box.width(), box.height(), 80.0, 60.0, 2.0)) { "Unexpected selection: $region" }
        check(region.copy(width = 4096, height = 2305).outputSize() == (2048 to 1153))

        fun unchanged(editor: NamedEditorActivity) {
            check(directory(editor) == sourceDir)
            check(selected.contentEquals(bytes(sourceDir)) && otherBytes.contentEquals(bytes(otherDir)))
            main {
                check(page(editor).document === doc && doc.revision == PNG_REVISION && doc.canUndo && doc.canRedo)
            }
        }
        fun pick() {
            ui.more(source)
            selectTarget(pngLabel)
            ui.chooseTestRoot()
        }

        pick()
        ui.cancelPicker(source)
        ui.awaitBackupNotice(text(R.string.picker_canceled))
        unchanged(source)

        pick()
        val name = ui.filename(PNG_REVISION, ".png")
        val recreated = open(NamedEditorActivity::class.java) {
            runOnMainSync { source.recreate() }
            ui.select("Save")
        }
        check(recreated !== source)
        main { check(page(recreated).camera.scale == 1.0) } // The Activity's new camera is not the exported one.
        ui.awaitBackupNotice(targetContext.getString(R.string.png_export_ok, PNG_REVISION))
        verifyViewPng(name, box.width(), box.height())
        unchanged(recreated)
        check(Sheet.entries.none { Files.exists(app.sketchDirectory(it).resolve(PrototypeCheckpoint.NAME)) })
        sendStatus(0, message("Decoded $name: ${box.width()} × ${box.height()}, 2× at world (80, 60)"))
        return "view PNG of Saved r5 across picker recreation; cancellation, clipped pressure ink and unchanged sketch history"
    }

    private fun verifyViewPng(name: String, width: Int, height: Int) {
        val resolver = targetContext.contentResolver
        val uri = ui.pickedUri(name)
        check(resolver.getType(uri) == "image/png")
        val options = BitmapFactory.Options()
        val bitmap = checkNotNull(resolver.openInputStream(uri)).use {
            checkNotNull(BitmapFactory.decodeStream(it, null, options))
        }
        try {
            check(options.outMimeType == "image/png" && bitmap.width == width && bitmap.height == height) {
                "Expected image/png at ${width}×${height}; got ${options.outMimeType} at ${bitmap.width}×${bitmap.height}"
            }
            val pixels = IntArray(width * height)
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
            fun pixel(x: Int, y: Int) = pixels[y * width + x]
            for ((x, y) in listOf(0 to 140, 140 to 140, 285 to 140, 285 to 144, 384 to 140, 260 to 310)) {
                check(pixel(x, y) == Color.BLACK) { "Missing expected ink at ($x, $y)" }
            }
            for ((x, y) in listOf(140 to 144, 285 to 148, 388 to 140, 267 to 310, 440 to 420)) {
                check(pixel(x, y) == Color.WHITE) { "Expected white at ($x, $y)" }
            }
            // Everything outside the ramp and isolated dot is white: no chrome, other sketch,
            // undone dot, or offscreen mark. At x=0 above, only the crossing's visible part remains.
            for (y in 0 until height) for (x in 0 until width) {
                val color = pixel(x, y)
                val inInk = (x <= 386 && y in 133..146) || (x in 253..266 && y in 303..316)
                check(Color.alpha(color) == 255 && (inInk || color == Color.WHITE)) { "Unexpected pixel at ($x, $y)" }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun checkNibTools(): String {
        val app = targetContext.applicationContext as UiCheckApplication
        val list = openBook()
        val name = "Nib tools ${Process.myPid()}" // The two display profiles can share one disposable AVD.
        var editor = create(name)
        checkEditor(editor, name, R.string.new_sheet)
        val dir = app.sketchbook.publishedDirectory(main { checkNotNull(editor.namedSketch) })
        val file = dir.resolve(Sketchbook.Storage.SQLITE.dataFile)
        fun ink() = saved(editor).strokes.map { it.id to it.samples }
        data class EditState(val revision: Long, val undo: Boolean, val redo: Boolean, val viewport: ViewPng.Region?)
        fun state() = main {
            val page = editor.findViewById<EditorSheet>(R.id.sheet).page
            val doc = checkNotNull(page.document)
            EditState(doc.revision, doc.canUndo, doc.canRedo, page.captureView())
        }
        val ids = listOf(R.id.toolbar, R.id.sheet_title, R.id.drawing_tool, R.id.undo, R.id.redo, R.id.more, R.id.status, R.id.sheet)
        fun geometry() = ids.map { bounds(editor, it) }
        val initial = geometry()
        fun stableGeometry() {
            waitForIdleSync()
            val current = geometry()
            check(current == initial) { "Toolbar or sheet moved: $initial -> $current" }
        }
        fun noEdit(action: () -> Unit) {
            val before = state()
            val bytes = Files.readAllBytes(file)
            StatusChanges(this, editor).use {
                it.await(R.string.saved)
                action()
                stableGeometry()
                it.expectQuiet()
            }
            check(state() == before && bytes.contentEquals(Files.readAllBytes(file))) { "A non-edit changed the sketch" }
        }
        fun chooseTool(wasEraser: Boolean, erase: Boolean?) {
            val tool = text(if (wasEraser) R.string.sketchbook_eraser else R.string.sketchbook_pen)
            val description = targetContext.getString(R.string.editor_drawing_tool, tool)
            check(awaitTarget(description, description = true).performAction(Node.ACTION_CLICK))
            val pen = toolChoice(R.string.sketchbook_pen, checked = !wasEraser)
            val eraser = toolChoice(R.string.sketchbook_eraser, checked = wasEraser)
            if (erase == null) sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            else check((if (erase) eraser else pen).performAction(Node.ACTION_CLICK))
            ui.awaitEditor(editor)
        }

        val a = mark(editor, first = true)
        val b = mark(editor, first = false)
        fun line(p: Point) = listOf(Point(p.x - 26, p.y), p, Point(p.x + 26, p.y))
        for (p in listOf(a, b)) editAndSave(editor) { contact(NIB, line(p).first(), line(p).last(), via = p) }
        verifyRevision(editor, 2, 3, 1, 2)
        val twoStrokes = ink()
        expect("two strokes with Pen", line(a) + line(b), emptyList())
        noEdit { chooseTool(wasEraser = false, erase = true) }
        checkEditor(editor, name, R.string.saved, eraser = true)

        val previous = editor
        editor = open(NamedEditorActivity::class.java) { runOnMainSync { previous.recreate() } }
        check(editor !== previous)
        checkEditor(editor, name, R.string.saved, eraser = true)
        stableGeometry()

        val from = Point(a.x, a.y - 30)
        val to = Point(a.x, a.y + 30)
        noEdit {
            contact(FINGER, from, to, via = a)
            expect("finger in Eraser mode", line(a) + line(b), listOf(from, to))
        }
        noEdit {
            val events = SheetEvents(editor)
            events.send(MotionEvent.ACTION_DOWN, Pointer(7, NIB, from))
            events.send(MotionEvent.ACTION_MOVE, Pointer(7, NIB, to))
            expect("ordinary nib erase preview before lift", line(b), line(a))
            check(state().revision == 2L)
            events.send(MotionEvent.ACTION_CANCEL, Pointer(7, NIB, to))
            expect("cancel restores preview", line(a) + line(b), listOf(from, to))
        }
        editAndSave(editor) { contact(NIB, from, to) } // Sparse sweep; both endpoints miss. No button bits.
        expect("Eraser removes only the crossed stroke", line(b), line(a) + listOf(from, to))
        verifyRevision(editor, 3, 3, 2)
        check(ink() == twoStrokes.drop(1))
        stableGeometry()
        editAndSave(editor) { ui.undo(editor) }
        expect("one Undo restores both strokes", line(a) + line(b), emptyList())
        verifyRevision(editor, 4, 3, 1, 2)
        check(ink() == twoStrokes && state().redo) // Exact IDs, painter order and samples, with Redo still available.
        stableGeometry()

        val origin = state().viewport
        val third = Point(a.x, b.y + 100)
        val secondFinger = Point(b.x, third.y)
        movePair(third, secondFinger, Point(third.x, third.y + 24), Point(secondFinger.x, secondFinger.y + 24))
        check(state().viewport != origin) // Pen selection below must preserve a non-default camera.
        noEdit { chooseTool(wasEraser = true, erase = false) }
        checkEditor(editor, name, R.string.saved)
        editAndSave(editor) { contact(NIB, third) }
        expect("Pen draws again", listOf(third), emptyList())
        verifyRevision(editor, 5, 4, 1, 2, 3)
        check(ink().take(2) == twoStrokes)
        stableGeometry()

        noEdit { chooseTool(wasEraser = false, erase = true) }
        returnToList(editor, list)
        editor = open(NamedEditorActivity::class.java) { selectTarget(name) }
        check(app.sketchbook.publishedDirectory(main { checkNotNull(editor.namedSketch) }) == dir)
        checkEditor(editor, name, R.string.saved)
        noEdit { chooseTool(wasEraser = false, erase = null) } // A new visit always starts in Pen.
        sendStatus(0, message("Stable toolbar/title/tool/Undo/Overview/More/receipt/sheet: ${initial.joinToString { it.flattenToString() }}"))
        return "Drawing tool radio choices; ordinary nib erase, cancel, exact Saved Undo and return to Pen"
    }

    private fun checkShapeTools(): String {
        val list = openBook()
        val editor = create("Shape tools")
        val box = bounds(editor, R.id.sheet)
        fun at(x: Int, y: Int) = Point(box.left + x, box.top + y)
        fun tool(label: Int, current: Int) {
            val description = targetContext.getString(R.string.editor_drawing_tool, text(current))
            check(awaitTarget(description, description = true).performAction(Node.ACTION_CLICK))
            selectTarget(text(label))
            ui.awaitEditor(editor)
        }
        val start = at(100, 120)
        val end = at(220, 120)
        val detour = at(155, 165)
        tool(R.string.sketchbook_line, R.string.sketchbook_pen)
        editAndSave(editor) { contact(NIB, start, end, via = detour) }
        val straight = verifyRevision(editor, 1, 2, 1).strokes.single()
        check(straight.samples.size == 2)
        expect("Line ignores the detour", listOf(at(160, 120)), listOf(detour))

        movePair(at(100, 120), at(220, 120), at(160, 60), at(160, 180))
        expect("Rotate about midpoint", listOf(at(160, 68), at(160, 120)), listOf(at(110, 120)))
        check(main { kotlin.math.abs(page(editor).camera.angle - Math.PI / 2) < .01 })
        val events = SheetEvents(editor)
        val a = Pointer(3, FINGER, at(134, 230))
        val b = Pointer(7, FINGER, at(194, 230))
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        fun pairTap() {
            events.send(MotionEvent.ACTION_DOWN, a)
            events.send(MotionEvent.ACTION_POINTER_DOWN or second, a, b)
            events.send(MotionEvent.ACTION_POINTER_UP or second, a, b)
            events.send(MotionEvent.ACTION_UP, a)
        }
        editAndSave(editor) {
            pairTap()
            check(main { page(editor).document?.revision == 1L })
            android.os.SystemClock.sleep(80L)
            pairTap()
        }
        verifyRevision(editor, 2, 2)
        expect("Two-finger double tap undoes ink, not rotation", emptyList(), listOf(at(160, 120)))
        check(main { kotlin.math.abs(page(editor).camera.angle - Math.PI / 2) < .01 })

        tool(R.string.sketchbook_pen, R.string.sketchbook_line)
        tool(R.string.sketchbook_shape_hold, R.string.sketchbook_pen)
        val path = listOf(at(100, 240), at(120, 238), at(140, 242), at(160, 238), at(180, 241), at(200, 240))
        fun nib(p: Point) = Pointer(3, NIB, p, .5f)
        events.send(MotionEvent.ACTION_DOWN, nib(path.first()))
        for (p in path.drop(1)) events.send(MotionEvent.ACTION_MOVE, nib(p))
        android.os.SystemClock.sleep(620L)
        editAndSave(editor) { events.send(MotionEvent.ACTION_UP, nib(path.last())) }
        val fitted = verifyRevision(editor, 3, 3, 2).strokes.single()
        check(fitted.samples.size == 2)
        expect("Held ink fits a line in the rotated viewport", listOf(at(150, 240)), emptyList())
        editAndSave(editor) { ui.undo(editor) }
        val raw = verifyRevision(editor, 4, 3, 2).strokes.single()
        check(raw.samples.size == path.size + 1)
        check(raw.samples.indices.all { index ->
            val sample = raw.samples[index]
            val p = path[minOf(index, path.lastIndex)]
            main {
                val camera = page(editor).camera
                kotlin.math.abs(camera.viewX(sample.x, sample.y) - (p.x - box.left)) < .01 &&
                    kotlin.math.abs(camera.viewY(sample.y, sample.x) - (p.y - box.top)) < .01
            }
        })
        editAndSave(editor) { ui.redo(editor) }
        check(verifyRevision(editor, 5, 3, 2).strokes.single().samples == fitted.samples)
        tool(R.string.sketchbook_eraser, R.string.sketchbook_pen)
        editAndSave(editor) { contact(NIB, at(150, 205), at(150, 265)) }
        verifyRevision(editor, 6, 3)
        editAndSave(editor) { ui.undo(editor) }
        returnToList(editor, list)
        val reopened = open(NamedEditorActivity::class.java) { selectTarget("Shape tools") }
        checkEditor(reopened, "Shape tools", R.string.saved)
        check(main { kotlin.math.abs(page(reopened).camera.angle - Math.PI / 2) < .01 })
        check(verifyRevision(reopened, 7, 3, 2).strokes.single().samples == fitted.samples)
        expect("Rotated ink after erase, Undo and reopen", listOf(at(150, 240)), emptyList())
        return "Line drag; twist; two-finger double-tap Undo; held recognition; exact saved freehand Undo/Redo; rotated erase and reopen"
    }

    private fun checkBrushCut(): String {
        val list = openBook()
        val name = "Brush and cut"
        val editor = create(name)
        val box = bounds(editor, R.id.sheet)
        main {
            check(editor.window.statusBarColor == Color.WHITE)
            val toolbar = editor.findViewById<View>(R.id.toolbar)
            check((toolbar.background as android.graphics.drawable.ColorDrawable).color == Color.WHITE)
            val appearance = checkNotNull(editor.window.insetsController).systemBarsAppearance
            check(appearance and android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS != 0)
        }
        fun at(x: Int, y: Int) = Point(box.left + x, box.top + y)
        fun openTools(activity: NamedEditorActivity, current: Int) {
            val nameOfTool = targetContext.getString(R.string.editor_drawing_tool, text(current))
            check(awaitTarget(nameOfTool, description = true).performAction(Node.ACTION_CLICK))
            ui.await("drawing tools") { it.text == text(R.string.sketchbook_eraser) }
            check(activity.findViewById<View>(R.id.drawing_tool).isShown)
        }
        fun choose(current: Int, label: Int) {
            openTools(editor, current)
            selectTarget(text(label))
            ui.awaitEditor(editor)
        }
        tap(bounds(editor, R.id.brush_pen))
        tap(bounds(editor, R.id.ink_color))
        selectSwatch(R.string.ink_black)
        tap(bounds(editor, R.id.ink_color))
        ui.await("width slider") { it.className == android.widget.SeekBar::class.java.name }
        val slider = bounds(editor, R.id.ink_width_slider)
        val thinPreview = main {
            editor.findViewById<android.widget.SeekBar>(R.id.ink_width_slider).progress = 0
            editor.findViewById<android.widget.ImageView>(R.id.ink_stroke_preview).drawable.intrinsicHeight
        }
        val start = android.os.SystemClock.uptimeMillis()
        val end = slider.right - editor.dp(12)
        for ((action, x) in listOf(MotionEvent.ACTION_DOWN to slider.centerX(),
            MotionEvent.ACTION_MOVE to end, MotionEvent.ACTION_UP to end)) {
            val event = MotionEvent.obtain(start, android.os.SystemClock.uptimeMillis(), action,
                x.toFloat(), slider.centerY().toFloat(), 0)
            try { sendPointerSync(event) } finally { event.recycle() }
        }
        main {
            check(page(editor).penSize == org.sketchfield.core.ink.PenSize.THICK)
            val sample = editor.findViewById<android.widget.ImageView>(R.id.ink_stroke_preview).drawable
            check(sample.intrinsicHeight > thinPreview)
            check((sample as android.graphics.drawable.GradientDrawable).color?.defaultColor == Color.BLACK)
        }
        selectSwatch(R.string.ink_black)
        ui.awaitEditor(editor)
        val a = at(70, 130)
        val b = at(240, 130)
        val left = at(83, 130)
        val right = at(225, 130)
        val middle = at(155, 130)
        editAndSave(editor) { contact(NIB, a, b) }
        val original = verifyRevision(editor, 1, 2, 1).strokes.single()
        check(original.size == org.sketchfield.core.ink.PenSize.THICK && original.breaks.isEmpty())
        check(original.style == InkStyle.PEN && original.color == InkColor.BLACK) {
            "Brush fixture requires Pressure pen / Black, got ${original.style}/${original.color}"
        }
        check(original.samples.size == 2 && original.samples.all { it.pressure == 1f })
        expect("Thick preset is wider than medium", listOf(at(155, 134)), emptyList())
        choose(R.string.sketchbook_pen, R.string.sketchbook_partial_erase)
        val events = SheetEvents(editor)
        val down = Pointer(9, NIB, at(155, 90))
        val up = down.copy(p = at(155, 168))
        events.send(MotionEvent.ACTION_DOWN, down)
        events.send(MotionEvent.ACTION_MOVE, up)
        expect("Cut previews only the swept part", listOf(left, right), listOf(middle))
        check(main { page(editor).document?.revision == 1L })
        events.send(MotionEvent.ACTION_CANCEL, up)
        expect("Cancel restores the intact line", listOf(left, middle, right), emptyList())
        editAndSave(editor) { contact(NIB, down.p, up.p) }
        val cut = verifyRevision(editor, 2, 2, 1).strokes.single()
        check(cut.breaks == setOf(2) && cut.size == original.size)
        editAndSave(editor) { ui.undo(editor) }
        val undo = verifyRevision(editor, 3, 2, 1).strokes.single()
        check(undo.samples == original.samples && undo.breaks.isEmpty() && undo.size == original.size)
        editAndSave(editor) { ui.redo(editor) }
        returnToList(editor, list)
        val reopened = open(NamedEditorActivity::class.java) { selectTarget(name) }
        checkEditor(reopened, name, R.string.saved)
        val persisted = verifyRevision(reopened, 4, 2, 1).strokes.single()
        check(persisted.samples == cut.samples && persisted.breaks == cut.breaks && persisted.size == cut.size)
        expect("Gap and thick ends survive reopen", listOf(left, right, at(90, 134)), listOf(middle))
        tap(bounds(reopened, R.id.ink_width))
        ui.await("width slider") { it.className == android.widget.SeekBar::class.java.name }
        check(main { reopened.findViewById<android.widget.SeekBar>(R.id.ink_width_slider).progress == 2 })
        tap(bounds(reopened, R.id.ink_width_slider)) // Leave the other workflows at Medium.
        check(main { page(reopened).penSize == org.sketchfield.core.ink.PenSize.MEDIUM })
        selectSwatch(R.string.ink_black)
        ui.awaitEditor(reopened)
        return "white chrome; thick ink retains raw pressure; partial erase preview, cancel, exact Undo/Redo and Saved reopen"
    }

    private fun checkStylesAndColors(): String {
        val list = openBook()
        val name = "Styles"
        var editor = create(name)
        main {
            val layout = editor.layoutInflater.inflate(R.layout.editor, null)
            val chrome = layout.findViewById<EditorToolbar>(R.id.toolbar)
            chrome.showNamedTitle("Layout check", false)
            val strip = chrome.findViewById<View>(R.id.ink_strip).apply { visibility = View.VISIBLE }
            chrome.findViewById<View>(R.id.ink_eraser).visibility = View.VISIBLE
            chrome.findViewById<View>(R.id.redo).visibility = View.VISIBLE
            chrome.findViewById<View>(R.id.overview).visibility = View.GONE
            fun measure(widthDp: Int, direction: Int) {
                chrome.layoutDirection = direction
                chrome.measure(View.MeasureSpec.makeMeasureSpec(editor.dp(widthDp), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                chrome.layout(0, 0, chrome.measuredWidth, chrome.measuredHeight)
            }
            fun area(id: Int): android.graphics.Rect {
                val view = chrome.findViewById<View>(id)
                return android.graphics.Rect(0, 0, view.width, view.height).also {
                    chrome.offsetDescendantRectToMyCoords(view, it)
                }
            }
            for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
                measure(960, direction)
                val brush = area(R.id.brush_highlighter)
                val undo = area(R.id.undo)
                val redo = area(R.id.redo)
                check(undo.top == redo.top && if (direction == View.LAYOUT_DIRECTION_LTR) undo.right == redo.left
                    else redo.right == undo.left)
                val receipt = area(R.id.status)
                for (id in listOf(R.id.brush_pen, R.id.brush_pencil, R.id.ink_width, R.id.ink_color,
                    R.id.drawing_tool, R.id.ink_eraser, R.id.redo, R.id.layers, R.id.more)) {
                    val button = area(id)
                    check(button.top == brush.top && button.bottom == brush.bottom)
                }
                check(brush.top == undo.top && brush.height() == editor.dp(48))
                val stripArea = area(R.id.ink_strip)
                val title = area(R.id.sheet_title)
                check(if (direction == View.LAYOUT_DIRECTION_LTR) stripArea.right < title.left
                    else title.right < stripArea.left)
                check(!android.graphics.Rect.intersects(stripArea, area(R.id.toolbar_actions)))
                check(!android.graphics.Rect.intersects(stripArea, receipt))
                measure(320, direction)
                check(strip.bottom <= area(R.id.toolbar_row).top && strip.right <= chrome.width)
                check(area(R.id.ink_color).width() >= editor.dp(48))
                check(!Rect.intersects(area(R.id.layers), area(R.id.status)))
                check(area(R.id.layers).width() == editor.dp(48) && area(R.id.layers).right <= chrome.width)
            }
        }
        val box = bounds(editor, R.id.sheet)
        fun at(x: Int, y: Int) = Point(box.left + x, box.top + y)
        fun brush(id: Int) {
            tap(bounds(editor, id))
            check(main { editor.findViewById<View>(id).isSelected })
        }
        fun color(value: Int) {
            tap(bounds(editor, R.id.ink_color))
            selectSwatch(value)
            ui.awaitEditor(editor)
            check(main { editor.findViewById<View>(R.id.ink_color).contentDescription ==
                editor.getString(R.string.editor_color_value, text(value)) })
        }
        fun ink(vararg p: Pointer) {
            val events = SheetEvents(editor)
            events.send(MotionEvent.ACTION_DOWN, p.first())
            for (point in p.drop(1).dropLast(1)) events.send(MotionEvent.ACTION_MOVE, point)
            events.send(MotionEvent.ACTION_UP, p.last())
        }
        fun nib(x: Int, y: Int, pressure: Float = 1f) = Pointer(3, NIB, at(x, y), pressure)
        fun colors(points: List<Point>, verify: (List<Int>) -> Boolean): List<Int> {
            val deadline = android.os.SystemClock.uptimeMillis() + 3000
            var last: List<Int>
            do {
                waitForIdleSync()
                val pixels = checkNotNull(uiAutomation.takeScreenshot())
                last = try { points.map { pixels.getPixel(it.x, it.y) } } finally { pixels.recycle() }
                if (verify(last)) return last
                android.os.SystemClock.sleep(40)
            } while (android.os.SystemClock.uptimeMillis() < deadline)
            error("Unexpected color samples: ${last.map { Integer.toHexString(it) }}")
        }

        brush(R.id.brush_fineliner)
        color(R.string.ink_blue)
        val deadline = android.os.SystemClock.uptimeMillis() + 3000
        while (!main { page(editor).front?.ready == true } && android.os.SystemClock.uptimeMillis() < deadline) {
            android.os.SystemClock.sleep(15)
        }
        check(main { page(editor).front?.ready == true })
        val frontInk = SheetEvents(editor)
        frontInk.send(MotionEvent.ACTION_DOWN, nib(135, 75, 0f))
        frontInk.send(MotionEvent.ACTION_MOVE, nib(135, 210, 0f))
        colors(listOf(at(135, 105))) { Color.blue(it.single()) > Color.red(it.single()) + 80 }
        check(main { page(editor).front?.active == true && page(editor).document?.strokeCount == 0 })
        editAndSave(editor) { frontInk.send(MotionEvent.ACTION_UP, nib(135, 270)) }
        val first = verifyRevision(editor, 1, 2, 1).strokes.single()
        check(first.style == InkStyle.FINELINER && first.color == InkColor.BLUE)
        check(first.samples.map { it.pressure } == listOf(0f, 0f, 1f))
        colors(listOf(at(135, 105), at(135, 240), at(138, 105), at(138, 240))) {
            it[0] == it[1] && Color.blue(it[0]) > Color.red(it[0]) + 80 &&
                it[2] == Color.WHITE && it[3] == Color.WHITE
        }

        brush(R.id.brush_highlighter)
        color(R.string.ink_yellow)
        editAndSave(editor) { ink(nib(80, 150), nib(250, 150), nib(160, 150), nib(250, 150)) }
        val highlighter = verifyRevision(editor, 2, 3, 1, 2).strokes[1]
        check(highlighter.style == InkStyle.HIGHLIGHTER && highlighter.color == InkColor.YELLOW)
        val points = listOf(at(110, 150), at(200, 150), at(135, 150))
        val highlight = colors(points) { (single, overlap, crossing) ->
            val yellow = Color.red(single) > 210 && Color.blue(single) in 150..200
            yellow && single == overlap && Color.red(crossing) + 80 < Color.red(single)
        }
        editAndSave(editor) { ink(nib(170, 150), nib(245, 150)) }
        colors(points) { it[0] == highlight[0] && Color.blue(it[1]) + 30 < Color.blue(highlight[1]) }

        brush(R.id.brush_pencil)
        color(R.string.ink_gray)
        editAndSave(editor) { ink(nib(80, 320, .1f), nib(150, 320, .1f), nib(220, 320, 1f)) }
        verifyRevision(editor, 4, 5, 1, 2, 3, 4)
        val pencilPoints = listOf(at(105, 320), at(188, 320), at(188, 324))
        val pencil = colors(pencilPoints) {
            Color.red(it[0]) in 200..245 && Color.red(it[1]) < Color.red(it[0]) - 60 && it[2] == Color.WHITE
        }
        returnToList(editor, list)
        editor = open(NamedEditorActivity::class.java) { selectTarget(name) }
        val restored = verifyRevision(editor, 4, 5, 1, 2, 3, 4).strokes
        check(restored.map { it.style } == listOf(InkStyle.FINELINER, InkStyle.HIGHLIGHTER, InkStyle.HIGHLIGHTER, InkStyle.PENCIL))
        check(restored.map { it.color } == listOf(InkColor.BLUE, InkColor.YELLOW, InkColor.YELLOW, InkColor.GRAY))
        colors(pencilPoints) { it == pencil }
        check(main { page(editor).penStyle == InkStyle.PENCIL && page(editor).inkColor == InkColor.GRAY })
        brush(R.id.brush_pen)
        color(R.string.ink_black)
        return "constant-width blue Fineliner; even yellow Highlighter seams with separate-pass buildup; pressure-opacity Pencil; exact saved styles and colors"
    }

    private fun toolChoice(label: Int, checked: Boolean): Node {
        fun choice(node: Node): Node? = if (node.isCheckable) node else
            (0 until node.childCount).firstNotNullOfOrNull { node.getChild(it)?.let(::choice) }
        val row = awaitTarget(text(label))
        check(choice(row)?.isChecked == checked) { "${text(label)}: missing native choice or expected checked=$checked" }
        return row
    }

    private fun entry(editor: NamedEditorActivity) = main { checkNotNull(editor.namedSketch) }

    private fun page(editor: NamedEditorActivity) = editor.findViewById<EditorSheet>(R.id.sheet).page

    private fun portableBytes(snapshot: StrokeDocument.Snapshot): ByteArray =
        ByteArrayOutputStream().apply { Draft0.write(snapshot, this) }.toByteArray()

    private fun saved(entry: Sketchbook.Entry, revision: Long): StrokeDocument.Snapshot {
        val app = targetContext.applicationContext as EditorApplication
        val finished = CompletableFuture<StrokeDocument.Snapshot>()
        runOnMainSync {
            app.sketchbook.captureSaved(entry, revision) {
                it.onSuccess(finished::complete).onFailure(finished::completeExceptionally)
            }
        }
        return finished.get(10, SECONDS)
    }

    private fun saved(editor: NamedEditorActivity): StrokeDocument.Snapshot {
        val live = main { checkNotNull(page(editor).document).snapshot() }
        val stored = saved(entry(editor), live.revision)
        check(portableBytes(live).contentEquals(portableBytes(stored))) { "Saved ink differs from the editor at r${live.revision}" }
        return stored
    }

    private fun verifyRevision(editor: NamedEditorActivity, revision: Long, nextId: Long, vararg ids: Long): StrokeDocument.Snapshot {
        val doc = saved(editor)
        check(doc.revision == revision && doc.nextId == nextId && doc.strokes.map { it.id } == ids.toList()) {
            "Expected r$revision next ID $nextId and IDs ${ids.toList()}, got r${doc.revision} next ID ${doc.nextId} and IDs ${doc.strokes.map { it.id }}"
        }
        return doc
    }

    private fun laterDot(activity: Activity, copy: Boolean) = bounds(activity, R.id.sheet).let {
        Point(it.left + if (copy) 225 else 105, it.top + 300)
    }

    private fun openBook() = open(SketchbookActivity::class.java, ::launchFromIcon).also {
        check(main { it.isTaskRoot }) { "Sketchbook is not the task root" }
    }

    @Suppress("DEPRECATION") // This check uses the PackageManager API available on Android 12.
    private fun launchFromIcon() {
        val app = targetContext
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(app.packageName)
        val launchers = app.packageManager.queryIntentActivities(query, 0).map { it.activityInfo.name }
        check(launchers == listOf(SketchbookActivity::class.java.name)) { "Unexpected launchers: $launchers" }
        val launch = checkNotNull(app.packageManager.getLaunchIntentForPackage(app.packageName))
        check(launch.action == Intent.ACTION_MAIN && launch.hasCategory(Intent.CATEGORY_LAUNCHER) &&
            launch.component?.className == launchers.single())
        app.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
    }

    private fun create(title: String): NamedEditorActivity {
        check(awaitTarget(text(R.string.sketchbook_new), description = true).performAction(Node.ACTION_CLICK))
        setName(nameField(), title)
        return open(NamedEditorActivity::class.java) { selectTarget(text(R.string.sketchbook_create)) }
    }

    private fun pickRestore(title: String) {
        check(awaitTarget(text(R.string.more_actions), description = true).performAction(Node.ACTION_CLICK))
        enterName(R.string.sketchbook_restore, title)
        selectTarget(text(R.string.sketchbook_choose_file))
        ui.documents()
    }

    private fun enterName(action: Int, title: String) {
        selectTarget(text(action))
        setName(nameField(), title)
    }

    private fun nameField() = ui.await("name field") { it.className == "android.widget.EditText" && it.isVisibleToUser }

    private fun setName(input: Node, title: String) {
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

    private fun checkEditor(editor: NamedEditorActivity, name: String, status: Int, eraser: Boolean = false) {
        StatusChanges(this, editor).use { it.await(status) }
        waitForIdleSync()
        main {
            val title = editor.findViewById<TextView>(R.id.sheet_title)
            val testOnly = text(R.string.temporary_sketch)
            val label = if (eraser) editor.getString(R.string.sketchbook_editor_eraser_title, name, testOnly, text(R.string.sketchbook_eraser))
                else editor.getString(R.string.sketchbook_editor_title, name, testOnly)
            check(title.text.toString() == label)
            val layout = checkNotNull(title.layout)
            val visible = Rect()
            check(title.getGlobalVisibleRect(visible) && visible.width() == title.width && visible.height() == title.height &&
                layout.height <= title.height && layout.getLineEnd(layout.lineCount - 1) == title.length() &&
                (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 && layout.getLineMax(it) <= layout.width + 1 }) {
                "Clipped named toolbar title: ${title.text}"
            }
            val tool = editor.findViewById<View>(R.id.drawing_tool)
            check(tool.isShown && tool.isEnabled && tool.isFocusable)
            check(tool.contentDescription == editor.getString(R.string.editor_drawing_tool,
                text(if (eraser) R.string.sketchbook_eraser else R.string.sketchbook_pen)))
            val targets = listOf(R.id.drawing_tool, R.id.undo, R.id.redo, R.id.layers, R.id.more)
                .map { editor.findViewById<View>(it) }
            check(targets.all { target ->
                val box = Rect()
                target.getGlobalVisibleRect(box) && target.top == targets[0].top &&
                    box.width() >= targetSize && box.height() >= targetSize
            })
        }
        sendStatus(0, message("$name: visible ${if (eraser) "Eraser and " else ""}test-only title, one action strip, ${text(status)}"))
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
    private fun selectSwatch(label: Int) = check(awaitTarget(text(label), description = true).performAction(Node.ACTION_CLICK))

    private fun awaitTarget(label: String, description: Boolean = false): Node {
        // Opening a popup can expose a partially clipped accessibility node during its reveal.
        var target: Node? = null
        ui.await("$label (at least 48 dp)") { node ->
            val name = if (description) node.contentDescription else node.text
            if (!node.isVisibleToUser || !name?.toString().equals(label, ignoreCase = true)) return@await false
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
        const val RENAME_FROM = "Rail / west"
        const val RENAME_TO = "A / rail"
        const val RENAME_OTHER = "Bracket jig"
        const val SOURCE = "Panel / east"
        const val OTHER = "Tray west"
        const val COPY = "Panel spare"
        const val SELECTED = 6L
        const val PNG_REVISION = 5L
    }
}
