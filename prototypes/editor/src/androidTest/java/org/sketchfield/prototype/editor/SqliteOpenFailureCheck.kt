package org.sketchfield.prototype.editor

import android.app.Activity
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.system.Os
import android.system.OsConstants.S_ISREG
import android.util.Log
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.widget.TextView
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.prototype.checkpoint.EditorSession
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

private const val OPEN_LOG = "SfOpenCheck"
private enum class ClosedFault(val slot: String) { SIGNATURE("signature"), SAMPLE("sample") }

private data class FileStamp(val size: Long, val dev: Long, val inode: Long, val sha: String) {
    override fun toString() = "bytes=$size dev=$dev inode=$inode sha256=$sha"
}

// Report sidecars separately. A normal SQLite open/read/close can create and remove them.
private fun slotFiles(db: File, edge: String, report: (String) -> Unit): List<File> =
    checkNotNull(db.parentFile?.listFiles()).sortedBy { it.name }.also { files ->
        report("OPENFAIL directory slot=${db.parentFile?.name} edge=$edge " +
            files.joinToString(",") { "${it.name}:${it.length()}" }.ifEmpty { "empty" })
    }

private fun stamp(db: File, edge: String, report: (String) -> Unit, closedSeed: Boolean = false): FileStamp? {
    val files = slotFiles(db, edge, report)
    val stat = if (db in files) Os.lstat(db.path) else null
    val proof = stat?.takeIf { S_ISREG(it.st_mode) }?.let {
        val hash = MessageDigest.getInstance("SHA-256").digest(db.readBytes()).joinToString("") { b -> "%02x".format(b) }
        FileStamp(it.st_size, it.st_dev, it.st_ino, hash)
    }
    report("OPENFAIL file slot=${db.parentFile?.name} edge=$edge ${proof ?: if (stat == null) "missing" else "not-regular"}")
    val allowed = if (closedSeed) setOf(db.name) else setOf(db.name, "${db.name}-wal", "${db.name}-shm", "${db.name}-journal")
    check(files.all { it.name in allowed }) { "Unexpected artifact in ${db.parent}: $files" }
    return proof
}

private fun damageClosed(db: File, fault: ClosedFault, first: StrokeSample, report: (String) -> Unit) {
    val clean = db.readBytes()
    val signature = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
    check(clean.copyOfRange(0, signature.size).contentEquals(signature))
    val (offset, patch) = when (fault) {
        ClosedFault.SIGNATURE -> 0 to byteArrayOf('X'.code.toByte())
        ClosedFault.SAMPLE -> {
            // Find just the seed's complete 28-byte sample. Keep the cell/BLOB length and all SQLite
            // page metadata unchanged. This makes the x value invalid for StrokeSample, not SQLite.
            val sample = ByteBuffer.allocate(28).putDouble(first.x).putDouble(first.y)
                .putLong(first.timeMs).putFloat(first.pressure).array()
            val at = (signature.size..clean.size - sample.size).single { i -> sample.indices.all { clean[i + it] == sample[it] } }
            at to ByteBuffer.allocate(8).putDouble(Double.POSITIVE_INFINITY).array()
        }
    }
    RandomAccessFile(db, "rw").use { file -> file.seek(offset.toLong()); file.write(patch) }
    check(db.readBytes().contentEquals(patch.copyInto(clean, offset)))
    report("OPENFAIL damaged slot=${fault.slot} offset=$offset patchBytes=${patch.size} " +
        if (fault == ClosedFault.SIGNATURE) "byte0=S->X" else "strokeId=3 blobBytes=28 x=+Infinity")
}

private data class OpenAttempt(val stage: String, val error: Exception?, val settings: SqliteStrokeStore.Settings?) {
    val handler: Boolean get() = error is SQLiteDatabaseCorruptException &&
        error.stackTrace.firstOrNull()?.className?.startsWith(SqliteStrokeStore::class.java.name) == true &&
        error.stackTrace.any { it.className == SQLiteDatabase::class.java.name && it.methodName == "onCorruption" }

    fun verify(fault: ClosedFault?) {
        val full = settings?.journal == "wal" && settings.synchronous == 2
        val correct = when (fault) {
            null -> stage == "returned" && error == null && full
            ClosedFault.SIGNATURE -> stage == "open" && settings == null && handler
            ClosedFault.SAMPLE -> stage == "decode" && full && !handler && error is IllegalArgumentException &&
                error.stackTrace.firstOrNull()?.let { it.className == StrokeSample::class.java.name && it.methodName == "<init>" } == true &&
                error.stackTrace.any { it.className == SqliteStrokeStore::class.java.name && it.methodName == "readRows" }
        }
        check(correct && error?.suppressed.orEmpty().isEmpty()) {
            "Wrong recovery result for $fault ($stage, $settings): ${error?.stackTraceToString()}"
        }
    }
}

