package org.sketchfield.prototype.editor

import android.app.Application
import android.os.Handler
import android.os.Looper
import org.sketchfield.prototype.checkpoint.EditorSession
import org.sketchfield.prototype.checkpoint.PrototypeCheckpoint
import java.nio.file.Files
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Process lifetime; neither the file owner nor its posted work belongs to an Activity. */
open class EditorApplication : Application() {
    internal fun sketchDirectory() = noBackupFilesDir.toPath().resolve("synthetic-sheet")

    // First accessed on the main thread. Even obtaining the private directory can touch storage:
    // resolve and create it only inside recovery on the one worker.
    internal val session: EditorSession by lazy(LazyThreadSafetyMode.NONE) {
        val main = Handler(Looper.getMainLooper())
        // A receipt can reach main just before its worker task returns. One queue slot suffices.
        val writer = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1)) {
            Thread(it, "synthetic-checkpoint")
        }
        val directory by lazy(LazyThreadSafetyMode.NONE) { Files.createDirectories(sketchDirectory()) }
        EditorSession(Executor { main.post(it) }, writer,
            recover = { PrototypeCheckpoint.recover(directory) },
            save = { base, capture -> PrototypeCheckpoint.save(directory, base, capture) })
    }
}
