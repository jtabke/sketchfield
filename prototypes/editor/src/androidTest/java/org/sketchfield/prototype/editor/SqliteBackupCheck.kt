package org.sketchfield.prototype.editor

import android.app.Activity
import android.graphics.Point
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent.ACTION_DOWN
import android.view.MotionEvent.ACTION_UP
import android.view.MotionEvent.TOOL_TYPE_ERASER as ERASER
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.widget.TextView
import org.sketchfield.core.document.PartialEraser
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.backup.PortableBackup
import org.sketchfield.prototype.checkpoint.Draft0
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private fun <T> RedrawCheck.onMain(work: () -> T) = FutureTask(work).also(::runOnMainSync).get()
private fun <T> Future<T>.await(): T = try { get(30, SECONDS) } catch (e: ExecutionException) { throw e.cause ?: e }

/** Private file, not a SAF grant. CREATE_NEW refuses even an existing empty path. */
private class BackupFile(val path: Path) {
    private val writes = AtomicInteger()
    private val reads = AtomicInteger()
    private fun openWrite() = run {
        writes.incrementAndGet()
        Files.newOutputStream(path, CREATE_NEW, WRITE)
    }

    private fun openRead() = run {
        reads.incrementAndGet()
        Files.newInputStream(path)
    }

    fun encode(snapshot: StrokeDocument.Snapshot) {
        val seal = openWrite().use { Draft0.write(snapshot, it) }
        openRead().use { Draft0.verify(it, seal) }
    }

    fun expectUnopened() = check(writes.get() == 0 && reads.get() == 0 && Files.notExists(path))
}

/** A selection is bound to this actual ordered session/handle, not to a slot looked up at delivery. */
private class BackupTrial(private val file: File) : AutoCloseable {
    private fun lane(name: String) = ThreadPoolExecutor(1, 1, 0, SECONDS, ArrayBlockingQueue(1)) { Thread(it, name) }
    private val writer = lane("sqlite-backup-writer")
    private val encoder = lane("sqlite-backup-encoder")
    private val main = Handler(Looper.getMainLooper())
    private val hold = AtomicBoolean()
    private val held = ArrayBlockingQueue<Runnable>(1)
    private val capturing = AtomicBoolean()
    private var store: SqliteStrokeStore? = null // Writer-owned; one handle from recovery to close.
    lateinit var session: EditorSession
        private set

    fun seed(snapshot: StrokeDocument.Snapshot) = writer.submit { SqliteStrokeStore.seed(file, snapshot) }.await()

    fun start(): EditorSession {
        check(Looper.myLooper() == main.looper && !::session.isInitialized)
        val owner = Executor { task ->
            if (Looper.myLooper() != main.looper && hold.getAndSet(false)) held.add(task)
            else check(main.post(task))
        }
        return EditorSession(owner, writer, recover = {
            check(store == null)
            SqliteStrokeStore.open(file).let { opened ->
                store = opened
                val settings = opened.settings()
                check(settings.journal == "wal" && settings.synchronous == 2) { "Expected WAL/FULL: $settings" }
                opened.readOnWriter().first
            }
        }, trial = EditorSession.DeltaTrial { checkNotNull(store).publish(it).revision }).also { session = it }
    }

    fun settings() = onStore { settings() }
    fun holdReceipt() = check(hold.compareAndSet(false, true))
    fun takeReceipt() = checkNotNull(held.poll(10, SECONDS)) { "No held SQLite publish receipt" }

    fun selectSaved(revision: Long?): Selection {
        check(Looper.myLooper() == main.looper && revision != null && session.acknowledged == revision)
        return Selection(revision)
    }

    inner class Selection(private val revision: Long) {
        private var used = false // Selection delivery runs on the instrumentation thread.
        fun export(file: BackupFile, onRows: () -> Unit = {}, beforeEncode: () -> Unit = {}): Future<*> {
            check(!used && capturing.compareAndSet(false, true))
            used = true
            return encoder.submit {
                try {
                    // No check against the current owner receipt here: it can lag the real commit.
                    val snapshot = onStore { captureBackup(revision, onRows) }
                    beforeEncode() // The transaction has ended. The writer is free to publish.
                    file.encode(snapshot)
                } finally {
                    capturing.set(false)
                }
            }
        }

        fun rejectWithoutReadingRows(file: BackupFile): Throwable {
            val rows = AtomicInteger()
            val result = runCatching { export(file, onRows = { rows.incrementAndGet() }).await() }
            val failure = checkNotNull(result.exceptionOrNull())
            check(rows.get() == 0) { "Refusal reached the sample-row decoder" }
            file.expectUnopened()
            return failure
        }
    }

