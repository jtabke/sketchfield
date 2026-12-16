package org.sketchfield.core.canvas

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

enum class PageFramePreset(val label: String, val widthWorld: Double, val heightWorld: Double) {
    A4_PORTRAIT("A4", 794.0, 1123.0),
    A4_LANDSCAPE("A4 Wide", 1123.0, 794.0),
    LETTER_PORTRAIT("Letter", 816.0, 1056.0),
    SLIDE_16_9("16:9 Slide", 1280.0, 720.0),
    SQUARE("Square", 900.0, 900.0),
}

/** An exportable rectangular page region floating on the infinite canvas. */
data class PageFrame(
    val id: Long,
    val title: String,
    val left: Double,
    val top: Double,
    val width: Double,
    val height: Double,
) {
    init {
        require(id > 0L)
        require(left.isFinite() && top.isFinite() && width.isFinite() && height.isFinite() && width > 0.0 && height > 0.0)
    }

    val right: Double get() = left + width
    val bottom: Double get() = top + height
    val centerX: Double get() = left + width * 0.5
    val centerY: Double get() = top + height * 0.5

    fun moved(dx: Double, dy: Double): PageFrame = copy(left = left + dx, top = top + dy)
}

object PageFrames {
    const val MAX_COUNT = 64
    const val MAX_TITLE_LENGTH = 40
    const val DEFAULT_GAP = 96.0
    private const val MAGIC = 0x53465046 // "SFPF"
    private const val VERSION = 1

    fun validTitle(input: String): String? = input.trim().takeIf {
        it.isNotEmpty() && it.length <= MAX_TITLE_LENGTH &&
            it.none { c -> c.isISOControl() || c == '\u2028' || c == '\u2029' }
    }

    /** Place a new frame centered on the viewport when empty, or neatly to the right of the last frame. */
    fun createNext(
        existing: List<PageFrame>,
        preset: PageFramePreset,
        viewportCenterX: Double,
        viewportCenterY: Double,
        customTitle: String? = null,
    ): PageFrame {
        val nextId = (existing.maxOfOrNull { it.id } ?: 0L) + 1L
        val title = customTitle?.let(::validTitle) ?: "Page ${existing.size + 1} (${preset.label})"
        val last = existing.lastOrNull()
        val left = if (last == null) viewportCenterX - preset.widthWorld * 0.5 else last.right + DEFAULT_GAP
        val top = if (last == null) viewportCenterY - preset.heightWorld * 0.5 else last.top
        return PageFrame(nextId, title, left, top, preset.widthWorld, preset.heightWorld)
    }

    fun move(frames: List<PageFrame>, index: Int, delta: Int): List<PageFrame> {
        val target = index + delta
        if (index !in frames.indices || target !in frames.indices || index == target) return frames
        val copy = frames.toMutableList()
        val item = copy.removeAt(index)
        copy.add(target, item)
        return copy
    }

    fun encode(frames: List<PageFrame>, out: DataOutputStream) {
        val bounded = frames.take(MAX_COUNT)
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeInt(bounded.size)
        for (frame in bounded) {
            val title = validTitle(frame.title) ?: throw IllegalArgumentException("Invalid frame title")
            val bytes = title.toByteArray(Charsets.UTF_8)
            out.writeLong(frame.id)
            out.writeShort(bytes.size)
            out.write(bytes)
            out.writeDouble(frame.left)
            out.writeDouble(frame.top)
            out.writeDouble(frame.width)
            out.writeDouble(frame.height)
        }
    }

    fun decode(input: DataInputStream): List<PageFrame> {
        if (input.readInt() != MAGIC) throw IOException("Invalid page frame header")
        if (input.readInt() != VERSION) throw IOException("Unsupported page frame version")
        val count = input.readInt()
        if (count !in 0..MAX_COUNT) throw IOException("Invalid page frame count")
        val list = ArrayList<PageFrame>(count)
        repeat(count) {
            val id = input.readLong()
            val len = input.readUnsignedShort()
            if (id <= 0L || len !in 1..(MAX_TITLE_LENGTH * 4)) throw IOException("Invalid page frame metadata")
            val bytes = ByteArray(len)
            input.readFully(bytes)
            val title = validTitle(String(bytes, Charsets.UTF_8)) ?: throw IOException("Invalid page frame title")
            val left = input.readDouble()
            val top = input.readDouble()
            val width = input.readDouble()
            val height = input.readDouble()
            if (!left.isFinite() || !top.isFinite() || !width.isFinite() || !height.isFinite() ||
                width <= 0.0 || height <= 0.0) {
                throw IOException("Invalid page frame geometry")
            }
            list.add(PageFrame(id, title, left, top, width, height))
        }
        return list
    }
}
