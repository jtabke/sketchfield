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
 * - Debounced SQLite WAL autosaves (3.5 s idle)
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

    private data class PersistedState(
        val notebookId: String,
        val docIdentity: Int,
        val revision: Long,
    )

    private val saveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SketchfieldSave").apply { isDaemon = true }
    }
    private val workerRenderer = StrokeRenderer()
    private var autosaveState: AutosaveState = AutosaveState.Clean
    @Volatile private var lastPersisted: PersistedState? = null
    @Volatile private var lastPersistedRevision: Long = -1L
    @Volatile private var lastThumbnailState: PersistedState? = null
    private var dirtyDocIdentity: Int = 0
    private var queuedSave: PersistedState? = null

    private val autosaveRunnable = Runnable {
        val pending = autosaveState as? AutosaveState.Debouncing ?: return@Runnable
        autosaveState = AutosaveState.Clean
        val curId = currentNotebookId() ?: return@Runnable
        if (curId != pending.notebookId) return@Runnable
        val doc = canvasView.document
        val docId = System.identityHashCode(doc)
        val snap = doc.snapshot()
        if (isPersisted(curId, docId, snap.revision)) return@Runnable
        queuedSave = PersistedState(curId, docId, snap.revision)
        saveExecutor.execute {
            runCatching {
                store.saveSnapshot(curId, snap)
                markPersisted(curId, docId, snap.revision)
            }
        }
    }

    private fun isPersisted(notebookId: String, docIdentity: Int, revision: Long): Boolean {
        val p = lastPersisted ?: return false
        return p.revision == revision && p.docIdentity == docIdentity && p.notebookId == notebookId
    }

    private fun markPersisted(notebookId: String, docIdentity: Int, revision: Long) {
        lastPersisted = PersistedState(notebookId, docIdentity, revision)
        lastPersistedRevision = revision
    }

    fun scheduleAutosave() {
        val id = currentNotebookId() ?: return
        dirtyDocIdentity = System.identityHashCode(canvasView.document)
        // Coalesce rapid consecutive strokes into one background SQLite write after 3.5s pause.
        canvasView.removeCallbacks(autosaveRunnable)
        autosaveState = AutosaveState.Debouncing(id)
        canvasView.postDelayed(autosaveRunnable, AUTOSAVE_DEBOUNCE_MS)
    }

    fun flushSaveSync() {
        val wasDebouncing = autosaveState is AutosaveState.Debouncing
        if (wasDebouncing) {
            canvasView.removeCallbacks(autosaveRunnable)
            autosaveState = AutosaveState.Clean
        }
        val id = currentNotebookId() ?: return
        val doc = canvasView.document
        val docId = System.identityHashCode(doc)
        val rev = doc.revision
        if (isPersisted(id, docId, rev)) return
        // Freshly opened notebook with zero mutations since load: record clean baseline and skip SQLite write.
        if (!wasDebouncing && docId != dirtyDocIdentity && lastPersisted?.docIdentity != docId) {
            markPersisted(id, docId, rev)
            return
        }
        // If autosaveRunnable already queued this exact revision, await completion without writing twice.
        val queued = queuedSave
        if (!wasDebouncing && queued != null && queued.notebookId == id && queued.docIdentity == docId && queued.revision == rev) {
            runCatching { saveExecutor.submit {}.get() }
            if (isPersisted(id, docId, rev)) return
        }
        val snap = doc.snapshot()
        // Submit onto the single-threaded FIFO saveExecutor and await completion so any older
        // queued async write finishes BEFORE this latest snapshot commits (zero stale overwrite).
        runCatching {
            saveExecutor.submit {
                runCatching {
                    store.saveSnapshot(id, snap)
                    markPersisted(id, docId, snap.revision)
                }
            }.get()
        }.onFailure {
            runCatching {
                store.saveSnapshot(id, snap)
                markPersisted(id, docId, snap.revision)
            }
        }
    }

    fun saveThumbnailAsync() {
        val id = currentNotebookId() ?: return
        val thumbFile = store.thumbnailFile(id)
        val doc = canvasView.document
        val docIdentity = System.identityHashCode(doc)
        val thumbState = PersistedState(id, docIdentity, doc.revision)
        if (lastThumbnailState == thumbState && thumbFile.exists()) return
        val snap = doc.snapshot()
        if (snap.objects.isEmpty()) {
            saveExecutor.execute {
                runCatching {
                    if (thumbFile.exists()) thumbFile.delete()
                    if (lastThumbnailState?.notebookId == id) lastThumbnailState = null
                }
            }
            return
        }
        val camSnap = canvasView.camera.copy()
        val viewW = canvasView.width
        val viewH = canvasView.height
        val paperTone = canvasView.toolState.paperTone
        val paperPattern = canvasView.paperPattern
        saveExecutor.execute {
            runCatching {
                val bmp = try {
                    workerRenderer.renderSnapshotBitmap(
                        snap = snap,
                        camera = camSnap,
                        viewW = viewW,
                        viewH = viewH,
                        paperTone = paperTone,
                        paperPattern = paperPattern,
                        maxDim = 360,
                        docIdentity = docIdentity,
                    )
                } finally {
                    runCatching { workerRenderer.clearGeometryCache() }
                }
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
                    lastThumbnailState = thumbState
                } finally {
                    bmp.recycle()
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
        runCatching { workerRenderer.clearGeometryCache() }
    }

    companion object {
        private const val AUTOSAVE_DEBOUNCE_MS = 3500L
    }
}