    fun audit(want: StrokeDocument.Snapshot, keys: List<Long>? = null) = onStore {
        val (doc, rows) = readOnWriter()
        if (keys != null) check(rows.map { it.order } == keys) { "Wrong stored painter keys" }
        assertExact("SQLite source", want, doc)
    }

    private fun <T> onStore(work: SqliteStrokeStore.() -> T) = writer.submit<T> { checkNotNull(store).work() }.await()

    override fun close() {
        encoder.shutdown()
        try {
            check(encoder.awaitTermination(30, SECONDS))
            writer.submit { store?.close() }.await()
        } finally {
            writer.shutdownNow()
        }
    }
}

/** Uses the real Activity receipt and session; selection/delivery are labeled test-only picker hooks. */
internal fun RedrawCheck.checkSqliteBackup(report: (String) -> Unit): String {
    check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE == "ranchu") { "Requires the disposable API 31 emulator" }
    val app = targetContext.applicationContext as UiCheckApplication
    val root = Files.createTempDirectory(app.cacheDir.toPath(), "sqlite-backup-")
    try {
        checkLayerBackup(root)
        report("Layer edits, cold reopen and portable copy")
        checkBackupRaces(app, root, report)
        checkBackupLimit(root, "strokes", report)
        checkBackupLimit(root, "samples", report)
        return "SQLite Saved revision backup and isolated copy"
    } finally {
        check(root.toFile().deleteRecursively())
    }
}

private fun checkLayerBackup(root: Path) {
    val file = root.resolve("layers.db").toFile()
    val seed = StrokeDocument().apply { addStroke(listOf(StrokeSample(0.0, 0.0, 0, 1f))) }.snapshot()
    SqliteStrokeStore.seed(file, seed)
    val saved = SqliteStrokeStore.open(file).use { store ->
        val doc = store.read()
        val base = doc.activeLayerId
        fun edit(change: (StrokeDocument) -> Unit) {
            check(doc.recordEdits({ true }, { store.publish(listOf(it)) }, change))
        }

        edit { it.addLayer("Tracé") }
        val upper = doc.activeLayerId
        val line = listOf(StrokeSample(-40.0, 0.0, 0, 1f), StrokeSample(40.0, 0.0, 100, 1f))
        edit { it.addStroke(line, style = InkStyle.FINELINER, color = InkColor.RED) }
        edit { PartialEraser(it, 8.0).apply { check(moveTo(0.0, 0.0)); check(commit()) } }
        check(doc[0].layerId == base && doc[1].layerId == upper && doc[1].breaks.isNotEmpty())
        edit { it.moveLayer(upper, -1) }
        check(doc.visibleStrokes().map { it.layerId } == listOf(upper, base))
        edit { it.deleteLayer(upper) }
        check(doc.strokeCount == 1)
        edit { it.undo() }
        check(doc.visibleStrokes().map { it.layerId } == listOf(upper, base))
        edit { it.redo() }
        check(doc.strokeCount == 1)
        edit { it.undo() }
        edit { it.setLayerVisible(base, false) }
        edit { it.setLayerLocked(upper, true) }
        check(doc.visibleStrokes().single().layerId == upper)
        doc.snapshot()
    }
    val captured = SqliteStrokeStore.open(file).use { store ->
        assertExact("Layer cold reopen", saved, store.read())
        store.captureBackup(saved.revision)
    }
    val backup = root.resolve("layers.sf-backup")
    BackupFile(backup).encode(captured)
    val restored = Files.newInputStream(backup).use(Draft0::read)
    assertExact("Layer backup", saved, restored)
    val duplicate = root.resolve("layer-copy.db").toFile()
    SqliteStrokeStore.seed(duplicate, restored.snapshot())
    SqliteStrokeStore.open(duplicate).use { assertExact("Layer database copy", saved, it.read()) }
}

