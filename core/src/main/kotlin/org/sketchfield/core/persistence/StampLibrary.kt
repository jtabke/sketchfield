package org.sketchfield.core.persistence

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeBlueprint
import org.sketchfield.core.geometry.LassoSelection
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample

/**
 * Pure-Kotlin reusable vector stamp library with compact versioned binary codec (`SFST` v1).
 * Stamps are normalized around `(0, 0)` so they drop cleanly at the active viewport center.
 */
object StampLibrary {
    private const val MAGIC = 0x53465354 // SFST
    private const val VERSION = 1
    const val MAX_STAMPS = 64
    const val MAX_STROKES_PER_STAMP = 128
    const val NAME_LIMIT = 32

    data class VectorStamp(
        val id: String,
        val name: String,
        val strokes: List<StrokeBlueprint>,
        val builtIn: Boolean = false,
    )

    fun validName(raw: String): String? = raw.trim().takeIf {
        it.isNotEmpty() && it.length <= NAME_LIMIT && it.none { c -> c.isISOControl() }
    }

    /** Create a centered, grouped stamp from selected canvas strokes. */
    fun fromStrokes(id: String, name: String, strokes: List<Stroke>): VectorStamp? {
        val cleanName = validName(name) ?: return null
        if (strokes.isEmpty() || strokes.size > MAX_STROKES_PER_STAMP) return null
        val bounds = LassoSelection.boundsOf(strokes) ?: return null
        val cx = (bounds.left + bounds.right) * 0.5
        val cy = (bounds.top + bounds.bottom) * 0.5
        val groupId = if (strokes.size >= 2) 1L else 0L
        val blueprints = strokes.map { s ->
            val shifted = s.samples.map { p -> StrokeSample(p.x - cx, p.y - cy, p.timeMs, p.pressure) }
            StrokeBlueprint(shifted, s.size, s.breaks, s.style, s.color, s.widthScale, groupId)
        }
        return VectorStamp(id, cleanName, blueprints, builtIn = false)
    }

    fun encode(stamps: List<VectorStamp>, out: DataOutputStream) {
        val custom = stamps.filterNot { it.builtIn }.take(MAX_STAMPS)
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeInt(custom.size)
        for (stamp in custom) {
            out.writeUTF(stamp.id)
            out.writeUTF(stamp.name)
            val list = stamp.strokes.take(MAX_STROKES_PER_STAMP)
            out.writeInt(list.size)
            for (bp in list) {
                out.writeByte(bp.size.wire)
                out.writeByte(bp.style.wire)
                out.writeByte(bp.color.wire)
                out.writeFloat(bp.widthScale)
                out.writeLong(bp.groupId)
                out.writeInt(bp.breaks.size)
                for (b in bp.breaks) out.writeInt(b)
                out.writeInt(bp.samples.size)
                for (s in bp.samples) {
                    out.writeDouble(s.x)
                    out.writeDouble(s.y)
                    out.writeFloat(s.pressure)
                }
            }
        }
    }

    fun decode(input: DataInputStream): List<VectorStamp> {
        if (input.readInt() != MAGIC) throw IOException("Invalid stamp library magic")
        if (input.readInt() != VERSION) throw IOException("Unsupported stamp library version")
        val count = input.readInt()
        if (count !in 0..MAX_STAMPS) throw IOException("Invalid stamp count")
        val out = ArrayList<VectorStamp>(count)
        repeat(count) {
            val id = input.readUTF()
            val name = validName(input.readUTF()) ?: throw IOException("Invalid stamp name")
            val strokeCount = input.readInt()
            if (strokeCount !in 1..MAX_STROKES_PER_STAMP) throw IOException("Invalid stamp stroke count")
            val strokes = ArrayList<StrokeBlueprint>(strokeCount)
            repeat(strokeCount) {
                val size = PenSize.decode(input.readByte().toInt() and 0xFF)
                val style = InkStyle.decode(input.readByte().toInt() and 0xFF)
                val color = InkColor.decode(input.readByte().toInt() and 0xFF)
                val widthScale = input.readFloat()
                val groupId = input.readLong()
                val breakCount = input.readInt()
                if (breakCount !in 0..4096) throw IOException("Invalid break count")
                val breaks = LinkedHashSet<Int>(breakCount)
                repeat(breakCount) { breaks.add(input.readInt()) }
                val sampleCount = input.readInt()
                if (sampleCount !in 1..8192) throw IOException("Invalid sample count")
                val samples = ArrayList<StrokeSample>(sampleCount)
                repeat(sampleCount) { i ->
                    val x = input.readDouble()
                    val y = input.readDouble()
                    val p = input.readFloat()
                    samples.add(StrokeSample(x, y, i.toLong(), p))
                }
                strokes.add(StrokeBlueprint(samples, size, breaks, style, color, widthScale, groupId))
            }
            out.add(VectorStamp(id, name, strokes, builtIn = false))
        }
        return out
    }

