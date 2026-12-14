package org.sketchfield.prototype.checkpoint

import org.sketchfield.core.document.DocumentImage
import org.sketchfield.core.document.DocumentLayer
import org.sketchfield.core.document.DocumentText
import org.sketchfield.core.document.ImageAsset
import org.sketchfield.core.document.ImageBounds
import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.InkColor
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.CheckedOutputStream
import kotlin.math.roundToInt

/** SFCP draft 0. Private checkpoints and experimental backups deliberately share these exact bytes. */
internal object Draft0 {
    private const val MAGIC = 0x53464350 // SFCP
    private const val DRAFT = 0
    private const val STYLED_DRAFT = 1 // Adds brush size and contour breaks; no change to pressure samples.
    private const val COLOR_DRAFT = 2 // Adds brush behavior and opaque base color.
    private const val LAYER_DRAFT = 3 // Stores the stack and each stroke's layer.
    private const val IMAGE_DRAFT = 4 // Adds bounded image records after the ink.
    private const val SCALED_DRAFT = 5 // Adds per-stroke widthScale float for zoom-relative sizing.
    private const val OPACITY_DRAFT = 6 // Adds per-layer opacity byte (26..255).
    private const val POWER_DRAFT = 7 // Adds per-stroke groupId and DocumentText items.
    private const val SAMPLE_BYTES = 8 + 8 + 8 + 4 // x, y, time, pressure (big endian).
    const val MAX_STROKES = 20_000
    const val MAX_SAMPLES = 1_000_000 // Total across all strokes, not per record.

    class UnsupportedVersion(version: Int) : IOException("Unsupported prototype checkpoint version: $version")
    class StrokeLimitExceeded : IOException("Prototype stroke limit exceeded")

    fun read(input: InputStream): StrokeDocument = try {
        decode(input)
    } catch (e: EOFException) {
        throw IOException("Truncated prototype checkpoint", e)
    } catch (e: IllegalArgumentException) {
        throw IOException("Invalid prototype checkpoint: ${e.message}", e)
    }

    data class Seal(val bytes: Int, val crc: Long)

    fun write(snapshot: StrokeDocument.Snapshot, raw: OutputStream): Seal {
        val crc = CRC32()
        val out = DataOutputStream(CheckedOutputStream(raw, crc).buffered())
        out.writeInt(MAGIC)
        val version = when {
            snapshot.texts.isNotEmpty() || snapshot.strokes.any { it.groupId != 0L } -> POWER_DRAFT
            snapshot.layers.any { it.opacity < 1f } -> OPACITY_DRAFT
            snapshot.strokes.any { it.widthScale != 1f } -> SCALED_DRAFT
            snapshot.images.isNotEmpty() -> IMAGE_DRAFT
            snapshot.layers != DocumentLayer.DEFAULT -> LAYER_DRAFT
            snapshot.strokes.any { it.style != InkStyle.PEN || it.color != InkColor.BLACK } -> COLOR_DRAFT
            snapshot.strokes.any { it.size != PenSize.MEDIUM || it.breaks.isNotEmpty() } -> STYLED_DRAFT
            else -> DRAFT
        }
        out.writeInt(version)
        out.writeLong(snapshot.revision)
        out.writeLong(snapshot.nextId)
        if (version >= LAYER_DRAFT) {
            out.writeInt(snapshot.layers.size)
            for (layer in snapshot.layers) {
                out.writeLong(layer.id)
                out.writeUTF(layer.name)
                out.writeByte((if (layer.visible) 1 else 0) or (if (layer.locked) 2 else 0))
                if (version >= OPACITY_DRAFT) out.writeByte((layer.opacity * 255f).roundToInt().coerceIn(26, 255))
            }
        }
        val count = snapshot.strokes.size
        if (count > MAX_STROKES) throw StrokeLimitExceeded()
        out.writeInt(count)
        var remaining = MAX_SAMPLES
        for (stroke in snapshot.strokes) {
            val n = stroke.samples.size
            if (n !in 1..remaining) throw IOException("Prototype sample count outside limit")
            remaining -= n
            out.writeLong(stroke.id)
            if (version >= LAYER_DRAFT) out.writeLong(stroke.layerId)
            out.writeInt(n)
            if (version >= STYLED_DRAFT) {
                out.writeByte(stroke.size.wire)
                if (version >= COLOR_DRAFT) {
                    out.writeByte(stroke.style.wire)
                    out.writeByte(stroke.color.wire)
                }
                if (version >= SCALED_DRAFT) out.writeFloat(stroke.widthScale)
                if (version >= POWER_DRAFT) out.writeLong(stroke.groupId)
                out.writeInt(stroke.breaks.size)
                for (index in stroke.breaks) out.writeInt(index)
            }
            for (p in stroke.samples) {
                out.writeDouble(p.x)
                out.writeDouble(p.y)
                out.writeLong(p.timeMs)
                out.writeFloat(p.pressure)
            }
        }
        if (version >= IMAGE_DRAFT) {
            out.writeInt(snapshot.images.size)
            snapshot.images.forEach { writeImage(out, it) }
        }
        if (version >= POWER_DRAFT) {
            out.writeInt(snapshot.texts.size)
            for (t in snapshot.texts) {
                out.writeLong(t.id)
                out.writeLong(t.layerId)
                out.writeDouble(t.x)
                out.writeDouble(t.y)
                out.writeFloat(t.fontSize)
                out.writeByte(t.color.wire)
                out.writeUTF(t.text)
            }
        }
        out.flush()
        out.writeInt(crc.value.toInt()) // Payload CRC for the independent reader.
        out.flush()
        return Seal(out.size(), crc.value) // Expected bytes/CRC of the complete file, including footer.
    }

