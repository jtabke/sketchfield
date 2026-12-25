package org.sketchfield.v2.tools

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Compact deflated alpha mask (0 or 255 per pixel) for [org.sketchfield.v2.document.FillObject].
 * Pure-Kotlin (uses JVM `java.util.zip`), zero Android dependencies.
 */
class PackedMask(
    val width: Int,
    val height: Int,
    val deflatedAlpha: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "Invalid mask dimensions: ${width}x$height" }
    }

    @Volatile private var cachedAlpha: ByteArray? = null

    fun decodeAlpha(): ByteArray {
        cachedAlpha?.let { return it }
        val out = ByteArray(width * height)
        val inflater = Inflater()
        try {
            inflater.setInput(deflatedAlpha)
            var off = 0
            while (!inflater.finished() && off < out.size) {
                val n = inflater.inflate(out, off, out.size - off)
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                }
                off += n
            }
        } finally {
            inflater.end()
        }
        cachedAlpha = out
        return out
    }

    fun isOpaqueAt(u: Double, v: Double): Boolean {
        if (u < 0.0 || u > 1.0 || v < 0.0 || v > 1.0) return false
        val px = (u * (width - 1)).toInt().coerceIn(0, width - 1)
        val py = (v * (height - 1)).toInt().coerceIn(0, height - 1)
        return (decodeAlpha()[py * width + px].toInt() and 0xFF) >= 128
    }

    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(12 + deflatedAlpha.size)
        buf.putInt(MAGIC)
        buf.putInt(width)
        buf.putInt(height)
        buf.put(deflatedAlpha)
        return buf.array()
    }

    companion object {
        private const val MAGIC = 0x5346324D // "SF2M"

        fun fromAlpha(width: Int, height: Int, alpha: ByteArray): PackedMask {
            require(alpha.size == width * height)
            val deflater = Deflater(Deflater.BEST_SPEED)
            val bos = ByteArrayOutputStream(256)
            val tmp = ByteArray(1024)
            try {
                deflater.setInput(alpha)
                deflater.finish()
                while (!deflater.finished()) {
                    val n = deflater.deflate(tmp)
                    if (n > 0) bos.write(tmp, 0, n)
                }
            } finally {
                deflater.end()
            }
            return PackedMask(width, height, bos.toByteArray()).also { it.cachedAlpha = alpha }
        }

        fun decode(bytes: ByteArray): PackedMask {
            require(bytes.size >= 12) { "Truncated v2 mask blob" }
            val buf = ByteBuffer.wrap(bytes)
            require(buf.int == MAGIC) { "Invalid v2 mask magic" }
            val w = buf.int
            val h = buf.int
            val payload = ByteArray(bytes.size - 12)
            buf.get(payload)
            return PackedMask(w, h, payload)
        }
    }
}

/**
 * Pure-Kotlin scanline flood-fill engine for enclosing regions on an infinite sketching canvas.
 * Detects unenclosed areas (border escape) and applies a configurable 1-2 px anti-halo bleed
 * so colored fills tuck cleanly underneath enclosing ink outlines.
 */
object FloodFill {
    sealed interface Result {
        data object BlockedSeed : Result
        data object Unenclosed : Result
        data class Filled(
            val minX: Int,
            val minY: Int,
            val width: Int,
            val height: Int,
            val mask: PackedMask,
        ) : Result
    }

    fun fill(
        blocked: ByteArray,
        width: Int,
        height: Int,
        seedX: Int,
        seedY: Int,
        bleedPx: Int = 1,
    ): Result {
        if (width <= 2 || height <= 2 || blocked.size != width * height) return Result.BlockedSeed
        if (seedX !in 0 until width || seedY !in 0 until height) return Result.BlockedSeed
        if (blocked[seedY * width + seedX].toInt() != 0) return Result.BlockedSeed

        val filled = ByteArray(width * height)
        // Iterative scanline stack storing packed (y * width + x) seeds.
        var stack = IntArray(4096)
        var top = 0
        fun push(idx: Int) {
            if (top >= stack.size) stack = stack.copyOf(stack.size * 2)
            stack[top++] = idx
        }

        var minX = seedX; var maxX = seedX
        var minY = seedY; var maxY = seedY
        push(seedY * width + seedX)

        while (top > 0) {
            val seed = stack[--top]
            val y = seed / width
            val rowOff = y * width
            var x = seed - rowOff
            if (filled[rowOff + x].toInt() != 0 || blocked[rowOff + x].toInt() != 0) continue

            // Scan left to find span start.
            var left = x
            while (left > 0 && blocked[rowOff + left - 1].toInt() == 0 && filled[rowOff + left - 1].toInt() == 0) {
                left--
            }
            // Scan right to find span end.
            var right = x
            while (right < width - 1 && blocked[rowOff + right + 1].toInt() == 0 && filled[rowOff + right + 1].toInt() == 0) {
                right++
            }
            // If flood touches any outer border of the buffer, the region is not enclosed.
            if (left == 0 || right == width - 1 || y == 0 || y == height - 1) {
                return Result.Unenclosed
            }

            if (left < minX) minX = left
            if (right > maxX) maxX = right
            if (y < minY) minY = y
            if (y > maxY) maxY = y

            for (cx in left..right) {
                filled[rowOff + cx] = 1
            }

            // Enqueue contiguous open spans on row above and row below.
            for (ny in intArrayOf(y - 1, y + 1)) {
                val nOff = ny * width
                var inSpan = false
                for (cx in left..right) {
                    val open = blocked[nOff + cx].toInt() == 0 && filled[nOff + cx].toInt() == 0
                    if (open && !inSpan) {
                        push(nOff + cx)
                        inSpan = true
                    } else if (!open) {
                        inSpan = false
                    }
                }
            }
        }

        // Apply optional 1-2 px bleed into boundary anti-aliasing so fills tuck cleanly under outlines.
        val bleed = bleedPx.coerceIn(0, 2)
        val cropMinX = (minX - bleed).coerceAtLeast(0)
        val cropMinY = (minY - bleed).coerceAtLeast(0)
        val cropMaxX = (maxX + bleed).coerceAtMost(width - 1)
        val cropMaxY = (maxY + bleed).coerceAtMost(height - 1)
        val outW = cropMaxX - cropMinX + 1
        val outH = cropMaxY - cropMinY + 1

        var cur = ByteArray(outW * outH)
        for (ry in 0 until outH) {
            val srcOff = (cropMinY + ry) * width + cropMinX
            val dstOff = ry * outW
            for (rx in 0 until outW) {
                cur[dstOff + rx] = if (filled[srcOff + rx].toInt() != 0) 0xFF.toByte() else 0
            }
        }

        repeat(bleed) {
            val next = cur.copyOf()
            for (ry in 0 until outH) {
                val rowOff = ry * outW
                for (rx in 0 until outW) {
                    if (cur[rowOff + rx].toInt() != 0) continue
                    val hasNeighbor =
                        (rx > 0 && cur[rowOff + rx - 1].toInt() != 0) ||
                        (rx < outW - 1 && cur[rowOff + rx + 1].toInt() != 0) ||
                        (ry > 0 && cur[rowOff - outW + rx].toInt() != 0) ||
                        (ry < outH - 1 && cur[rowOff + outW + rx].toInt() != 0)
                    if (hasNeighbor) next[rowOff + rx] = 0xFF.toByte()
                }
            }
            cur = next
        }

        return Result.Filled(
            minX = cropMinX,
            minY = cropMinY,
            width = outW,
            height = outH,
            mask = PackedMask.fromAlpha(outW, outH, cur),
        )
    }
}
