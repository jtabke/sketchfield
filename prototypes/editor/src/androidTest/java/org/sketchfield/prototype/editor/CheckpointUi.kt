package org.sketchfield.prototype.editor

import android.app.Activity
import android.app.Instrumentation
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent.TOOL_TYPE_ERASER as ERASER
import android.view.MotionEvent.TOOL_TYPE_STYLUS as NIB
import android.view.View
import android.widget.TextView
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Test APK only. Run the real session, worker and file code without touching the manual sketch. */
class UiCheckApplication : EditorApplication() {
    // Selected once before starting the Activity. Cost runs cannot replace the small UI-check sheet.
    internal var workloadSize: Int? = null
    internal var backupTrial = false
    internal var zoomTrial = false
    internal var overviewTrial = false
    override fun getNoBackupFilesDir() = File(super.getNoBackupFilesDir(), when {
        backupTrial -> "instrumentation-backup"
        zoomTrial -> "instrumentation-zoom"
        overviewTrial -> "instrumentation-overview"
        else -> workloadSize?.let { "instrumentation-cost-$it" } ?: "instrumentation"
    })
}

/** Record every status label, including a transient false acknowledgement. Wait off the UI thread. */
internal class StatusChanges(private val runner: Instrumentation, activity: Activity) : TextWatcher, AutoCloseable {
    private lateinit var view: TextView
    private val changes = LinkedBlockingQueue<String>()

    init {
        runner.runOnMainSync {
            view = activity.findViewById(R.id.status)
            view.addTextChangedListener(this)
            changes.add(view.text.toString())
        }
    }

    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
    override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) { changes.add(s.toString()) }
    override fun afterTextChanged(s: Editable?) {}
    override fun close() = runner.runOnMainSync { view.removeTextChangedListener(this) }

    fun await(label: Int): List<String> {
        val expected = runner.targetContext.getString(label)
        val seen = ArrayList<String>()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        do {
            val next = changes.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                ?: error("Expected '$expected'; saw $seen")
            seen.add(next)
        } while (next != expected)
        return seen
    }
}

internal fun RedrawCheck.editAndSave(activity: Activity, change: () -> Unit) = StatusChanges(this, activity).use {
    change(); it.await(R.string.unsaved); it.await(R.string.saved)
}

/** Each phase runs in a new target process. Check the toolbar and composed pixels, not a cache. */
internal fun RedrawCheck.checkCheckpoint(phase: String, directory: Path): String {
    val file = directory.resolve(PrototypeCheckpoint.NAME)
    if (phase == "checkpoint-draw") Files.deleteIfExists(file) // Only the test application's private sheet.
    val activity = freshSheet()
    StatusChanges(this, activity).use { status ->
        status.await(if (phase == "checkpoint-draw") R.string.new_sheet else R.string.saved)
        runOnMainSync {
            check(!activity.findViewById<View>(R.id.undo).isEnabled && !activity.findViewById<View>(R.id.redo).isEnabled) {
                "A cold open must not reuse the prior edit session"
            }
        }
        val at = grid(activity)
        val line = at(3, 4)
        val dot = at(7, 7)
        when (phase) {
            "checkpoint-draw" -> {
                expect("new sheet", emptyList(), listOf(line, dot))
                contact(NIB, at(2, 4), at(4, 4), via = line)
                status.await(R.string.saved)
                contact(NIB, dot)
                status.await(R.string.saved)
                expect("acknowledged line and dot", listOf(line, dot), emptyList())
            }
            "checkpoint-edit" -> {
                expect("cold restored both marks", listOf(line, dot), emptyList())
                val prior = Files.readAllBytes(file)
                FileChannel.open(directory.resolve(PrototypeCheckpoint.LOCK_NAME), WRITE).use { channel ->
                    channel.lock().use {
                        contact(ERASER, line)
                        val labels = status.await(R.string.save_failed)
                        check(targetContext.getString(R.string.unsaved) in labels && targetContext.getString(R.string.saved) !in labels)
                        check(prior.contentEquals(Files.readAllBytes(file))) { "Failed save replaced the prior file" }
                        expect("failed save keeps the live erasure", listOf(dot), listOf(line))
                    }
                }
                val ui = EditorUi(this)
                ui.toolbarAction(activity, R.id.retry, R.string.retry)
                status.await(R.string.saved)
                contact(ERASER, dot)
                status.await(R.string.saved)
                expect("erased both", emptyList(), listOf(line, dot))
                ui.toolbarAction(activity, R.id.undo, R.string.undo)
                status.await(R.string.saved)
                expect("saved undo of second erasure", listOf(dot), listOf(line))
            }
            "checkpoint-reopen" -> expect("cold restored erase and undo", listOf(dot), listOf(line))
            else -> error("Unknown checkpoint phase")
        }
    }
    runOnMainSync { activity.finish() }
    waitForIdleSync()
    return phase
}
