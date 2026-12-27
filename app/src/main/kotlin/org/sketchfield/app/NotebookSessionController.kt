package org.sketchfield.app

import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.sketchfield.platform.android.SqliteNotebookStore
import org.sketchfield.platform.android.StrokeRenderer

/**
 * Owns background persistence for the active notebook in [StudioActivity]:
 * - Debounced SQLite WAL autosaves (1.2 s idle)
 * - FIFO-ordered synchronous flush on pause/switch
 * - Off-UI-thread atomic PNG thumbnail generation
 */
internal class NotebookSessionController(
    private val store: SqliteNotebookStore,
    private val canvasView: SketchCanvasView,
    private val currentNotebookId: () -> String?,
    private val onThumbnailSaved: () -> Unit,
) {
    private sealed interface AutosaveState {
        data object Clean : AutosaveState
        data class Debouncing(val notebookId: String) : AutosaveState
    }

    private val saveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SketchfieldSave").apply { isDaemon = true }
    }
    private var autosaveState: AutosaveState = AutosaveState.Clean
    private val autosaveRunnable = Runnable {
        val pending = autosaveState as? AutosaveState.Debouncing ?: return@Runnable
        autosaveState = AutosaveState.Clean
        val curId = currentNotebookId() ?: return@Runnable
        if (curId != pending.notebookId) return@Runnable
        val snap = canvasView.document.snapshot()
        saveExecutor.execute { runCatching { store.saveSnapshot(curId, snap) } }
    }

    fun scheduleAutosave() {
        val id = currentNotebookId() ?: return
        // Coalesce rapid consecutive strokes into one background SQLite write after 1.2s pause.
        canvasView.removeCallbacks(autosaveRunnable)
        autosaveState = AutosaveState.Debouncing(id)
        canvasView.postDelayed(autosaveRunnable, AUTOSAVE_DEBOUNCE_MS)
    }

    fun flushSaveSync() {
        if (autosaveState is AutosaveState.Debouncing) {
            canvasView.removeCallbacks(autosaveRunnable)
            autosaveState = AutosaveState.Clean
        }
        val id = currentNotebookId() ?: return
        val snap = canvasView.document.snapshot()
        // Submit onto the single-threaded FIFO saveExecutor and await completion so any older
        // queued async write finishes BEFORE this latest snapshot commits (zero stale overwrite).
        runCatching {
            saveExecutor.submit { runCatching { store.saveSnapshot(id, snap) } }.get()
        }.onFailure {
            runCatching { store.saveSnapshot(id, snap) }
        }
    }

    fun saveThumbnailAsync() {
        val id = currentNotebookId() ?: return
        val thumbFile = store.thumbnailFile(id)
        val snap = canvasView.document.snapshot()
        if (snap.objects.isEmpty()) {
            saveExecutor.execute { runCatching { if (thumbFile.exists()) thumbFile.delete() } }
            return
        }
        val camSnap = canvasView.camera.copy()
        val viewW = canvasView.width
        val viewH = canvasView.height
        val paperTone = canvasView.toolState.paperTone
        val paperPattern = canvasView.paperPattern
        saveExecutor.execute {
            runCatching {
                val bgRenderer = StrokeRenderer()
                val bmp = SketchCanvasView.renderSnapshotBitmap(
                    snap = snap,
                    camera = camSnap,
                    viewW = viewW,
                    viewH = viewH,
                    paperTone = paperTone,
                    paperPattern = paperPattern,
                    strokeRenderer = bgRenderer,
                    maxDim = 360,
                )
                try {
                    thumbFile.parentFile?.mkdirs()
                    val tmp = File(thumbFile.parentFile, "thumb.png.tmp")
                    FileOutputStream(tmp).use { out ->
                        bmp.compress(Bitmap.CompressFormat.PNG, 92, out)
                    }
                    if (!tmp.renameTo(thumbFile)) {
                        tmp.copyTo(thumbFile, overwrite = true)
                        tmp.delete()
                    }
                } finally {
                    bmp.recycle()
                    bgRenderer.clearGeometryCache()
                }
                canvasView.post(onThumbnailSaved)
            }
        }
    }

    fun shutdown() {
        canvasView.removeCallbacks(autosaveRunnable)
        autosaveState = AutosaveState.Clean
        saveExecutor.shutdown()
        runCatching { saveExecutor.awaitTermination(2L, TimeUnit.SECONDS) }
    }

    companion object {
        private const val AUTOSAVE_DEBOUNCE_MS = 1200L
    }
}