/** Prepare closed synthetic files, then test the real reader and UI in a separate process. */
internal fun RedrawCheck.checkSqliteOpenFailure(prepare: Boolean, report: (String) -> Unit): String {
    check(Build.VERSION.SDK_INT == 31 && Build.HARDWARE == "ranchu") { "Requires the disposable API 31 emulator" }
    val app = targetContext.applicationContext as UiCheckApplication
    val root = app.filesDir.resolve("sqlite-open-failure")
    val prepared = root.resolve("prepared.txt").toPath()
    val pid = Process.myPid()
    val seed = sqliteEraseFixture()
    val keys = seed.strokes.indices.map { it.toLong() }
    val dbs = ClosedFault.entries.associateWith { root.resolve(it.slot).resolve("sheet.db") }
    val handler = Handler(Looper.getMainLooper())
    val owner = Executor { task -> check(handler.post(task)) }
    val writer = Executors.newSingleThreadExecutor { Thread(it, "sqlite-open-failure-writer") }
    fun <T> worker(work: () -> T) = writer.submit<T> { work() }.get(10, SECONDS)
    fun <T> main(work: () -> T) = FutureTask(work).also(::runOnMainSync).get()

    fun exercise(db: File, fault: ClosedFault?, original: FileStamp) {
        val slot = checkNotNull(db.parentFile).name
        val start = CountDownLatch(1) // Attach a label observer before the first open, not before Retry.
        val jobs = AtomicInteger()
        val ordered = Executor { task -> jobs.incrementAndGet(); writer.execute(task) }
        val attempts = mutableListOf<OpenAttempt>() // Writer-owned, including audits.
        var publishes = 0
        val trial = EditorSession.DeltaTrial { publishes++; error("An open-only trial must not publish") }
        var session: EditorSession? = null
        var active: Activity? = null
        try {
            val selected = main {
                check(app.editDispatchTrial == null)
                EditorSession(owner, ordered, recover = {
                    check(start.await(10, SECONDS)) { "Timed out waiting for the displayed Activity" }
                    val attempt = "slot=$slot attempt=${attempts.size + 1}"
                    Log.i(OPEN_LOG, "begin $attempt")
                    var stage = "open"
                    var failure: Exception? = null
                    var settings: SqliteStrokeStore.Settings? = null
                    try {
                        SqliteStrokeStore.open(db, SqliteStrokeStore.Mode.WAL_FULL).use { opened ->
                            stage = "settings"
                            settings = opened.settings()
                            slotFiles(db, "connected", report)
                            stage = "decode"
                            opened.read(keys).also { stage = "close" }
                        }.also { stage = "returned" }
                    } catch (error: Exception) {
                        failure = error
                        throw error // The real EditorSession observes the original failure.
                    } finally {
                        Log.i(OPEN_LOG, "end $attempt")
                        val result = OpenAttempt(stage, failure, settings)
                        attempts.add(result)
                        report("OPENFAIL result $attempt stage=$stage handler=${result.handler} " +
                            "sqlite=${settings?.version} journal=${settings?.journal} synchronous=${settings?.synchronous} " +
                            "exception=${failure?.javaClass?.name} origin=${failure?.stackTrace?.firstOrNull()} message=${failure?.message}")
                    }
                }, trial = trial).also { app.editDispatchTrial = it; session = it }
            }
            val activity = freshSheet().also { active = it }
            EditorUi(this).awaitEditor(activity)
            val expected = if (fault == null) R.string.saved else R.string.open_failed
            fun verify(at: String, count: Int) {
                val result = worker {
                    val file = stamp(db, at, report)
                    check(file == original) { "Main DB changed in $slot at $at: $original -> $file" }
                    check(attempts.size == count && jobs.get() == count && publishes == 0) {
                        "Unexpected work in $slot at $at: opens=${attempts.size} jobs=${jobs.get()} publishes=$publishes"
                    }
                    attempts.last()
                }
                main {
                    val status = activity.findViewById<TextView>(R.id.status)
                    val undo = activity.findViewById<View>(R.id.undo)
                    val overview = activity.findViewById<View>(R.id.overview)
                    val doc = (activity.findViewById<View>(R.id.sheet) as EditorPane).page.document
                    report("OPENFAIL ui slot=$slot edge=$at label=${status.text.toString().replace('\n', '/')} " +
                        "ack=${selected.acknowledged} model=${doc?.revision} retry=${status.isClickable} " +
                        "undo=${undo.isEnabled} overview=${overview.isEnabled} jobs=$count publishes=0")
                    check(app.editDispatchTrial === selected && activity.hasWindowFocus() && status.isShown && status.isEnabled &&
                        status.text.toString() == activity.getString(expected) && status.isClickable == (fault != null) &&
                        !undo.isEnabled && trial.prefix().isEmpty())
                    if (fault == null) {
                        check(selected.acknowledged == seed.revision && overview.isEnabled)
                        assertExact("healthy $slot", seed, checkNotNull(doc))
                    } else check(selected.acknowledged == null && doc == null && !overview.isEnabled)
                }
                result.verify(fault)
            }

            StatusChanges(this, activity).use { status ->
                val opening = activity.getString(R.string.opening)
                val final = activity.getString(expected)
                start.countDown()
                verify(if (fault == null) "healthy" else "failed", 1)
                check(status.await(expected) == listOf(opening, final)) { "Unexpected initial status transition in $slot" }
                if (fault != null) {
                    val at = grid(activity)
                    contact(NIB, at(3, 4), at(5, 4))
                    tap(bounds(activity, R.id.undo))
                    waitForIdleSync()
                    verify("after-nib-undo", 1)
                    status.expectQuiet()

                    tap(bounds(activity, R.id.status)) // One direct tap, no second click or callback invocation.
                    check(status.await(R.string.opening) == listOf(opening)) { "Retry did not start a new open in $slot" }
                    verify("after-retry", 2)
                    check(status.await(expected) == listOf(final)) { "Unexpected Retry status transition in $slot" }
                    status.expectQuiet()
                }
            }
            if (fault == null) report("OPENFAIL healthy slot=$slot r=7 nextId=7 ids=3,5,2,1 keys=0,1,2,3 rawSamples=exact history=empty")
        } finally {
            start.countDown()
            main {
                active?.finish()
                if (app.editDispatchTrial === session) app.editDispatchTrial = null
            }
            waitForIdleSync()
        }
    }

    try {
        if (prepare) {
            val clean = worker {
                Files.createDirectory(root.toPath()) // Refuse reuse before creating or opening any sheet.
                dbs.values.forEach { Files.createDirectory(checkNotNull(it.parentFile).toPath()) }
                val (first, second) = dbs.values.toList()
                SqliteStrokeStore.seed(first, seed)
                val a = checkNotNull(stamp(first, "seed-closed", report, closedSeed = true))
                Files.copy(first.toPath(), second.toPath()) // Exact closed-file twin, no live sidecars copied.
                val b = checkNotNull(stamp(second, "seed-copy", report, closedSeed = true))
                check(a.size == b.size && a.sha == b.sha && a.dev == b.dev && a.inode != b.inode)
                listOf(a, b)
            }
            dbs.values.zip(clean).forEach { (db, original) -> exercise(db, null, original) }
            worker {
                val damaged = dbs.entries.zip(clean).map { (entry, original) ->
                    val (fault, db) = entry
                    check(stamp(db, "before-damage", report, closedSeed = true) == original)
                    damageClosed(db, fault, seed.strokes.first().samples.single(), report)
                    val proof = checkNotNull(stamp(db, "prepared", report, closedSeed = true))
                    check(proof.sha != original.sha && proof.copy(sha = original.sha) == original)
                    proof.toString()
                }
                Files.write(prepared, listOf(pid.toString()) + damaged, CREATE_NEW)
            }
            return "SQLite healthy controls and closed faults prepared"
        }

        val plan = worker {
            val lines = Files.readAllLines(prepared)
            val old = lines.first().toInt()
            check(lines.size == dbs.size + 1 && old > 0 && old != pid) { "No separate preparation process" }
            Files.createFile(root.resolve("rejection-started").toPath()) // Also refuse reuse of the second phase.
            report("OPENFAIL cold pid=$pid tid=${Process.myTid()} preparedPid=$old")
            lines.drop(1)
        }
        dbs.entries.zip(plan).forEach { (entry, savedProof) ->
            val (fault, db) = entry
            val before = worker { checkNotNull(stamp(db, "before-open", report, closedSeed = true)) }
            check(before.toString() == savedProof) { "Prepared main DB changed before open: $fault" }
            exercise(db, fault, before)
        }
        return "SQLite unreadable slots and direct Retry fail closed"
    } finally {
        writer.shutdown()
        check(writer.awaitTermination(10, SECONDS))
    }
}
