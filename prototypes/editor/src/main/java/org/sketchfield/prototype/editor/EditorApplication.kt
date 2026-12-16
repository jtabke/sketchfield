package org.sketchfield.prototype.editor

import android.app.Application
import android.os.Handler
import android.os.Looper
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal enum class Sheet(val directory: String) { ORIGINAL("synthetic-sheet"), RECOVERED("recovered-sheet") }

/** Each session owns one fixed directory for its lifetime. A late receipt or save can never
 * follow the screen to a different file. No active-file pointer or intent path. */
open class EditorApplication : Application() {
    internal fun sketchDirectory(sheet: Sheet = Sheet.ORIGINAL) = noBackupFilesDir.toPath().resolve(sheet.directory)

    internal val backups by lazy(LazyThreadSafetyMode.NONE) { DocumentBackups(this) }
    internal val sketchbook by lazy(LazyThreadSafetyMode.NONE) { Sketchbook(this) }
    internal val archive by lazy(LazyThreadSafetyMode.NONE) { SketchbookArchive(this) }
    internal val session by lazy(LazyThreadSafetyMode.NONE) { newSession(Sheet.ORIGINAL) }
    internal val recoveredSession by lazy(LazyThreadSafetyMode.NONE) { newSession(Sheet.RECOVERED) }

    // Only the instrumentation Application can select a different, isolated session.
    internal open val editDispatchTrial: EditorSession? get() = null

    // First accessed on the main thread. Even obtaining the private directory can touch storage:
    // resolve and create it only inside recovery on the one worker.
    private fun newSession(sheet: Sheet): EditorSession {
        val main = Handler(Looper.getMainLooper())
        // A receipt can reach main just before its worker task returns. One queue slot suffices.
        val writer = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1)) {
            Thread(it, "synthetic-checkpoint")
        }
        val directory by lazy(LazyThreadSafetyMode.NONE) { Files.createDirectories(sketchDirectory(sheet)) }
        return EditorSession(Executor { main.post(it) }, writer,
            recover = {
                val doc = PrototypeCheckpoint.recover(directory)
                if (doc == null && sheet == Sheet.RECOVERED) throw IOException("No restored copy")
                doc?.also { ImageRaster.prepare(it.images) }
            },
            save = { base, capture -> PrototypeCheckpoint.save(directory, base, capture) })
    }
}