private fun RedrawCheck.checkBackupRaces(app: UiCheckApplication, root: Path, report: (String) -> Unit) {
    val seed = sqliteEraseFixture()
    val erased = StrokeDocument(8, 7, listOf(seed.strokes[1], seed.strokes[3])).snapshot()
    val allowEncoding = CountDownLatch(1)
    val encodingParked = CountDownLatch(1)
    val copy = root.resolve(Sheet.RECOVERED.directory)
    val backup = BackupFile(root.resolve("selected.sf-backup"))
    val ui = EditorUi(this)
    var active: Activity? = null
    BackupTrial(root.resolve("sheet.db").toFile()).use { trial ->
        try {
            trial.seed(seed)
            onMain {
                check(app.editDispatchTrial == null && app.sqliteBackupRoot == null)
                app.sqliteBackupRoot = root.toFile()
                app.editDispatchTrial = trial.start()
            }
            val source = freshSheet().also { active = it }
            ui.awaitEditor(source)
            fun document(activity: Activity) = checkNotNull((activity.findViewById<View>(R.id.sheet) as EditorPane).page.document)
            fun label(activity: Activity) = activity.findViewById<TextView>(R.id.status).text.toString()
            fun selected() = onMain {
                check(app.editDispatchTrial === trial.session && source.hasWindowFocus() && label(source) == source.getString(R.string.saved))
                trial.selectSaved(document(source).revision)
            }
            fun sourceState(want: StrokeDocument.Snapshot, ack: Long, text: Int) = onMain {
                val live = document(source).snapshot()
                check(trial.session.acknowledged == ack && label(source) == source.getString(text) &&
                    live.revision == want.revision && live.nextId == want.nextId && live.strokes.map { it.id } == want.strokes.map { it.id })
            }
            fun lift(activity: Activity, from: StrokeDocument.Snapshot, y: Int): StrokeDocument.Snapshot {
                val box = bounds(activity, R.id.sheet)
                val events = SheetEvents(activity)
                val a = events.send(ACTION_DOWN, RedrawCheck.Pointer(19, NIB, Point(box.left + 120, box.top + y), 0.25f))
                val b = events.send(ACTION_UP, RedrawCheck.Pointer(19, NIB, Point(box.left + 160, box.top + y), 0.75f))
                val stroke = Stroke(from.nextId, listOf(StrokeSample(120.0, y.toDouble(), a, 0.25f),
                    StrokeSample(160.0, y.toDouble(), b, 0.75f)))
                return StrokeDocument(from.revision + 1, from.nextId + 1, from.strokes + stroke).snapshot()
            }

            val newer = StatusChanges(this, source).use { status ->
                status.await(R.string.saved)
                val settings = trial.settings()
                report("SQLITE_BACKUP fixture=erase-v1 sqlite=${settings.version} journal=${settings.journal} synchronous=${settings.synchronous}")
                val stale = selected() // At Saved r7, before the edit; deliver only after the real commit.
                trial.holdReceipt()
                val box = bounds(source, R.id.sheet)
                check(box.width() > 450 && box.height() > 400)
                contact(ERASER, Point(box.left + 50, box.top + 120), Point(box.left + 440, box.top + 120))
                status.await(R.string.unsaved)
                val receipt = trial.takeReceipt()
                sourceState(erased, 7, R.string.unsaved)
                check(stale.rejectWithoutReadingRows(BackupFile(root.resolve("stale.sf-backup"))) is PortableBackup.RevisionChanged)
                trial.audit(erased, listOf(1L, 3L)) // Same primary proves r8 really committed and survived refusal.
                sourceState(erased, 7, R.string.unsaved)
                status.expectQuiet()
                report("SQLITE_BACKUP stale selected=7 stored=8 acknowledged=7 rows=0 destinationOpens=0")

                onMain { receipt.run() }
                status.await(R.string.saved)
                val export = selected().export(backup, beforeEncode = {
                    encodingParked.countDown()
                    check(allowEncoding.await(15, SECONDS)) { "Encoding fence was not released" }
                })
                check(encodingParked.await(10, SECONDS))
                val newer = lift(source, erased, 350)
                status.await(R.string.unsaved)
                status.await(R.string.saved)
                sourceState(newer, 9, R.string.saved)
                check(!export.isDone)
                backup.expectUnopened()
                allowEncoding.countDown()
                export.await()
                newer
            }

            val bytes = Files.readAllBytes(backup.path)
            check(runCatching { backup.encode(newer) }.exceptionOrNull() is FileAlreadyExistsException)
            check(Files.notExists(copy))
            check(PortableBackup.restore(copy) { Files.newInputStream(backup.path) } == erased.revision)
            assertExact("restored r8", erased, checkNotNull(PrototypeCheckpoint.recover(copy)))
            sourceState(newer, 9, R.string.saved)

            // No backup menu in the SQLite trial. Enter the actual copy Activity via the test runner.
            val recovered = freshSheet(RecoveredActivity::class.java).also { active = it }
            ui.awaitEditor(recovered)
            val edited = StatusChanges(this, recovered).use { status ->
                status.await(R.string.saved)
                onMain {
                    assertExact("copy Activity", erased, document(recovered))
                    check(!recovered.findViewById<View>(R.id.undo).isEnabled)
                }
                val edited = lift(recovered, erased, 390)
                status.await(R.string.unsaved)
                status.await(R.string.saved)
                onMain { check(app.recoveredSession.acknowledged == edited.revision && document(recovered)[2].id == 7L) }
                edited
            }
            assertExact("reopened edited copy", edited, checkNotNull(PrototypeCheckpoint.recover(copy)))
            val editedBytes = Files.readAllBytes(copy.resolve(PrototypeCheckpoint.NAME))
            check(runCatching { PortableBackup.restore(copy) { error("Occupied copy opened source") } }.exceptionOrNull() is PortableBackup.Occupied)
            check(editedBytes.contentEquals(Files.readAllBytes(copy.resolve(PrototypeCheckpoint.NAME))))
            check(bytes.contentEquals(Files.readAllBytes(backup.path)))
            check(Files.notExists(root.resolve(Sheet.ORIGINAL.directory)))
            trial.audit(newer, listOf(1L, 3L, 8L))
            report("SQLITE_BACKUP captured=8 ids=5,1 nextId=7 sourceSavedWhileEncodingHeld=9 restored=8 copySaved=9 allocated=7")
        } finally {
            allowEncoding.countDown()
            onMain { active?.finish() }
            waitForIdleSync()
            onMain { app.editDispatchTrial = null; app.sqliteBackupRoot = null }
        }
    }
}

