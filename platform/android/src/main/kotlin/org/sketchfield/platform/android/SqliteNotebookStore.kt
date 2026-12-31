package org.sketchfield.platform.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import org.sketchfield.v2.document.CanvasObject
import org.sketchfield.v2.document.FillObject
import org.sketchfield.v2.document.Layer
import org.sketchfield.v2.document.ObjectTableDiff
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.document.TextObject
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.LineStyle
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.PackedMask

/** Metadata entry for the v2 Sketchbook gallery & directory tree. */
data class NotebookMeta(
    val id: String,
    val title: String,
    val updatedAtMs: Long,
    val strokeCount: Int,
    val folder: String = "",
)

/**
 * Clean SQLite WAL v2 notebook persistence.
 * Stores one lightweight WAL database per notebook under `no_backup/v2-notebooks/<id>/scene.db`
 * plus an index table in `no_backup/v2-notebooks/index.db`.
 */
class SqliteNotebookStore(context: Context) {
    private sealed interface SceneDbState {
        data object Closed : SceneDbState
        class Open(
            val notebookId: String,
            val db: SQLiteDatabase,
            var trackedSavedObjects: HashMap<Long, ObjectTableDiff.Entry>? = null,
        ) : SceneDbState
    }

    private val rootDir = File(context.noBackupFilesDir, "v2-notebooks").apply { mkdirs() }
    private val indexDb = IndexHelper(context, File(rootDir, "index.db")).writableDatabase
    private val dbLock = Any()
    private var sceneDbState: SceneDbState = SceneDbState.Closed
    private val openSceneDb: SQLiteDatabase?
        get() = (sceneDbState as? SceneDbState.Open)?.db

    fun close() {
        synchronized(dbLock) {
            runCatching { openSceneDb?.close() }
            sceneDbState = SceneDbState.Closed
            runCatching { indexDb.close() }
        }
    }

