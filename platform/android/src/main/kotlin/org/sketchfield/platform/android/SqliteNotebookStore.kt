package org.sketchfield.platform.android

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.sketchfield.v2.document.CanvasObject
import org.sketchfield.v2.document.Layer
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.StrokeObject
import org.sketchfield.v2.document.TextObject
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import java.io.File
import java.util.UUID

/** Metadata entry for the v2 Sketchbook gallery. */
data class NotebookMeta(
    val id: String,
    val title: String,
    val updatedAtMs: Long,
    val strokeCount: Int,
)

/**
 * Clean SQLite WAL v2 notebook persistence.
 * Stores one lightweight WAL database per notebook under `no_backup/v2-notebooks/<id>/scene.db`
 * plus an index table in `no_backup/v2-notebooks/index.db`.
 */
class SqliteNotebookStore(context: Context) {
    private val rootDir = File(context.noBackupFilesDir, "v2-notebooks").apply { mkdirs() }
    private val indexDb = IndexHelper(context, File(rootDir, "index.db")).writableDatabase
    private val dbLock = Any()
    private var openSceneId: String? = null
    private var openSceneDb: SQLiteDatabase? = null

    fun close() {
        synchronized(dbLock) {
            runCatching { openSceneDb?.close() }
            openSceneDb = null
            openSceneId = null
            runCatching { indexDb.close() }
        }
    }

    fun listNotebooks(): List<NotebookMeta> {
        val out = ArrayList<NotebookMeta>()
        indexDb.query(
            "notebooks",
            arrayOf("id", "title", "updated_ms", "stroke_count"),
            null, null, null, null,
            "updated_ms DESC",
        ).use { c ->
            while (c.moveToNext()) {
                out.add(NotebookMeta(c.getString(0), c.getString(1), c.getLong(2), c.getInt(3)))
            }
        }
        return out
    }

    fun createNotebook(title: String): NotebookMeta {
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val clean = title.trim().ifEmpty { "Untitled Sketch" }.take(48)
        indexDb.insertOrThrow("notebooks", null, ContentValues(4).apply {
            put("id", id)
            put("title", clean)
            put("updated_ms", now)
            put("stroke_count", 0)
        })
        saveSnapshot(id, SceneDocument().snapshot())
        return NotebookMeta(id, clean, now, 0)
    }

    fun renameNotebook(id: String, title: String) {
        val clean = title.trim().ifEmpty { return }.take(48)
        indexDb.update("notebooks", ContentValues(2).apply {
            put("title", clean)
            put("updated_ms", System.currentTimeMillis())
        }, "id = ?", arrayOf(id))
    }

    fun deleteNotebook(id: String) {
        synchronized(dbLock) {
            if (openSceneId == id) {
                runCatching { openSceneDb?.close() }
                openSceneDb = null
                openSceneId = null
            }
        }
        indexDb.delete("notebooks", "id = ?", arrayOf(id))
        File(rootDir, id).deleteRecursively()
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
            "SELECT id, layer_id, kind, brush, color, width_scale, payload, x, y, font_size, text_body FROM objects ORDER BY z_order ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val oid = c.getLong(0)
                val lid = c.getLong(1)
                when (c.getInt(2)) {
                    KIND_STROKE -> {
                        val samples = PackedSamples.decode(c.getBlob(6))
                        objects.add(StrokeObject(oid, lid, ProductBrush.decode(c.getInt(3)),
                            PaletteColor.decode(c.getInt(4)), c.getFloat(5), samples))
                    }
                    KIND_TEXT -> {
                        objects.add(TextObject(oid, lid, c.getDouble(7), c.getDouble(8),
                            c.getFloat(9), PaletteColor.decode(c.getInt(4)), c.getString(10) ?: ""))
                    }
                }
            }
        }
        return SceneDocument(
            initialLayers = layers.ifEmpty { listOf(Layer(1L, "Layer 1")) },
            initialObjects = objects,
            initialRevision = rev,
            initialNextId = nextId,
        )
    }

    fun saveSnapshot(id: String, snap: SceneDocument.Snapshot) {
        synchronized(dbLock) {
            val file = sceneFile(id)
            file.parentFile?.mkdirs()
            val db = acquireSceneDb(id, file)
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
                db.execSQL("DELETE FROM objects")
                snap.objects.forEachIndexed { idx, obj ->
                    when (obj) {
                        is StrokeObject -> db.insertOrThrow("objects", null, ContentValues(7).apply {
                            put("id", obj.id); put("z_order", idx); put("layer_id", obj.layerId)
                            put("kind", KIND_STROKE); put("brush", obj.brush.wire)
                            put("color", obj.color.wire); put("width_scale", obj.widthScale)
                            put("payload", obj.samples.encode())
                        })
                        is TextObject -> db.insertOrThrow("objects", null, ContentValues(8).apply {
                            put("id", obj.id); put("z_order", idx); put("layer_id", obj.layerId)
                            put("kind", KIND_TEXT); put("color", obj.color.wire)
                            put("x", obj.x); put("y", obj.y); put("font_size", obj.fontSize)
                            put("text_body", obj.text)
                        })
                        else -> Unit
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        indexDb.update("notebooks", ContentValues(2).apply {
            put("updated_ms", System.currentTimeMillis())
            put("stroke_count", snap.objects.size)
        }, "id = ?", arrayOf(id))
    }

    private fun sceneFile(id: String): File = File(File(rootDir, id), "scene.db")

    private fun acquireSceneDb(id: String, file: File): SQLiteDatabase {
        val cur = openSceneDb
        if (openSceneId == id && cur != null && cur.isOpen) return cur
        runCatching { cur?.close() }
        val opened = SQLiteDatabase.openOrCreateDatabase(file, null).apply {
            enableWriteAheadLogging()
            execSQL("CREATE TABLE IF NOT EXISTS meta (slot INTEGER PRIMARY KEY, revision INTEGER NOT NULL, next_id INTEGER NOT NULL)")
            execSQL("CREATE TABLE IF NOT EXISTS layers (id INTEGER PRIMARY KEY, z_order INTEGER NOT NULL, name TEXT NOT NULL, visible INTEGER NOT NULL, locked INTEGER NOT NULL, opacity REAL NOT NULL)")
            execSQL("CREATE TABLE IF NOT EXISTS objects (id INTEGER PRIMARY KEY, z_order INTEGER NOT NULL, layer_id INTEGER NOT NULL, kind INTEGER NOT NULL, brush INTEGER, color INTEGER, width_scale REAL, payload BLOB, x REAL, y REAL, font_size REAL, text_body TEXT)")
        }
        openSceneId = id
        openSceneDb = opened
        return opened
    }

    private class IndexHelper(context: Context, file: File) :
        SQLiteOpenHelper(context, file.absolutePath, null, 1) {
        override fun onConfigure(db: SQLiteDatabase) { db.enableWriteAheadLogging() }
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE notebooks (id TEXT PRIMARY KEY, title TEXT NOT NULL, updated_ms INTEGER NOT NULL, stroke_count INTEGER NOT NULL)")
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    companion object {
        private const val KIND_STROKE = 1
        private const val KIND_TEXT = 2
    }
}
