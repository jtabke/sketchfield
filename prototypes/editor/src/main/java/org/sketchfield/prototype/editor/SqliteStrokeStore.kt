package org.sketchfield.prototype.editor

import android.content.ContentValues
import android.database.Cursor
import android.database.CursorWindow
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import org.sketchfield.core.document.DocumentImage
import org.sketchfield.core.document.DocumentLayer
import org.sketchfield.core.document.DocumentText
import org.sketchfield.core.document.ImageAsset
import org.sketchfield.core.document.ImageDelta
import org.sketchfield.core.document.PlacedStroke
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDelta
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.document.TextDelta
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.InkColor
import org.sketchfield.prototype.backup.PortableBackup
import org.sketchfield.prototype.checkpoint.Draft0
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Incremental store for completed whole-stroke edits. All calls belong to one ordered worker. */
internal class SqliteStrokeStore private constructor(private val db: SQLiteDatabase) : Closeable {
    data class Change(
        val base: Long, val revision: Long, val nextId: Long,
        val insert: List<PlacedStroke> = emptyList(), val delete: List<Long> = emptyList(),
        val layers: List<DocumentLayer>? = null,
        val images: ImageDelta? = null,
        val texts: TextDelta? = null,
    )
    data class Receipt(val revision: Long, val inserted: Int, val deleted: Int, val blobBytes: Long)
    data class Settings(val version: String, val journal: String, val synchronous: Int,
        val pageSize: Int, val walAutocheckpoint: Int, val sourceId: String)
    enum class Mode(val journal: String, val sync: String, val synchronous: Int) {
        WAL_FULL("WAL", "FULL", 2),
        DELETE_EXTRA("DELETE", "EXTRA", 3),
    }
    data class PageQuota(val pages: Long, val maxPages: Long, val pageSize: Long)
    class StaleBase(expected: Long, found: Long) : IOException("Stale SQLite base: expected $expected, found $found")
    class BackupLimit(val axis: String, val count: Long) : PortableBackup.TooLarge("Draft 0 $axis limit exceeded: $count")

    fun publish(change: Change, beforeCommit: (() -> Unit)? = null): Receipt =
        publishBatch(listOf(change), beforeCommit)

