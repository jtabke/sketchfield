package org.sketchfield.fixtures

import org.sketchfield.core.document.StrokeDocument
import org.sketchfield.core.ink.StrokeSample
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.Random

/** W1/W2 v1. Same 100 interleaved strokes in the 512 × 512 home view; W1 is a prefix of W2. */
internal fun populateReplayScene(document: StrokeDocument, size: Int): String {
    val random = Random(31L)
    repeat(size) { i ->
        val home = i < 1000 && i % 10 == 0
        val x = if (home) 8 + i / 10 % 10 * 20 else 1024 + i % 100 * 20
        val y = if (home) 8 + i / 100 * 32 else 8 + i / 100 * 16
        document.addStroke(List(64) { j ->
            StrokeSample(x + j * 0.25, y + random.nextInt(9) * 0.25, i * 100L + j, random.nextInt(17) / 16f)
        })
    }
    return checkReplayPrefix(document, size)
}

/** Also audit a recovered file with one new proof mark after its original ordered records. */
internal fun checkReplayPrefix(document: StrokeDocument, size: Int): String {
    val expected = when (size) {
        1000 -> "6e6d7228941b05eee74cf09ab796d645a0221a11a8c3bb9f1ad38e52b28896de"
        10000 -> "01f2e692533ac91c58cb6e97704ff88dc9305a1bbe3c2ce8bb910b6308eb4a5a"
        else -> error("Not a W1/W2 scene: $size")
    }
    val digest = MessageDigest.getInstance("SHA-256")
    val bytes = ByteBuffer.allocate(8 + 64 * 28) // Big endian: id, then (x, y, timeMs, pressure).
    repeat(size) { i ->
        val stroke = document[i]
        check(stroke.samples.size == 64)
        bytes.clear()
        bytes.putLong(stroke.id)
        for (s in stroke.samples) bytes.putDouble(s.x).putDouble(s.y).putLong(s.timeMs).putFloat(s.pressure)
        digest.update(bytes.array())
    }
    val hash = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    check(hash == expected) { "size=$size: fixture digest changed: $hash" }
    return hash
}
