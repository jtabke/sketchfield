package org.sketchfield.core.document

import java.io.OutputStream
import org.sketchfield.core.ink.InkBounds

/** An owned, normalized raster. The core carries its portable bytes but never decodes them. */
class ImageAsset(val width: Int, val height: Int, encoded: ByteArray) {
    init {
        require(width in 1..MAX_EDGE && height in 1..MAX_EDGE)
        require(encoded.size in 1..MAX_BYTES)
    }
    private val bytes = encoded.copyOf()
    val byteCount get() = bytes.size
    fun writeTo(out: OutputStream) = out.write(copyBytes())
    fun copyBytes() = bytes.copyOf()

    companion object {
        const val MAX_EDGE = 1024
        const val MAX_BYTES = 1024 * 1024
        const val MAX_IMAGES = 8
    }
}

/** Images are ordered by ID below ink on their layer. Geometry is in document coordinates. */
data class DocumentImage(val id: Long, val layerId: Long, val asset: ImageAsset, val bounds: ImageBounds)

/** Positive raster area with coordinates bounded for portable rendering. */
data class ImageBounds(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    init { require(isValid(left, top, right, bottom)) }

    fun intersects(bounds: InkBounds) =
        left <= bounds.right && right >= bounds.left && top <= bounds.bottom && bottom >= bounds.top

    internal fun extent() = InkBounds(left, top, right, bottom)

    companion object {
        private const val LIMIT = 1e12

        fun orNull(left: Double, top: Double, right: Double, bottom: Double): ImageBounds? =
            if (isValid(left, top, right, bottom)) ImageBounds(left, top, right, bottom) else null

        private fun isValid(left: Double, top: Double, right: Double, bottom: Double) =
            left >= -LIMIT && top >= -LIMIT && right <= LIMIT && bottom <= LIMIT && right > left && bottom > top
    }
}