    /** Apply the actual ordered effects, including edits that later undo each other. */
    fun publish(
        deltas: List<StrokeDelta>,
        observeQuota: ((PageQuota) -> Unit)? = null,
        beforeCommit: (() -> Unit)? = null,
    ): Receipt = publishBatch(deltas.map { delta ->
        Change(delta.base, delta.revision, delta.nextId,
            insert = if (delta.inserts) delta.touched else emptyList(),
            delete = (if (delta.inserts) delta.removed else delta.touched).map { it.stroke.id },
            layers = delta.layers, images = delta.images, texts = delta.texts)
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
            require(change.revision > revision)
            require(change.nextId >= nextId && change.nextId - 1 <= change.revision)
            require(change.insert.isNotEmpty() || change.delete.isNotEmpty() || change.layers != null ||
                change.images != null || change.texts != null)

            for (id in change.delete) check(db.delete("stroke", "id = ?", arrayOf(id.toString())) == 1)
            for (row in change.insert) {
                require(row.order in 0 until change.revision && row.stroke.id in 1 until change.nextId)
                bytes += insert(row)
            }
            change.layers?.let(::writeLayers)
            change.images?.let { images ->
                ensureImageTable()
                for (id in images.delete) check(db.delete("image", "id = ?", arrayOf(id.toString())) == 1)
                for (image in images.upsert) {
                    require(image.id in 1 until change.nextId)
                    writeImage(image)
                }
            }
            change.texts?.let { texts ->
                ensureTextTable()
                for (id in texts.delete) check(db.delete("texts", "id = ?", arrayOf(id.toString())) == 1)
                for (text in texts.upsert) {
                    require(text.id in 1 until change.nextId)
                    writeText(text)
                }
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
        Settings(scalar("SELECT sqlite_version()"), scalar("PRAGMA main.journal_mode"),
            scalar("PRAGMA synchronous").toInt(), scalar("PRAGMA main.page_size").toInt(),
            scalar("PRAGMA wal_autocheckpoint").toInt(), scalar("SELECT sqlite_source_id()"))
    }

    /** Cheap after-commit check on the primary: metadata and the one affected stroke, not the table. */
    fun checkApplied(delta: StrokeDelta) = transaction {
        val want = delta.touched.single()
        check(metadata() == (delta.revision to delta.nextId))
        db.rawQuery("SELECT paint_order, samples FROM stroke WHERE id = ?", arrayOf(want.stroke.id.toString())).use { c ->
            check(c.moveToFirst() == delta.inserts)
            if (delta.inserts) check(c.readLong(0) == want.order && c.getType(1) == Cursor.FIELD_TYPE_BLOB &&
                c.getBlob(1).contentEquals(sampleBlob(want.stroke)) && !c.moveToNext())
        }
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
    fun read(expectedKeys: List<Long>? = null): StrokeDocument = recover { rows ->
        if (expectedKeys != null) check(rows.map { it.order } == expectedKeys) { "Wrong stored painter keys" }
    }

    // Avoid even an idle pooled reader in the writer stream. Return the recovered rows so key
    // comparison can stay out of the recovery clock.
    fun readOnWriter(): Pair<StrokeDocument, List<PlacedStroke>> = transaction {
        lateinit var rows: List<PlacedStroke>
        val doc = recover { rows = it }
        doc to rows
    }

    /** One consistent read on the retained primary between publishes. No stream or cursor escapes. */
    fun captureBackup(savedRevision: Long, onRows: () -> Unit = {}): StrokeDocument.Snapshot = transaction {
        val (revision, nextId) = metadata()
        if (revision != savedRevision) throw PortableBackup.RevisionChanged()
        val strokes = scalar("SELECT count(*) FROM (SELECT 1 FROM stroke LIMIT ${Draft0.MAX_STROKES + 1})")
        if (strokes > Draft0.MAX_STROKES) throw BackupLimit("strokes", strokes)
        val maxSamples = Draft0.MAX_SAMPLES.toLong()
        val samples = countBackupSamples()
        if (samples > maxSamples) throw BackupLimit("samples", samples)
        val rows = readRows(onRows, maxSamples)
        StrokeDocument.restoreOrdered(revision, nextId, rows, readLayers(), readImages(), readTexts()).snapshot()
    }

    /** Count on the same save snapshot. Read only BLOB lengths and, for extended rows, the
     * fixed header; contour indices and all coordinate/pressure payload stay out of this cursor. */
    private fun countBackupSamples(): Long = db.rawQuery(
        "SELECT length(samples), CASE WHEN length(samples) % $SAMPLE_BYTES = 0 THEN NULL " +
            "ELSE substr(samples, 1, 29) END FROM stroke", null,
    ).use { c ->
        var total = 0L
        while (c.moveToNext()) {
            val bytes = c.readLong(0)
            check(bytes in SAMPLE_BYTES.toLong()..MAX_PENDING_BYTES) { "Stroke blob outside supported size" }
            val extension = if (bytes % SAMPLE_BYTES == 0L) 0L else {
                val header = ByteBuffer.wrap(c.getBlob(1))
                val tag = header.get(0).toInt()
                val (size, breaks) = when (tag) {
                    0x76 -> 29L to header.getInt(25)
                    0x75 -> 21L to header.getInt(17)
                    0x74 -> 17L to header.getInt(13)
                    0x73 -> 9L to header.getInt(5)
                    in 0x70..0x72 -> 5L to header.getInt(1)
                    else -> error("Unknown stroke header")
                }
                check(breaks >= 0)
                val sampleBytes = bytes - size - breaks * 4L
                check(sampleBytes > 0 && sampleBytes % SAMPLE_BYTES == 0L && breaks < sampleBytes / SAMPLE_BYTES)
                size + breaks * 4L
            }
            total += (bytes - extension) / SAMPLE_BYTES
        }
        total
    }

    private fun scalar(sql: String) = db.rawQuery(sql, null).use { c ->
        check(c.moveToFirst())
        c.readLong(0)
    }

    private inline fun recover(captureRows: (List<PlacedStroke>) -> Unit): StrokeDocument {
        val (revision, nextId) = metadata()
        val rows = readRows()
        captureRows(rows)
        return StrokeDocument.restoreOrdered(revision, nextId, rows, readLayers(), readImages(), readTexts())
    }

    private fun ensureTextTable() = db.execSQL(
        "CREATE TABLE IF NOT EXISTS texts (id INTEGER PRIMARY KEY, layer_id INTEGER NOT NULL, " +
            "x REAL NOT NULL, y REAL NOT NULL, font_size REAL NOT NULL, color INTEGER NOT NULL, text TEXT NOT NULL)",
    )

    private fun writeText(item: DocumentText) {
        db.replaceOrThrow("texts", null, ContentValues(7).apply {
            put("id", item.id)
            put("layer_id", item.layerId)
            put("x", item.x)
            put("y", item.y)
            put("font_size", item.fontSize.toDouble())
            put("color", item.color.wire)
            put("text", item.text)
        })
    }

    private fun readTexts(): List<DocumentText> {
        if (scalar("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'texts'") == 0L) return emptyList()
        require(scalar("SELECT count(*) FROM texts") <= DocumentText.MAX_TEXTS)
        return db.rawQuery("SELECT id, layer_id, x, y, font_size, color, text FROM texts ORDER BY id", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(DocumentText(
                        id = c.readLong(0),
                        layerId = c.readLong(1),
                        x = c.getDouble(2),
                        y = c.getDouble(3),
                        text = c.getString(6),
                        fontSize = c.getDouble(4).toFloat(),
                        color = InkColor.decode(c.readLong(5).toInt()),
                    ))
                }
            }
        }
    }

    private fun ensureImageTable() = db.execSQL(
        "CREATE TABLE IF NOT EXISTS image (id INTEGER PRIMARY KEY, record BLOB NOT NULL)",
    )

    private fun writeImage(image: DocumentImage) {
        val bytes = ByteArrayOutputStream(Draft0.IMAGE_HEADER_BYTES + image.asset.byteCount)
        DataOutputStream(bytes).use { Draft0.writeImage(it, image) }
        db.replaceOrThrow("image", null, ContentValues(2).apply {
            put("id", image.id)
            put("record", bytes.toByteArray())
        })
    }

    private fun readImages(): List<DocumentImage> {
        if (scalar("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'image'") == 0L) return emptyList()
        require(scalar("SELECT count(*) FROM image") <= ImageAsset.MAX_IMAGES)
        require(scalar("SELECT coalesce(max(length(record)), 0) FROM image") <= Draft0.IMAGE_HEADER_BYTES + ImageAsset.MAX_BYTES)
        return db.rawQuery("SELECT id, record FROM image ORDER BY id", null).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val id = cursor.readLong(0)
                    DataInputStream(cursor.getBlob(1).inputStream()).use {
                        val image = Draft0.readImage(it)
                        require(image.id == id && it.read() == -1)
                        add(image)
                    }
                }
            }
        }
    }

    private fun readLayers(): List<DocumentLayer> {
        if (scalar("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'layers'") == 0L) {
            return DocumentLayer.DEFAULT
        }
        return db.rawQuery("SELECT id, name, flags FROM layers ORDER BY stack_order LIMIT ${DocumentLayer.LIMIT + 1}", null)
            .use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        val flags = cursor.readLong(2)
                        val base = flags and 3L
                        val rawOpacity = flags ushr 8
                        check((flags and 0xFFL) in 0L..3L && rawOpacity in 0L..254L && (flags ushr 16) == 0L)
                        val opacity = if (rawOpacity == 0L) 1f else (rawOpacity / 255f).coerceIn(DocumentLayer.MIN_OPACITY, 1f)
                        add(DocumentLayer(cursor.readLong(0), cursor.getString(1), base and 1L != 0L, base and 2L != 0L, opacity))
                    }
                }
            }
    }

    private fun writeLayers(layers: List<DocumentLayer>) {
        // Legacy DBs implicitly have Layer 1; add the table only inside a real layer edit or seed.
        db.execSQL("CREATE TABLE IF NOT EXISTS layers (id INTEGER PRIMARY KEY, stack_order INTEGER NOT NULL UNIQUE, " +
            "name TEXT NOT NULL, flags INTEGER NOT NULL)")
        db.delete("layers", null, null)
        for ((position, layer) in layers.withIndex()) {
            val opacityBits = if (layer.opacity < 1f) ((layer.opacity * 255f).roundToInt().coerceIn(26, 254) shl 8) else 0
            val flags = (if (layer.visible) 1 else 0) or (if (layer.locked) 2 else 0) or opacityBits
            db.insertOrThrow("layers", null, ContentValues(4).apply {
                put("id", layer.id)
                put("stack_order", position)
                put("name", layer.name)
                put("flags", flags)
            })
        }
    }

    private fun readRows(onRows: () -> Unit = {}, sampleLimit: Long = Long.MAX_VALUE): List<PlacedStroke> {
        // A single valid Draft 0 stroke can exceed Android's default cursor window.
        // Size the window for this read, not for every sketch or write transaction.
        val largest = scalar("SELECT coalesce(max(length(samples)), 0) FROM stroke")
        if (largest !in 0..MAX_PENDING_BYTES) throw IOException("Stroke blob outside supported size")
        onRows()
        return db.rawQuery("SELECT id, paint_order, samples FROM stroke ORDER BY paint_order", null).use { c ->
            (c as SQLiteCursor).window = CursorWindow("sketchfield-strokes", maxOf(2L * 1_024 * 1_024, largest + 4_096))
            buildList {
                var totalSamples = 0L
                while (c.moveToNext()) {
                    check(c.getType(2) == Cursor.FIELD_TYPE_BLOB)
                    val b = ByteBuffer.wrap(c.getBlob(2))
                    var size = PenSize.MEDIUM
                    var style = InkStyle.PEN
                    var color = InkColor.BLACK
                    var breaks: Set<Int> = emptySet()
                    var layer = DocumentLayer.BASE_ID
                    var widthScale = 1f
                    var groupId = 0L
                    if (b.remaining() % SAMPLE_BYTES != 0) {
                        check(b.remaining() >= 5 + SAMPLE_BYTES)
                        val tag = b.get().toInt()
                        if (tag == 0x73 || tag == 0x74 || tag == 0x75 || tag == 0x76) {
                            val minHeader = when (tag) {
                                0x76 -> 28
                                0x75 -> 20
                                0x74 -> 16
                                else -> 8
                            }
                            check(b.remaining() >= minHeader + SAMPLE_BYTES)
                            size = PenSize.decode(b.get().toInt())
                            style = InkStyle.decode(b.get().toInt())
                            color = InkColor.decode(b.get().toInt())
                            check(b.get().toInt() == 0) // Reserved extension flags.
                            if (tag >= 0x74) layer = b.long
                            if (tag >= 0x75) {
                                widthScale = Float.fromBits(b.int)
                                check(widthScale.isFinite() && widthScale > 0f)
                            }
                            if (tag == 0x76) {
                                groupId = b.long
                                check(groupId >= 0L)
                            }
                        } else {
                            check(tag in 0x70..0x72)
                            size = PenSize.decode(tag - 0x70)
                        }
                        val count = b.int
                        check(count in 0..((b.remaining() - SAMPLE_BYTES) / 4))
                        val bytes = b.remaining() - count * 4
                        check(bytes % SAMPLE_BYTES == 0 && count < bytes / SAMPLE_BYTES)
                        breaks = buildSet {
                            var previous = 0
                            repeat(count) {
                                val index = b.int
                                check(index > previous && index < bytes / SAMPLE_BYTES)
                                add(index)
                                previous = index
                            }
                        }
                    }
                    check(b.remaining() > 0 && b.remaining() % SAMPLE_BYTES == 0)
                    val points = b.remaining() / SAMPLE_BYTES
                    totalSamples += points
                    if (totalSamples > sampleLimit) throw BackupLimit("samples", totalSamples)
                    val xs = DoubleArray(points)
                    val ys = DoubleArray(points)
                    val times = LongArray(points)
                    val pressures = FloatArray(points)
                    for (k in 0 until points) {
                        xs[k] = Double.fromBits(b.long)
                        ys[k] = Double.fromBits(b.long)
                        times[k] = b.long
                        pressures[k] = Float.fromBits(b.int)
                    }
                    add(PlacedStroke(c.readLong(1), Stroke.fromArrays(c.readLong(0), xs, ys, times, pressures,
                        size, breaks, style, color, layer, widthScale, groupId)))
                }
            }
        }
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

    private fun sampleBlob(stroke: Stroke): ByteArray {
        val grouped = stroke.groupId != 0L
        val scaled = stroke.widthScale != 1f
        val hasColorStyle = stroke.style != InkStyle.PEN || stroke.color != InkColor.BLACK
        val layered = stroke.layerId != DocumentLayer.BASE_ID
        val header = when {
            grouped -> 29
            scaled -> 21
            layered -> 17
            hasColorStyle -> 9
            stroke.size != PenSize.MEDIUM || stroke.breaks.isNotEmpty() -> 5
            else -> 0
        }
        val count = stroke.sampleCount
        val bytes = count * SAMPLE_BYTES.toLong() + header + stroke.breaks.size * 4L
        require(bytes <= MAX_PENDING_BYTES) { "Stroke blob outside supported size" }
        val blob = ByteBuffer.allocate(bytes.toInt())
        if (header != 0) {
            if (hasColorStyle || layered || scaled || grouped) {
                val tag = when {
                    grouped -> 0x76
                    scaled -> 0x75
                    layered -> 0x74
                    else -> 0x73
                }
                blob.put(tag.toByte())
                    .put(stroke.size.wire.toByte()).put(stroke.style.wire.toByte())
                    .put(stroke.color.wire.toByte()).put(0.toByte())
                if (tag >= 0x74) blob.putLong(stroke.layerId)
                if (tag >= 0x75) blob.putInt(stroke.widthScale.toRawBits())
                if (tag == 0x76) blob.putLong(stroke.groupId)
            } else blob.put((0x70 + stroke.size.wire).toByte())
            blob.putInt(stroke.breaks.size)
            for (index in stroke.breaks) blob.putInt(index)
        }
        for (i in 0 until count) {
            blob.putLong(stroke.x(i).toRawBits()).putLong(stroke.y(i).toRawBits())
                .putLong(stroke.timeMs(i)).putInt(stroke.pressure(i).toRawBits())
        }
        return blob.array()
    }

    private fun insert(row: PlacedStroke): Int {
        val blob = sampleBlob(row.stroke)
        db.insertOrThrow("stroke", null, ContentValues(3).apply {
            put("id", row.stroke.id)
            put("paint_order", row.order)
            put("samples", blob)
        })
        return blob.size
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
        // Enough for one erase or Undo touching a whole Draft 0 sketch, including row references.
        const val MAX_PENDING_BYTES = 32L * 1_024 * 1_024

        fun open(file: File, mode: Mode = Mode.WAL_FULL): SqliteStrokeStore = SqliteStrokeStore(SQLiteDatabase.openDatabase(
            file, SQLiteDatabase.OpenParams.Builder().apply {
                if (mode == Mode.WAL_FULL) addOpenFlags(SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)
                setJournalMode(mode.journal)
                setSynchronousMode(mode.sync) // Explicit, including in WAL; no Android sync relaxation.
                // No create flag. Android's default corruption handler deletes; ours refuses.
                setErrorHandler { throw SQLiteDatabaseCorruptException("Unreadable sketch database; not replaced") }
            }.build(),
        ))

        fun openSketch(file: File): SqliteStrokeStore {
            val mode = Mode.DELETE_EXTRA
            val store = open(file, mode)
            try {
                val actual = store.settings() // In a transaction on the actual primary.
                if (!actual.journal.equals(mode.journal, ignoreCase = true) || actual.synchronous != mode.synchronous) {
                    throw IOException("Required SQLite journal or sync mode unavailable")
                }
                Log.i("SketchbookStorage", "primary sqlite=${actual.version} journal=${actual.journal} synchronous=${actual.synchronous}")
                return store
            } catch (failure: Throwable) {
                runCatching { store.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }

        fun seedSketch(file: File, capture: StrokeDocument.Snapshot) = seed(file, capture, ::openSketch)

        fun seed(file: File, capture: StrokeDocument.Snapshot, mode: Mode = Mode.WAL_FULL) =
            seed(file, capture) { open(it, mode) }

        private fun seed(file: File, capture: StrokeDocument.Snapshot, open: (File) -> SqliteStrokeStore) {
            check(file.createNewFile())
            open(file).use { store ->
                store.transaction {
                    store.db.execSQL("CREATE TABLE document (slot INTEGER PRIMARY KEY CHECK (slot = 1), revision INTEGER NOT NULL, next_id INTEGER NOT NULL)")
                    store.db.execSQL("CREATE TABLE stroke (id INTEGER PRIMARY KEY, paint_order INTEGER NOT NULL UNIQUE, samples BLOB NOT NULL)")
                    store.db.execSQL("INSERT INTO document VALUES (1, ?, ?)", arrayOf(capture.revision, capture.nextId))
                    capture.strokes.forEachIndexed { order, stroke -> store.insert(PlacedStroke(order.toLong(), stroke)) }
                    if (capture.layers != DocumentLayer.DEFAULT) store.writeLayers(capture.layers)
                    if (capture.images.isNotEmpty()) {
                        store.ensureImageTable()
                        capture.images.forEach(store::writeImage)
                    }
                    if (capture.texts.isNotEmpty()) {
                        store.ensureTextTable()
                        capture.texts.forEach(store::writeText)
                    }
                }
            }
        }
    }
}
