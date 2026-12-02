package org.sketchfield.prototype.checkpoint

import org.sketchfield.core.document.StrokeDocument
import java.util.concurrent.Executor

/** One live document and one file owner. Call attachments only on the session thread. [owner]
 * posts onto that thread (never inline); [writer] runs recovery and synchronous file work. */
internal class EditorSession(
    private val owner: Executor,
    private val writer: Executor,
    private val recover: () -> StrokeDocument?,
    private val save: (Long?, StrokeDocument.Snapshot) -> Long,
) {
    enum class Status { INACTIVE, OPENING, OPEN_FAILED, NEW, UNSAVED, SAVE_FAILED, STROKE_LIMIT, SAVED }

    private var document: StrokeDocument? = null
    private var attached: Attachment? = null
    private var busy = false // Includes the posted capture, I/O and its as-yet-undelivered receipt.
    private var failure: Status? = null
    var acknowledged: Long? = null // null means no recovered file and no successful write.
        private set

    private val status: Status get() {
        failure?.let { return it }
        val doc = document ?: return Status.OPENING
        return when {
            acknowledged == doc.revision -> Status.SAVED
            acknowledged == null && doc.revision == 0L -> Status.NEW
            else -> Status.UNSAVED
        }
    }

    init { open() }

    fun attach(render: (Attachment) -> Unit): Attachment {
        val previous = attached
        val next = Attachment(render)
        attached = next
        previous?.refresh() // Revoke its gesture and controls, even if its detach comes later.
        next.refresh()
        return next
    }

    inner class Attachment internal constructor(private val render: (Attachment) -> Unit) {
        val status get() = if (attached === this) this@EditorSession.status else Status.INACTIVE
        // For replay and erase preview. All mutations must go through edit, including erase commit.
        val document get() = if (attached === this) this@EditorSession.document else null

        fun edit(change: (StrokeDocument) -> Unit) {
            val doc = document ?: return
            val before = doc.revision
            change(doc)
            if (doc.revision == before) return
            requestSave()
            refresh()
        }

        fun retry() {
            if (attached !== this || failure == null) return
            failure = null
            if (document == null) open() else requestSave()
            refresh()
        }

        fun detach() {
            if (attached === this) {
                attached = null
                refresh()
            }
        }

        internal fun refresh() = render(this)
    }

    private fun open() {
        busy = true
        io(recover) { restored ->
            acknowledged = restored?.revision
            document = restored ?: StrokeDocument() // Only a successful missing-file read gets here.
        }
    }

    private fun requestSave() {
        if (busy || status != Status.UNSAVED) return
        busy = true
        owner.execute {
            // After input returns. Capture only painter-order references to immutable strokes.
            val capture = checkNotNull(document).snapshot()
            val base = acknowledged
            io({ save(base, capture) }) { receipt ->
                acknowledged = receipt
                // If edits arrived, the live revision is the one coalesced request. No intervening
                // jobs or snapshots: capture the latest state once the writer is available again.
                requestSave()
            }
        }
    }

    private fun <T> io(work: () -> T, success: (T) -> Unit) {
        writer.execute {
            val value = try {
                work()
            } catch (error: Exception) {
                owner.execute {
                    busy = false
                    // Keep edits/base. Do not spin or retry on another pen event.
                    failure = when {
                        document == null -> Status.OPEN_FAILED
                        error is Draft0.StrokeLimitExceeded -> Status.STROKE_LIMIT
                        else -> Status.SAVE_FAILED
                    }
                    attached?.refresh()
                }
                return@execute
            }
            owner.execute {
                busy = false
                success(value)
                attached?.refresh() // Never a callback captured from an earlier Activity.
            }
        }
    }
}
