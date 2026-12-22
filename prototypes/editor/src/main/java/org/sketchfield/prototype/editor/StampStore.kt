package org.sketchfield.prototype.editor

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.UUID
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.persistence.StampLibrary

/** Atomic local persistence and E Ink browser dialog for reusable vector stamps. */
internal object StampStore {
    private const val FILE_NAME = "vector-stamps.sfst"

    private fun storeFile(context: Context): Path =
        context.noBackupFilesDir.toPath().resolve(FILE_NAME)

    fun loadAll(context: Context): List<StampLibrary.VectorStamp> {
        val custom = loadCustom(context)
        return custom + StampLibrary.builtInStamps()
    }

    fun loadCustom(context: Context): List<StampLibrary.VectorStamp> {
        val path = storeFile(context)
        if (!Files.isRegularFile(path)) return emptyList()
        return try {
            DataInputStream(Files.newInputStream(path)).use { StampLibrary.decode(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveCustom(context: Context, name: String, strokes: List<Stroke>): StampLibrary.VectorStamp? {
        val stamp = StampLibrary.fromStrokes(UUID.randomUUID().toString(), name, strokes) ?: return null
        val updated = (listOf(stamp) + loadCustom(context)).take(StampLibrary.MAX_STAMPS)
        writeCustom(context, updated)
        return stamp
    }

    fun deleteCustom(context: Context, id: String) {
        val updated = loadCustom(context).filterNot { it.id == id }
        writeCustom(context, updated)
    }

    private fun writeCustom(context: Context, stamps: List<StampLibrary.VectorStamp>) {
        val target = storeFile(context)
        val stage = target.resolveSibling("$FILE_NAME.pending")
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { StampLibrary.encode(stamps, it) }
        Files.createDirectories(target.parent)
        Files.write(stage, bytes.toByteArray())
        Files.move(stage, target, ATOMIC_MOVE, REPLACE_EXISTING)
    }

    fun showLibraryDialog(
        context: Context,
        onMenuVisibility: (Boolean) -> Unit,
        onInsert: (StampLibrary.VectorStamp) -> Unit,
    ) {
        val ink = context.getColor(R.color.editor_ink)
        val muted = context.getColor(R.color.editor_disabled)
        val listBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var dlgRef: android.app.Dialog? = null

        fun render() {
            listBox.removeAllViews()
            val all = loadAll(context)
            for (stamp in all) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, context.dp(3), 0, context.dp(3))
                }
                val title = TextView(context).apply {
                    text = if (stamp.builtIn) "${stamp.name} · built-in" else "${stamp.name} (${stamp.strokes.size})"
                    textSize = 14f
                    setTextColor(ink)
                    setBackgroundResource(R.drawable.editor_action_background)
                    setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
                    setOnClickListener {
                        dlgRef?.dismiss()
                        onInsert(stamp)
                    }
                }
                row.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (!stamp.builtIn) {
                    val del = TextView(context).apply {
                        text = "×"
                        textSize = 16f
                        setTextColor(muted)
                        gravity = Gravity.CENTER
                        setBackgroundResource(R.drawable.editor_action_background)
                        setOnClickListener {
                            deleteCustom(context, stamp.id)
                            render()
                        }
                    }
                    row.addView(del, LinearLayout.LayoutParams(context.dp(38), context.dp(38)).apply { marginStart = context.dp(4) })
                }
                listBox.addView(row, LinearLayout.LayoutParams(-1, -2))
            }
        }
        render()

        val scroll = ScrollView(context).apply {
            addView(listBox, ViewGroup.LayoutParams(-1, -2))
        }
        onMenuVisibility(true)
        val dialog = EInkDialogs.show(
            context = context,
            title = context.getString(R.string.stamps_dialog_title),
            contentView = scroll,
            negativeText = context.getString(android.R.string.cancel),
        )
        dlgRef = dialog
        dialog.setOnDismissListener { onMenuVisibility(false) }
    }
}