    fun listNotebooks(sortByName: Boolean = false): List<NotebookMeta> = synchronized(dbLock) {
        val out = ArrayList<NotebookMeta>()
        val order = if (sortByName) "LOWER(title) ASC, updated_ms DESC" else "updated_ms DESC"
        indexDb.query(
            "notebooks",
            arrayOf("id", "title", "updated_ms", "stroke_count", "folder"),
            null, null, null, null,
            order,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(NotebookMeta(c.getString(0), c.getString(1), c.getLong(2), c.getInt(3), c.getString(4) ?: ""))
            }
        }
        out
    }

    fun listFolders(): List<String> = synchronized(dbLock) {
        val set = LinkedHashSet<String>()
        indexDb.query("folders", arrayOf("path"), null, null, null, null, "LOWER(path) ASC").use { c ->
            while (c.moveToNext()) {
                val p = normalizeFolder(c.getString(0) ?: "")
                if (p.isNotEmpty()) set.add(p)
            }
        }
        indexDb.query("notebooks", arrayOf("folder"), "folder != ''", null, null, null, "LOWER(folder) ASC").use { c ->
            while (c.moveToNext()) {
                val p = normalizeFolder(c.getString(0) ?: "")
                if (p.isNotEmpty()) set.add(p)
            }
        }
        set.sortedBy { it.lowercase() }
    }

    fun createFolder(path: String): String? = synchronized(dbLock) {
        val clean = normalizeFolder(path)
        if (clean.isEmpty()) return null
        indexDb.insertWithOnConflict("folders", null, ContentValues(2).apply {
            put("path", clean)
            put("created_ms", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_IGNORE)
        clean
    }

    fun renameFolder(oldPath: String, newPath: String): String? = synchronized(dbLock) {
        val oldClean = normalizeFolder(oldPath)
        val newClean = normalizeFolder(newPath)
        if (oldClean.isEmpty() || newClean.isEmpty() || oldClean == newClean) return null
        indexDb.beginTransaction()
        try {
            indexDb.delete("folders", "path = ?", arrayOf(oldClean))
            indexDb.insertWithOnConflict("folders", null, ContentValues(2).apply {
                put("path", newClean)
                put("created_ms", System.currentTimeMillis())
            }, SQLiteDatabase.CONFLICT_IGNORE)
            indexDb.update("notebooks", ContentValues(1).apply {
                put("folder", newClean)
            }, "folder = ?", arrayOf(oldClean))
            // Also update any nested child folders cleanly.
            val prefix = "$oldClean/"
            val allFolders = ArrayList<String>()
            indexDb.query("folders", arrayOf("path"), "path LIKE ?", arrayOf("$prefix%"), null, null, null).use { c ->
                while (c.moveToNext()) allFolders.add(c.getString(0))
            }
            for (child in allFolders) {
                val renamedChild = "$newClean/${child.removePrefix(prefix)}"
                indexDb.delete("folders", "path = ?", arrayOf(child))
                indexDb.insertWithOnConflict("folders", null, ContentValues(2).apply {
                    put("path", renamedChild)
                    put("created_ms", System.currentTimeMillis())
                }, SQLiteDatabase.CONFLICT_IGNORE)
                indexDb.update("notebooks", ContentValues(1).apply {
                    put("folder", renamedChild)
                }, "folder = ?", arrayOf(child))
            }
            indexDb.setTransactionSuccessful()
        } finally {
            indexDb.endTransaction()
        }
        newClean
    }

    /** Delete a folder while safely moving any sketches inside it to its parent (or root). */
    fun deleteFolder(path: String) {
        synchronized(dbLock) {
            val clean = normalizeFolder(path)
            if (clean.isEmpty()) return
            val parent = clean.substringBeforeLast('/', "")
            indexDb.beginTransaction()
            try {
                indexDb.delete("folders", "path = ? OR path LIKE ?", arrayOf(clean, "$clean/%"))
                indexDb.update("notebooks", ContentValues(1).apply {
                    put("folder", parent)
                }, "folder = ? OR folder LIKE ?", arrayOf(clean, "$clean/%"))
                indexDb.setTransactionSuccessful()
            } finally {
                indexDb.endTransaction()
            }
        }
    }

    fun moveNotebook(id: String, folderPath: String) {
        synchronized(dbLock) {
            val clean = normalizeFolder(folderPath)
            if (clean.isNotEmpty()) createFolder(clean)
            indexDb.update("notebooks", ContentValues(2).apply {
                put("folder", clean)
                put("updated_ms", System.currentTimeMillis())
            }, "id = ?", arrayOf(id))
        }
    }

    fun createNotebook(title: String, folder: String = ""): NotebookMeta = synchronized(dbLock) {
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val clean = title.trim().ifEmpty { "Untitled Sketch" }.take(48)
        val cleanFolder = normalizeFolder(folder)
        if (cleanFolder.isNotEmpty()) createFolder(cleanFolder)
        indexDb.insertOrThrow("notebooks", null, ContentValues(5).apply {
            put("id", id)
            put("title", clean)
            put("updated_ms", now)
            put("stroke_count", 0)
            put("folder", cleanFolder)
        })
        saveSnapshot(id, SceneDocument().snapshot())
        NotebookMeta(id, clean, now, 0, cleanFolder)
    }

    fun duplicateNotebook(src: NotebookMeta): NotebookMeta = synchronized(dbLock) {
        val snap = loadDocument(src.id).snapshot()
        val copy = createNotebook("${src.title} Copy", src.folder)
        saveSnapshot(copy.id, snap)
        val srcThumb = thumbnailFile(src.id)
        if (srcThumb.exists()) {
            runCatching { srcThumb.copyTo(thumbnailFile(copy.id), overwrite = true) }
        }
        copy.copy(strokeCount = snap.objects.size)
    }

    fun thumbnailFile(id: String): File = File(File(rootDir, id), "thumb.png")

    fun renameNotebook(id: String, title: String) {
        synchronized(dbLock) {
            val clean = title.trim().ifEmpty { return }.take(48)
            indexDb.update("notebooks", ContentValues(2).apply {
                put("title", clean)
                put("updated_ms", System.currentTimeMillis())
            }, "id = ?", arrayOf(id))
        }
    }

    fun deleteNotebook(id: String) {
        synchronized(dbLock) {
            val cur = sceneDbState
            if (cur is SceneDbState.Open && cur.notebookId == id) {
                runCatching { cur.db.close() }
                sceneDbState = SceneDbState.Closed
            }
            indexDb.delete("notebooks", "id = ?", arrayOf(id))
            File(rootDir, id).deleteRecursively()
        }
    }

    fun loadDocument(id: String): SceneDocument = synchronized(dbLock) {
        val file = sceneFile(id)
        if (!file.exists()) return SceneDocument()
        val db = acquireSceneDb(id, file)
        var rev = 0L; var nextId = 2L
        db.rawQuery("SELECT revision, next_id FROM meta WHERE slot = 1", null).use { c ->
            if (c.moveToFirst()) { rev = c.getLong(0); nextId = c.getLong(1) }
        }
        val layers = ArrayList<Layer>()
        db.rawQuery("SELECT id, name, visible, locked, opacity FROM layers ORDER BY z_order ASC", null).use { c ->
            while (c.moveToNext()) {
                layers.add(Layer(c.getLong(0), c.getString(1), c.getInt(2) != 0, c.getInt(3) != 0, c.getFloat(4)))
            }
        }
        val objects = ArrayList<CanvasObject>()
        db.rawQuery(
            "SELECT id, layer_id, kind, brush, color, width_scale, payload, x, y, font_size, text_body, line_style FROM objects ORDER BY z_order ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val oid = c.getLong(0)
                val lid = c.getLong(1)
                when (c.getInt(2)) {
                    KIND_STROKE -> {
                        val samples = PackedSamples.decode(c.getBlob(6))
                        val lineStyle = LineStyle.decode(if (c.isNull(11)) 0 else c.getInt(11))
                        objects.add(
                            StrokeObject(
                                id = oid,
                                layerId = lid,
                                brush = ProductBrush.decode(c.getInt(3)),
                                color = PaletteColor.decode(c.getInt(4)),
                                widthScale = c.getFloat(5),
                                samples = samples,
                                lineStyle = lineStyle,
                            ),
                        )
                    }
                    KIND_TEXT -> {
                        objects.add(TextObject(oid, lid, c.getDouble(7), c.getDouble(8),
                            c.getFloat(9), PaletteColor.decode(c.getInt(4)), c.getString(10) ?: ""))
                    }
                    KIND_FILL -> {
                        val blob = c.getBlob(6)
                        if (blob != null && blob.size >= 52) {
                            runCatching {
                                val buf = ByteBuffer.wrap(blob)
                                val bounds = WorldBounds(buf.double, buf.double, buf.double, buf.double)
                                val angle = buf.double
                                val maskBytes = ByteArray(blob.size - 40)
                                buf.get(maskBytes)
                                val mask = PackedMask.decode(maskBytes)
                                objects.add(FillObject(oid, lid, bounds, PaletteColor.decode(c.getInt(4)), mask, angle))
                            }
                        }
                    }
                }
            }
        }
        val doc = SceneDocument(
            initialLayers = layers.ifEmpty { listOf(Layer(1L, "Layer 1")) },
            initialObjects = objects,
            initialRevision = rev,
            initialNextId = nextId,
        )
        (sceneDbState as? SceneDbState.Open)?.takeIf { it.notebookId == id }?.trackedSavedObjects =
            ObjectTableDiff.track(objects)
        return doc
    }

    fun saveSnapshot(id: String, snap: SceneDocument.Snapshot) {
        synchronized(dbLock) {
            val file = sceneFile(id)
            file.parentFile?.mkdirs()
            val db = acquireSceneDb(id, file)
            val openState = sceneDbState as? SceneDbState.Open
            val prevSaved = openState?.takeIf { it.notebookId == id }?.trackedSavedObjects
            val nextSaved: HashMap<Long, ObjectTableDiff.Entry>
            db.beginTransactionNonExclusive()
            try {
                db.execSQL("DELETE FROM meta")
                db.insertOrThrow("meta", null, ContentValues(3).apply {
                    put("slot", 1)
                    put("revision", snap.revision)
                    put("next_id", snap.nextId)
                })
                db.execSQL("DELETE FROM layers")
                snap.layers.forEachIndexed { idx, l ->
                    db.insertOrThrow("layers", null, ContentValues(6).apply {
                        put("id", l.id); put("z_order", idx); put("name", l.name)
                        put("visible", if (l.visible) 1 else 0)
                        put("locked", if (l.locked) 1 else 0)
                        put("opacity", l.opacity)
                    })
                }
                if (prevSaved == null) {
                    db.execSQL("DELETE FROM objects")
                    snap.objects.forEachIndexed { idx, obj ->
                        insertObjectRow(db, idx, obj, replace = false)
                    }
                    nextSaved = ObjectTableDiff.track(snap.objects)
                } else {
                    val plan = ObjectTableDiff.compute(prevSaved, snap.objects)
                    for (entry in plan.upserts) {
                        insertObjectRow(db, entry.zOrder, entry.ref, replace = true)
                    }
                    for ((objId, zOrder) in plan.reorders) {
                        db.update(
                            "objects",
                            ContentValues(1).apply { put("z_order", zOrder) },
                            "id = ?",
                            arrayOf(objId.toString()),
                        )
                    }
                    for (oldId in plan.deletes) {
                        db.delete("objects", "id = ?", arrayOf(oldId.toString()))
                    }
                    nextSaved = plan.nextTracked
                }
                db.setTransactionSuccessful()
                openState?.takeIf { it.notebookId == id }?.trackedSavedObjects = nextSaved
            } finally {
                db.endTransaction()
            }
            if (indexDb.isOpen) {
                indexDb.update("notebooks", ContentValues(2).apply {
                    put("updated_ms", System.currentTimeMillis())
                    put("stroke_count", snap.objects.size)
                }, "id = ?", arrayOf(id))
            }
        }
    }

    private fun insertObjectRow(db: SQLiteDatabase, zOrder: Int, obj: CanvasObject, replace: Boolean) {
        val values = when (obj) {
            is StrokeObject -> ContentValues(9).apply {
                put("id", obj.id); put("z_order", zOrder); put("layer_id", obj.layerId)
                put("kind", KIND_STROKE); put("brush", obj.brush.wire)
                put("color", obj.color.wire); put("width_scale", obj.widthScale)
                put("payload", obj.samples.encode())
                put("line_style", obj.lineStyle.wire)
            }
            is TextObject -> ContentValues(9).apply {
                put("id", obj.id); put("z_order", zOrder); put("layer_id", obj.layerId)
                put("kind", KIND_TEXT); put("color", obj.color.wire)
                put("x", obj.x); put("y", obj.y); put("font_size", obj.fontSize)
                put("text_body", obj.text)
            }
            is FillObject -> {
                val lb = obj.localBounds
                val maskBytes = obj.mask.encode()
                val payload = ByteBuffer.allocate(40 + maskBytes.size).apply {
                    putDouble(lb.left)
                    putDouble(lb.top)
                    putDouble(lb.right)
                    putDouble(lb.bottom)
                    putDouble(obj.angleRad)
                    put(maskBytes)
                }.array()
                ContentValues(6).apply {
                    put("id", obj.id); put("z_order", zOrder); put("layer_id", obj.layerId)
                    put("kind", KIND_FILL); put("color", obj.color.wire)
                    put("payload", payload)
                }
            }
            else -> return
        }
        if (replace) {
            db.insertWithOnConflict("objects", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        } else {
            db.insertOrThrow("objects", null, values)
        }
    }

    private fun sceneFile(id: String): File = File(File(rootDir, id), "scene.db")

    private fun acquireSceneDb(id: String, file: File): SQLiteDatabase {
        val cur = sceneDbState
        if (cur is SceneDbState.Open && cur.notebookId == id && cur.db.isOpen) return cur.db
        if (cur is SceneDbState.Open) runCatching { cur.db.close() }
        val opened = SQLiteDatabase.openOrCreateDatabase(file, null).apply {
            enableWriteAheadLogging()
            applyWalPragmas(this)
            execSQL("CREATE TABLE IF NOT EXISTS meta (slot INTEGER PRIMARY KEY, revision INTEGER NOT NULL, next_id INTEGER NOT NULL)")
            execSQL("CREATE TABLE IF NOT EXISTS layers (id INTEGER PRIMARY KEY, z_order INTEGER NOT NULL, name TEXT NOT NULL, visible INTEGER NOT NULL, locked INTEGER NOT NULL, opacity REAL NOT NULL)")
            execSQL("CREATE TABLE IF NOT EXISTS objects (id INTEGER PRIMARY KEY, z_order INTEGER NOT NULL, layer_id INTEGER NOT NULL, kind INTEGER NOT NULL, brush INTEGER, color INTEGER, width_scale REAL, payload BLOB, x REAL, y REAL, font_size REAL, text_body TEXT, line_style INTEGER NOT NULL DEFAULT 0)")
            ensureObjectsLineStyleColumn(this)
        }
        sceneDbState = SceneDbState.Open(id, opened)
        return opened
    }

    private fun ensureObjectsLineStyleColumn(db: SQLiteDatabase) {
        var hasLineStyle = false
        db.rawQuery("PRAGMA table_info(objects)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0 && c.getString(nameIdx) == "line_style") {
                    hasLineStyle = true
                    break
                }
            }
        }
        if (!hasLineStyle) {
            db.execSQL("ALTER TABLE objects ADD COLUMN line_style INTEGER NOT NULL DEFAULT 0")
        }
    }

    private class IndexHelper(context: Context, file: File) :
        SQLiteOpenHelper(context, file.absolutePath, null, 2) {
        override fun onConfigure(db: SQLiteDatabase) {
            db.enableWriteAheadLogging()
            applyWalPragmas(db)
        }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE notebooks (id TEXT PRIMARY KEY, title TEXT NOT NULL, updated_ms INTEGER NOT NULL, stroke_count INTEGER NOT NULL, folder TEXT NOT NULL DEFAULT '')")
            db.execSQL("CREATE TABLE folders (path TEXT PRIMARY KEY, created_ms INTEGER NOT NULL)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                runCatching { db.execSQL("ALTER TABLE notebooks ADD COLUMN folder TEXT NOT NULL DEFAULT ''") }
                db.execSQL("CREATE TABLE IF NOT EXISTS folders (path TEXT PRIMARY KEY, created_ms INTEGER NOT NULL)")
            }
        }
    }

    companion object {
        private const val KIND_STROKE = 1
        private const val KIND_TEXT = 2
        private const val KIND_FILL = 3

        private val WAL_PRAGMAS = arrayOf(
            "PRAGMA synchronous = NORMAL",
            "PRAGMA temp_store = MEMORY",
            "PRAGMA mmap_size = 67108864",
            "PRAGMA cache_size = -16000",
        )

        private fun applyWalPragmas(db: SQLiteDatabase) {
            for (pragma in WAL_PRAGMAS) {
                runCatching {
                    db.rawQuery(pragma, null).use { it.moveToFirst() }
                }
            }
        }

        fun normalizeFolder(raw: String): String =
            raw.split('/')
                .map { it.trim().take(32) }
                .filter { it.isNotEmpty() }
                .joinToString("/")
                .take(96)
    }
}