/** Real headless EditorSession receipts on two synthetic stores; don't draw the cap fixtures. */
private fun RedrawCheck.checkBackupLimit(root: Path, axis: String, report: (String) -> Unit) {
    val bySamples = axis == "samples"
    val dots = listOf(StrokeSample(-0.0, 2.125, -17, -0.0f))
    val ramp = List(1_000) { j -> StrokeSample(1e9 + j * 0.125, -1e9, 8_000_000_000L + j, 1.25f) }
    val rows = if (bySamples) 1_000 else 19_999
    val strokes = List(rows) { i ->
        val samples = when {
            !bySamples -> dots
            i == 0 -> ramp.dropLast(1)
            else -> ramp
        }
        when {
            bySamples && i % 3 == 1 -> Stroke(i + 1L, samples, PenSize.THICK, setOf(300, 600),
                InkStyle.HIGHLIGHTER, InkColor.YELLOW)
            bySamples && i % 3 == 2 -> Stroke(i + 1L, samples, PenSize.THIN, setOf(100))
            else -> Stroke(i + 1L, samples)
        }
    }
    val cap = if (bySamples) 1_000_000L else 20_000L
    BackupTrial(root.resolve("$axis.db").toFile()).use { trial ->
        trial.seed(StrokeDocument(rows.toLong(), rows + 1L, strokes).snapshot())
        val receipts = ArrayBlockingQueue<Long>(1)
        val attachment = onMain {
            val session = trial.start()
            session.attach { if (it.status == EditorSession.Status.SAVED) receipts.add(checkNotNull(session.acknowledged)) }
        }
        fun awaitSaved(revision: Long) = check(receipts.poll(20, SECONDS) == revision) { "Missing Saved r$revision ($axis)" }
        fun addDot(revision: Long): Pair<BackupTrial.Selection, StrokeDocument.Snapshot> {
            onMain { check(attachment.edit { it.addStroke(dots) } == EditorSession.EditResult.APPLIED) }
            awaitSaved(revision)
            return onMain {
                check(attachment.status == EditorSession.Status.SAVED && receipts.isEmpty())
                val doc = checkNotNull(attachment.document)
                check(doc.revision == revision)
                trial.selectSaved(doc.revision) to doc.snapshot()
            }
        }
        awaitSaved(rows.toLong())
        val (atLimit, exact) = addDot(rows + 1L)
        val exactSamples = if (bySamples) cap.toInt() else rows + 1
        check(exact.strokes.size == rows + 1 && exact.strokes.sumOf { it.samples.size } == exactSamples)
        val file = BackupFile(root.resolve("$axis-at-limit.sf-backup"))
        atLimit.export(file).await()
        assertExact("$axis exact cap", exact, Files.newInputStream(file.path).use(Draft0::read))

        val (aboveLimit, above) = addDot(rows + 2L)
        val failure = aboveLimit.rejectWithoutReadingRows(BackupFile(root.resolve("$axis-refused.sf-backup")))
        check(failure is SqliteStrokeStore.BackupLimit && failure.axis == axis && failure.count == cap + 1) { "Wrong refusal: $failure" }
        // This full audit is after refusal, not part of the export path.
        trial.audit(above)
        onMain {
            check(attachment.status == EditorSession.Status.SAVED && trial.session.acknowledged == above.revision && receipts.isEmpty())
            attachment.detach()
        }
        report("SQLITE_BACKUP limit=$axis verifiedStrokes=${exact.strokes.size} verifiedSamples=$exactSamples " +
            "above=${cap + 1} refused rows=0 destinationOpens=0 saved=${above.revision} unchanged")
    }
}
