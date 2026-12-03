package org.sketchfield.prototype.editor

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import org.sketchfield.core.document.PlacedStroke
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDelta
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** Test-only store for completed whole-stroke edits. All calls belong to one ordered worker. */
internal class SqliteStrokeStore private constructor(private val db: SQLiteDatabase) : Closeable {
    data class Change(
        val base: Long, val revision: Long, val nextId: Long,
        val insert: List<PlacedStroke> = emptyList(), val delete: List<Long> = emptyList(),
    )
    data class Receipt(val revision: Long, val inserted: Int, val deleted: Int, val blobBytes: Long)
    data class Settings(val version: String, val journal: String, val synchronous: Int)
    data class PageQuota(val pages: Long, val maxPages: Long, val pageSize: Long)
    class StaleBase(expected: Long, found: Long) : IOException("Stale SQLite base: expected $expected, found $found")

    fun publish(change: Change, beforeCommit: (() -> Unit)? = null): Receipt =
        publishBatch(listOf(change), beforeCommit)

    /** Apply the actual ordered effects, including edits that later undo each other. */
    fun publish(
        deltas: List<StrokeDelta>,
        observeQuota: ((PageQuota) -> Unit)? = null,
        beforeCommit: (() -> Unit)? = null,
    ): Receipt = publishBatch(deltas.map { delta ->
        if (delta.inserts) Change(delta.base, delta.revision, delta.nextId, insert = delta.touched)
        else Change(delta.base, delta.revision, delta.nextId, delete = delta.touched.map { it.stroke.id })
    }, beforeCommit, observeQuota)

    /** One outer transaction and one receipt for the whole prefix. No unrelated stroke reads. */
    private fun publishBatch(
        changes: List<Change>,
        beforeCommit: (() -> Unit)?,
        observeQuota: ((PageQuota) -> Unit)? = null,
    ): Receipt = transaction {
        require(changes.isNotEmpty())
        observeQuota?.invoke(writerPageQuota())
        var (revision, nextId) = metadata()
        var bytes = 0L
        var inserted = 0
        var deleted = 0
        for (change in changes) {
            if (change.base != revision) throw StaleBase(change.base, revision)
            require(change.revision > revision && change.revision - revision == 1L)
            require(change.nextId >= nextId && change.nextId - 1 <= change.revision)
            require(change.insert.isNotEmpty() || change.delete.isNotEmpty())

            for (id in change.delete) check(db.delete("stroke", "id = ?", arrayOf(id.toString())) == 1)
            for (row in change.insert) {
                require(row.order in 0 until change.revision && row.stroke.id in 1 until change.nextId)
                bytes += insert(row)
            }
            inserted += change.insert.size
            deleted += change.delete.size
            revision = change.revision
            nextId = change.nextId
        }
        check(db.update("document", ContentValues(2).apply {
            put("revision", revision)
            put("next_id", nextId)
        }, "slot = 1", null) == 1)
        beforeCommit?.invoke() // All effects and metadata applied, but not yet committed.
        Receipt(revision, inserted, deleted, bytes)
    }

    // Read on the transaction's writer connection, not a possible WAL reader connection.
    fun settings(): Settings = transaction {
        fun scalar(sql: String) = db.rawQuery(sql, null).use { c ->
            check(c.moveToFirst())
            c.getString(0)
        }
        Settings(scalar("SELECT sqlite_version()"), scalar("PRAGMA journal_mode"), scalar("PRAGMA synchronous").toInt())
    }

    fun pageQuota(limit: Long? = null): PageQuota = transaction { writerPageQuota(limit) }

    // max_page_count is connection-local. The setter and readback must use the PRIMARY
    // connection pinned by beginTransactionNonExclusive(), just as the batch observer does.
    private fun writerPageQuota(limit: Long? = null): PageQuota {
        check(db.inTransaction())
        fun pragma(name: String) = db.rawQuery("PRAGMA main.$name", null).use { c ->
            check(c.moveToFirst())
            c.readLong(0)
        }
        if (limit != null) {
            require(limit > 0)
            check(pragma("max_page_count = $limit") == limit) { "SQLite did not set the requested cap $limit" }
        }
        return PageQuota(pragma("page_count"), pragma("max_page_count"), pragma("page_size"))
    }

