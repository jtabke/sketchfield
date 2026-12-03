package org.sketchfield.prototype.editor

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** Test-only store for completed whole-stroke edits. All calls belong to one ordered worker. */
internal class SqliteStrokeStore private constructor(private val db: SQLiteDatabase) : Closeable {
    data class Placed(val order: Long, val stroke: Stroke)
    data class Change(
        val base: Long, val revision: Long, val nextId: Long,
        val insert: List<Placed> = emptyList(), val delete: List<Long> = emptyList(),
    )
    data class Receipt(val revision: Long, val inserted: Int, val deleted: Int, val blobBytes: Long)
    data class Settings(val version: String, val journal: String, val synchronous: Int)
    class StaleBase(expected: Long, found: Long) : IOException("Stale SQLite base: expected $expected, found $found")

    /** Caller supplies touched records with stable order keys. Undo uses the original key, not
     * today's list position. No full capture, diff, or read of unrelated stroke records here. */
    fun publish(change: Change, beforeCommit: (() -> Unit)? = null): Receipt = transaction {
        val (revision, nextId) = metadata()
        if (change.base != revision) throw StaleBase(change.base, revision)
        require(change.revision > revision && change.revision - revision == 1L)
        require(change.nextId >= nextId && change.nextId - 1 <= change.revision)
        require(change.insert.isNotEmpty() || change.delete.isNotEmpty())

        for (id in change.delete) check(db.delete("stroke", "id = ?", arrayOf(id.toString())) == 1)
        var bytes = 0L
        for (row in change.insert) {
            require(row.order >= 0 && row.stroke.id in 1 until change.nextId)
            bytes += insert(row)
        }
        check(db.update("document", ContentValues(2).apply {
            put("revision", change.revision)
            put("next_id", change.nextId)
        }, "slot = 1", null) == 1)
        beforeCommit?.invoke() // Changes and metadata applied, but not yet committed.
        Receipt(change.revision, change.insert.size, change.delete.size, bytes)
    }

    // Read on the transaction's writer connection, not a possible WAL reader connection.
    fun settings(): Settings = transaction {
        fun scalar(sql: String) = db.rawQuery(sql, null).use { c ->
            check(c.moveToFirst())
            c.getString(0)
        }
        Settings(scalar("SELECT sqlite_version()"), scalar("PRAGMA journal_mode"), scalar("PRAGMA synchronous").toInt())
    }

    /** Full read only for audits; never called by publish. */
    fun read(): StrokeDocument {
        val (revision, nextId) = metadata()
        val rows = db.rawQuery("SELECT id, samples FROM stroke ORDER BY paint_order", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val b = ByteBuffer.wrap(c.getBlob(1))
                    check(b.remaining() > 0 && b.remaining() % SAMPLE_BYTES == 0)
                    add(Stroke(c.getLong(0), List(b.remaining() / SAMPLE_BYTES) {
                        StrokeSample(Double.fromBits(b.long), Double.fromBits(b.long), b.long, Float.fromBits(b.int))
                    }))
                }
            }
        }
        return StrokeDocument(revision, nextId, rows)
    }

    private fun metadata() = db.rawQuery("SELECT revision, next_id FROM document WHERE slot = 1", null).use { c ->
        check(c.moveToFirst())
        c.getLong(0) to c.getLong(1)
    }

    private fun insert(row: Placed): Int {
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
        db.beginTransactionNonExclusive()
        try {
            return action().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction() // May throw; never return a receipt before this finishes.
        }
    }

    override fun close() = db.close()

    companion object {
        private const val SAMPLE_BYTES = 8 + 8 + 8 + 4

        fun open(file: File): SqliteStrokeStore = SqliteStrokeStore(SQLiteDatabase.openDatabase(
            file, SQLiteDatabase.OpenParams.Builder()
                .addOpenFlags(SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
                .setSynchronousMode("FULL") // Do not take Android's usual WAL sync relaxation.
                .build(),
        ))

        fun seed(file: File, capture: StrokeDocument.Snapshot) {
            check(file.createNewFile())
            open(file).use { store ->
                store.transaction {
                    store.db.execSQL("CREATE TABLE document (slot INTEGER PRIMARY KEY CHECK (slot = 1), revision INTEGER NOT NULL, next_id INTEGER NOT NULL)")
                    store.db.execSQL("CREATE TABLE stroke (id INTEGER PRIMARY KEY, paint_order INTEGER NOT NULL UNIQUE, samples BLOB NOT NULL)")
                    store.db.execSQL("INSERT INTO document VALUES (1, ?, ?)", arrayOf(capture.revision, capture.nextId))
                    capture.strokes.forEachIndexed { order, stroke -> store.insert(Placed(order.toLong(), stroke)) }
                }
            }
        }
    }
}