    /** Compare a closed file's read-back with our encoder, stopping at the first excess byte.
     * For a provider this verifies the bytes it serves now, not durable or atomic replacement. */
    fun verify(input: InputStream, expected: Seal) {
        val crc = CRC32()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var left = expected.bytes
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(left, buffer.size))
            if (n <= 0) break
            crc.update(buffer, 0, n)
            left -= n
        }
        if (left != 0 || input.read() != -1 || crc.value != expected.crc) {
            throw IOException("Prototype stage differs from encoded checkpoint")
        }
    }

    private fun decode(raw: InputStream): StrokeDocument {
        val crc = CRC32()
        // Buffer below the checksum so read-ahead does not count the trailing CRC as payload.
        val input = DataInputStream(CheckedInputStream(raw.buffered(), crc))
        if (input.readInt() != MAGIC) throw IOException("Not a prototype checkpoint")
        val version = input.readInt()
        if (version !in DRAFT..POWER_DRAFT) throw UnsupportedVersion(version)
        val revision = input.readLong()
        val nextId = input.readLong()
        val layers = if (version >= LAYER_DRAFT) {
            val n = input.readInt()
            require(n in 1..DocumentLayer.LIMIT)
            List(n) {
                val id = input.readLong()
                val title = input.readUTF()
                val flags = input.readUnsignedByte()
                require(flags in 0..3)
                val opacity = if (version >= OPACITY_DRAFT) {
                    val raw = input.readUnsignedByte()
                    require(raw in 26..255)
                    if (raw == 255) 1f else (raw / 255f).coerceIn(DocumentLayer.MIN_OPACITY, 1f)
                } else 1f
                DocumentLayer(id, title, flags and 1 != 0, flags and 2 != 0, opacity)
            }
        } else DocumentLayer.DEFAULT
        val count = input.readInt()
        if (count !in 0..MAX_STROKES) throw IOException("Invalid prototype stroke count: $count")
        var remaining = MAX_SAMPLES
        val strokes = ArrayList<Stroke>()
        val batch = ByteBuffer.allocate(DEFAULT_BUFFER_SIZE)
        repeat(count) {
            val id = input.readLong()
            val layer = if (version >= LAYER_DRAFT) input.readLong() else DocumentLayer.BASE_ID
            val n = input.readInt()
            if (n !in 1..remaining) throw IOException("Invalid prototype sample count: $n")
            remaining -= n
            val size = if (version >= STYLED_DRAFT) PenSize.decode(input.readUnsignedByte()) else PenSize.MEDIUM
            val style = if (version >= COLOR_DRAFT) InkStyle.decode(input.readUnsignedByte()) else InkStyle.PEN
            val color = if (version >= COLOR_DRAFT) InkColor.decode(input.readUnsignedByte()) else InkColor.BLACK
            val widthScale = if (version >= SCALED_DRAFT) input.readFloat().also {
                require(it.isFinite() && it > 0f) { "Invalid stroke width scale" }
            } else 1f
            val groupId = if (version >= POWER_DRAFT) input.readLong().also {
                require(it >= 0L) { "Invalid stroke group id" }
            } else 0L
            val breaks = if (version >= STYLED_DRAFT) {
                val k = input.readInt()
                require(k in 0 until n)
                buildSet {
                    var previous = 0
                    repeat(k) {
                        val index = input.readInt()
                        require(index > previous && index < n)
                        add(index)
                        previous = index
                    }
                }
            } else emptySet()
            val samples = ArrayList<StrokeSample>() // Grow only for samples actually read.
            // One checksummed bulk read per batch, not four stream/checksum calls per point.
            // Only request declared sample bytes: read-ahead must not fold the footer into the CRC.
            var left = n
            while (left > 0) {
                val points = minOf(left, batch.capacity() / SAMPLE_BYTES)
                input.readFully(batch.array(), 0, points * SAMPLE_BYTES)
                batch.rewind()
                repeat(points) { samples.add(StrokeSample(batch.double, batch.double, batch.long, batch.float)) }
                left -= points
            }
            strokes.add(Stroke(id, samples, size, breaks, style, color, layer, widthScale, groupId)) // Recompute ink bounds; do not persist derived geometry.
        }
        val images = if (version >= IMAGE_DRAFT) {
            val n = input.readInt()
            val minImages = if (version >= SCALED_DRAFT) 0 else 1
            require(n in minImages..ImageAsset.MAX_IMAGES)
            List(n) { readImage(input) }
        } else emptyList()
        val texts = if (version >= POWER_DRAFT) {
            val n = input.readInt()
            require(n in 0..DocumentText.MAX_TEXTS)
            List(n) {
                val id = input.readLong()
                val layerId = input.readLong()
                val x = input.readDouble()
                val y = input.readDouble()
                val fontSize = input.readFloat()
                val color = InkColor.decode(input.readUnsignedByte())
                val text = input.readUTF()
                DocumentText(id, layerId, x, y, text, fontSize, color)
            }
        } else emptyList()
        val payloadCrc = crc.value.toInt()
        if (input.readInt() != payloadCrc) throw IOException("Prototype checkpoint checksum mismatch")
        if (input.read() != -1) throw IOException("Trailing data in prototype checkpoint")
        return StrokeDocument(revision, nextId, strokes, layers, images, texts)
    }

    const val IMAGE_HEADER_BYTES = 2 * 8 + 4 * 8 + 3 * 4

    fun writeImage(out: DataOutputStream, image: DocumentImage) {
        out.writeLong(image.id)
        out.writeLong(image.layerId)
        with(image.bounds) {
            out.writeDouble(left)
            out.writeDouble(top)
            out.writeDouble(right)
            out.writeDouble(bottom)
        }
        with(image.asset) {
            out.writeInt(width)
            out.writeInt(height)
            out.writeInt(byteCount)
            writeTo(out)
        }
    }

    fun readImage(input: DataInputStream): DocumentImage {
        val id = input.readLong()
        val layer = input.readLong()
        val bounds = ImageBounds(input.readDouble(), input.readDouble(), input.readDouble(), input.readDouble())
        val width = input.readInt()
        val height = input.readInt()
        val n = input.readInt()
        require(n in 1..ImageAsset.MAX_BYTES)
        val bytes = ByteArray(n).also(input::readFully)
        return DocumentImage(id, layer, ImageAsset(width, height, bytes), bounds)
    }
}