    /** Full read only for recovery/audits; never called by publish. */
    fun read(expectedKeys: List<Long>? = null): StrokeDocument {
        val (revision, nextId) = metadata()
        val rows = db.rawQuery("SELECT id, paint_order, samples FROM stroke ORDER BY paint_order", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    check(c.getType(2) == Cursor.FIELD_TYPE_BLOB)
                    val b = ByteBuffer.wrap(c.getBlob(2))
                    check(b.remaining() > 0 && b.remaining() % SAMPLE_BYTES == 0)
                    add(PlacedStroke(c.readLong(1), Stroke(c.readLong(0), List(b.remaining() / SAMPLE_BYTES) {
                        StrokeSample(Double.fromBits(b.long), Double.fromBits(b.long), b.long, Float.fromBits(b.int))
                    })))
                }
            }
        }
        if (expectedKeys != null) check(rows.map { it.order } == expectedKeys) { "Wrong stored painter keys" }
        return StrokeDocument.restoreOrdered(revision, nextId, rows)
    }

    private fun Cursor.readLong(index: Int): Long {
        check(getType(index) == Cursor.FIELD_TYPE_INTEGER)
        return getLong(index)
    }

    private fun metadata() = db.rawQuery("SELECT slot, revision, next_id FROM document", null).use { c ->
        check(c.moveToFirst() && c.readLong(0) == 1L)
        val revision = c.readLong(1)
        val nextId = c.readLong(2)
        check(!c.moveToNext() && nextId >= 1 && revision >= nextId - 1)
        revision to nextId
    }

    private fun insert(row: PlacedStroke): Int {
        val samples = row.stroke.samples
        val blob = ByteBuffer.allocate(Math.multiplyExact(samples.size, SAMPLE_BYTES))
        for (p in samples) blob.putLong(p.x.toRawBits()).putLong(p.y.toRawBits()).putLong(p.timeMs).putInt(p.pressure.toRawBits())
        db.insertOrThrow("stroke", null, ContentValues(3).apply {
            put("id", row.stroke.id)
            put("paint_order", row.order)
            put("samples", blob.array())
        })
        return blob.capacity()
    }

    private inline fun <T> transaction(action: () -> T): T {
        check(!db.inTransaction()) { "A receipt must describe an outer transaction" }
        db.beginTransactionNonExclusive()
        var original: Throwable? = null
        try {
            return action().also { db.setTransactionSuccessful() }
        } catch (failure: Throwable) {
            original = failure
            throw failure
        } finally {
            try {
                db.endTransaction() // May throw; never return a receipt before this finishes.
            } catch (cleanup: Throwable) {
                // SQLite can roll back on FULL before Android tries its own ROLLBACK.
                val failure = original ?: throw cleanup
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
        }
    }

    override fun close() = db.close()

    companion object {
        private const val SAMPLE_BYTES = 8 + 8 + 8 + 4

        fun open(file: File): SqliteStrokeStore = SqliteStrokeStore(SQLiteDatabase.openDatabase(
            file, SQLiteDatabase.OpenParams.Builder()
                .addOpenFlags(SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
                .setSynchronousMode("FULL") // Do not take Android's usual WAL sync relaxation.
                // Android's default handler deletes corrupt databases. Preserve this slot and fail.
                .setErrorHandler { throw SQLiteDatabaseCorruptException("Unreadable trial database; not replaced") }
                .build(),
        ))

        fun seed(file: File, capture: StrokeDocument.Snapshot) {
            check(file.createNewFile())
            open(file).use { store ->
                store.transaction {
                    store.db.execSQL("CREATE TABLE document (slot INTEGER PRIMARY KEY CHECK (slot = 1), revision INTEGER NOT NULL, next_id INTEGER NOT NULL)")
                    store.db.execSQL("CREATE TABLE stroke (id INTEGER PRIMARY KEY, paint_order INTEGER NOT NULL UNIQUE, samples BLOB NOT NULL)")
                    store.db.execSQL("INSERT INTO document VALUES (1, ?, ?)", arrayOf(capture.revision, capture.nextId))
                    capture.strokes.forEachIndexed { order, stroke -> store.insert(PlacedStroke(order.toLong(), stroke)) }
                }
            }
        }
    }
}
