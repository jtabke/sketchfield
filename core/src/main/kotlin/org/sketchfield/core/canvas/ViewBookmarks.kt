package org.sketchfield.core.canvas

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/** A named camera anchor on an infinite canvas. Restores position, zoom and angle without editing ink. */
data class ViewBookmark(val name: String, val center: Viewport.Center)

object ViewBookmarks {
    const val MAX_COUNT = 32
    const val MAX_NAME_LENGTH = 32
    private const val MAGIC = 0x53465642 // "SFVB"
    private const val VERSION = 1

    fun validName(input: String): String? = input.trim().takeIf {
        it.isNotEmpty() && it.length <= MAX_NAME_LENGTH &&
            it.none { c -> c.isISOControl() || c == '\u2028' || c == '\u2029' }
    }

    fun encode(bookmarks: List<ViewBookmark>, out: DataOutputStream) {
        val bounded = bookmarks.take(MAX_COUNT)
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeInt(bounded.size)
        for (bm in bounded) {
            val name = validName(bm.name) ?: throw IllegalArgumentException("Invalid bookmark name")
            val bytes = name.toByteArray(Charsets.UTF_8)
            out.writeShort(bytes.size)
            out.write(bytes)
            out.writeDouble(bm.center.x)
            out.writeDouble(bm.center.y)
            out.writeDouble(bm.center.scale)
            out.writeDouble(bm.center.angle)
        }
    }

    fun decode(input: DataInputStream): List<ViewBookmark> {
        if (input.readInt() != MAGIC) throw IOException("Invalid bookmark header")
        if (input.readInt() != VERSION) throw IOException("Unsupported bookmark version")
        val count = input.readInt()
        if (count !in 0..MAX_COUNT) throw IOException("Invalid bookmark count")
        val list = ArrayList<ViewBookmark>(count)
        repeat(count) {
            val len = input.readUnsignedShort()
            if (len !in 1..(MAX_NAME_LENGTH * 4)) throw IOException("Invalid bookmark name length")
            val bytes = ByteArray(len)
            input.readFully(bytes)
            val name = validName(String(bytes, Charsets.UTF_8)) ?: throw IOException("Invalid bookmark name")
            val x = input.readDouble()
            val y = input.readDouble()
            val scale = input.readDouble()
            val angle = input.readDouble()
            if (!x.isFinite() || !y.isFinite() || !scale.isFinite() || scale <= 0.0 ||
                !angle.isFinite() || angle !in -Math.PI..Math.PI) {
                throw IOException("Invalid bookmark camera")
            }
            list.add(ViewBookmark(name, Viewport.Center(x, y, scale, angle)))
        }
        return list
    }
}