    /** Crisp built-in drafting & note-taking vector stamps. */
    fun builtInStamps(): List<VectorStamp> = listOf(
        VectorStamp(
            id = "builtin-check",
            name = "Checkmark",
            strokes = listOf(
                bp(listOf(-28.0 to 2.0, -8.0 to 22.0, 30.0 to -22.0), PenSize.THICK, InkColor.GREEN, groupId = 1L),
            ),
            builtIn = true,
        ),
        VectorStamp(
            id = "builtin-north",
            name = "North Arrow",
            strokes = listOf(
                circle(0.0, 0.0, 34.0, PenSize.THIN, InkColor.BLACK, groupId = 1L),
                bp(listOf(0.0 to 30.0, 0.0 to -34.0), PenSize.MEDIUM, InkColor.BLACK, groupId = 1L),
                bp(listOf(-12.0 to -14.0, 0.0 to -34.0, 12.0 to -14.0), PenSize.MEDIUM, InkColor.BLACK, groupId = 1L),
            ),
            builtIn = true,
        ),
        VectorStamp(
            id = "builtin-door",
            name = "Door Swing",
            strokes = listOf(
                bp(listOf(-32.0 to 32.0, -32.0 to -32.0), PenSize.MEDIUM, InkColor.BLACK, groupId = 1L),
                arc(-32.0, 32.0, 64.0, -90.0, 0.0, PenSize.THIN, InkColor.GRAY, groupId = 1L),
            ),
            builtIn = true,
        ),
        VectorStamp(
            id = "builtin-star",
            name = "Callout Star",
            strokes = listOf(
                star(0.0, 0.0, 32.0, 14.0, 5, PenSize.MEDIUM, InkColor.ORANGE, groupId = 1L),
            ),
            builtIn = true,
        ),
    )

    private fun bp(pts: List<Pair<Double, Double>>, size: PenSize, color: InkColor, groupId: Long): StrokeBlueprint =
        StrokeBlueprint(
            samples = pts.mapIndexed { i, (x, y) -> StrokeSample(x, y, i * 10L, 0.6f) },
            size = size,
            style = InkStyle.FINELINER,
            color = color,
            groupId = groupId,
        )

    private fun circle(cx: Double, cy: Double, r: Double, size: PenSize, color: InkColor, groupId: Long): StrokeBlueprint {
        val pts = (0..32).map { i ->
            val a = 2.0 * PI * i / 32.0
            (cx + cos(a) * r) to (cy + sin(a) * r)
        }
        return bp(pts, size, color, groupId)
    }

    private fun arc(
        cx: Double, cy: Double, r: Double, startDeg: Double, endDeg: Double,
        size: PenSize, color: InkColor, groupId: Long,
    ): StrokeBlueprint {
        val pts = (0..16).map { i ->
            val a = Math.toRadians(startDeg + (endDeg - startDeg) * i / 16.0)
            (cx + cos(a) * r) to (cy + sin(a) * r)
        }
        return bp(pts, size, color, groupId)
    }

    private fun star(
        cx: Double, cy: Double, outerR: Double, innerR: Double, points: Int,
        size: PenSize, color: InkColor, groupId: Long,
    ): StrokeBlueprint {
        val total = points * 2
        val pts = (0..total).map { i ->
            val r = if (i % 2 == 0) outerR else innerR
            val a = -PI * 0.5 + PI * i / points
            (cx + cos(a) * r) to (cy + sin(a) * r)
        }
        return bp(pts, size, color, groupId)
    }
}
