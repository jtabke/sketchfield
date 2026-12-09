package org.sketchfield.prototype.checkpoint

import org.sketchfield.core.document.StrokeDelta
import org.sketchfield.core.document.StrokeDocument
import java.util.Collections
import java.util.concurrent.Executor

/** One live document and one file owner. Call attachments only on the session thread. [owner]
 * posts onto that thread (never inline); [writer] runs recovery and synchronous file work. */
internal class EditorSession(
    private val owner: Executor,
    private val writer: Executor,
    private val recover: () -> StrokeDocument?,
    private val trial: DeltaTrial? = null,
    private val revisionZeroIsNew: Boolean = false,
    private val save: (Long?, StrokeDocument.Snapshot) -> Long = { _, _ -> error("No checkpoint writer") },
) {
    enum class Status { INACTIVE, OPENING, OPEN_FAILED, NEW, UNSAVED, SAVE_FAILED, STROKE_LIMIT, SAVED }
    enum class EditResult { NONE, APPLIED, REFUSED }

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
            doc.revision == 0L && (acknowledged == null || revisionZeroIsNew) -> Status.NEW
            acknowledged == doc.revision -> Status.SAVED
            else -> Status.UNSAVED
        }
    }

    // OPEN_FAILED is safe to leave: no editable document was installed. In all other
    // failure states the current live revision still needs its writer and Retry.
    private val atSaveBoundary get() = !busy && when (status) {
        Status.NEW, Status.SAVED, Status.OPEN_FAILED -> true
        else -> false
    }

    val canRelease get() = attached == null && atSaveBoundary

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
        val canLeave get() = attached === this && atSaveBoundary
        // For replay and erase preview. All mutations must go through edit, including erase commit.
        val document get() = if (attached === this) this@EditorSession.document else null

        fun edit(change: (StrokeDocument) -> Unit): EditResult {
            val doc = document ?: return EditResult.NONE
            val before = doc.revision
            val accepted = trial?.edit(doc, change) ?: run { change(doc); true }
            val changed = doc.revision != before
            if (changed) {
                requestSave()
                refresh()
            }
            return when {
                !accepted -> EditResult.REFUSED
                changed -> EditResult.APPLIED
                else -> EditResult.NONE
            }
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
        io({
            recover().also { if (trial != null) checkNotNull(it) { "Missing isolated trial database" } }
        }) { restored ->
            acknowledged = restored?.revision
            document = restored ?: StrokeDocument() // Only a successful missing-file read gets here.
        }
    }

    private fun requestSave() {
        if (busy || status != Status.UNSAVED) return
        busy = true
        owner.execute {
            if (trial == null) {
                // After input returns. Capture only painter-order references to immutable strokes.
                val capture = checkNotNull(document).snapshot()
                val base = acknowledged
                io({ save(base, capture) }) { receipt ->
                    acknowledged = receipt
                    // The live revision is the one coalesced request. Capture only when free again.
                    requestSave()
                }
            } else {
                val prefix = trial.prefix()
                check(acknowledged == prefix.first().base)
                io({ trial.publish(prefix) }) { receipt ->
                    if (receipt != prefix.last().revision || acknowledged != prefix.first().base) {
                        failure = Status.SAVE_FAILED // Never release an unmatched prefix.
                    } else {
                        trial.acknowledge(prefix)
                        acknowledged = receipt
                        requestSave()
                    }
                }
            }
        }
    }

    /** Ordered-store dispatch. Count the in-flight prefix until receipt, including deletions'
     * sample references. Only wakeups coalesce, never edit effects. Defaults are for the trials. */
    class DeltaTrial(
        private val maxEdits: Int = 4,
        private val maxBytes: Long = 8_192,
        val publish: (List<StrokeDelta>) -> Long,
    ) {
        private data class Pending(val delta: StrokeDelta, val bytes: Long)
        private val pending = ArrayDeque<Pending>(maxEdits)
        private var bytes = 0L

        fun edit(doc: StrokeDocument, change: (StrokeDocument) -> Unit): Boolean {
            var cost = 0L
            return doc.recordEdits(admit = admit@{ delta ->
                if (pending.size >= maxEdits) return@admit false
                cost = 1 + 3 * 8L + 4 // Effect, base/end/allocator and row count.
                cost += 8L * delta.removed.size
                delta.layers?.forEach { cost += 12L + 3L * it.name.length }
                delta.images?.let { images ->
                    cost += 8L * images.delete.size
                    for (image in images.upsert) cost += Draft0.IMAGE_HEADER_BYTES.toLong() + image.asset.byteCount
                }
                if (cost > maxBytes - bytes) return@admit false
                for (row in delta.touched) {
                    cost += 2 * 8L + 13 + 28L * row.stroke.samples.size + 4L * row.stroke.breaks.size // ID, order, size and samples.
                    if (row.stroke.layerId != org.sketchfield.core.document.DocumentLayer.BASE_ID) cost += 8L
                    if (cost > maxBytes - bytes) return@admit false
                }
                true
            }, applied = { delta ->
                pending.addLast(Pending(delta, cost))
                bytes += cost
            }, action = change)
        }

        fun prefix(): List<StrokeDelta> = Collections.unmodifiableList(pending.map { it.delta })

        fun acknowledge(prefix: List<StrokeDelta>) {
            check(prefix.indices.all { pending[it].delta === prefix[it] })
            repeat(prefix.size) { bytes -= pending.removeFirst().bytes }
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
