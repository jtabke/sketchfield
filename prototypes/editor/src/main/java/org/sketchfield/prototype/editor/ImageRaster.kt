package org.sketchfield.prototype.editor

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.WeakHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.sketchfield.core.canvas.Viewport
import org.sketchfield.core.document.DocumentImage
import org.sketchfield.core.document.DocumentLayer
import org.sketchfield.core.document.ImageAsset
import org.sketchfield.core.document.ImageBounds
import org.sketchfield.core.document.Stroke

/** Slow providers never occupy the sketch writer. Bound queued imports across Activity recreation. */
internal object ImageImports {
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1)) {
        Thread(it, "sketch-image-import")
    }

    fun load(resolver: ContentResolver, uri: Uri, done: (Result<ImageAsset>) -> Unit) {
        try {
            worker.execute {
                val result = try { Result.success(ImageRaster.import(resolver, uri)) }
                catch (e: Exception) { Result.failure(e) }
                main.post { done(result) }
            }
        } catch (e: RejectedExecutionException) {
            done(Result.failure(e))
        }
    }
}

/** Android's import boundary. Normalize orientation, drop metadata and bound both source and output. */
internal object ImageRaster {
    private const val MAX_SOURCE_BYTES = 24 * 1024 * 1024
    private const val MAX_SOURCE_PIXELS = 64L * 1024 * 1024
    private val bitmaps = WeakHashMap<ImageAsset, Bitmap>()

    fun cached(asset: ImageAsset): Bitmap? = synchronized(bitmaps) { bitmaps[asset] }

    internal fun rememberExternal(asset: ImageAsset, bitmap: Bitmap) = remember(asset, bitmap)

    private fun remember(asset: ImageAsset, bitmap: Bitmap) = synchronized(bitmaps) { bitmaps[asset] = bitmap }

    fun import(resolver: ContentResolver, uri: Uri): ImageAsset = allocate {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val input = resolver.openInputStream(uri) ?: throw IOException("No image stream")
        val source = input.use { stream ->
            val bytes = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            while (true) {
                val n = stream.read(chunk)
                if (n == -1) break
                if (n > MAX_SOURCE_BYTES - bytes.size()) throw IOException("Image file exceeds import limit")
                bytes.write(chunk, 0, n)
            }
            bytes.toByteArray()
        }
        normalize(source)
    }

    private fun normalize(source: ByteArray): ImageAsset {
        var bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(source))) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            if (w <= 0 || h <= 0 || w.toLong() * h > MAX_SOURCE_PIXELS || maxOf(w, h) > 32768) {
                throw IOException("Image dimensions exceed import limit")
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val ratio = minOf(1.0, ImageAsset.MAX_EDGE.toDouble() / maxOf(w, h))
            decoder.setTargetSize((w * ratio).roundToInt().coerceAtLeast(1), (h * ratio).roundToInt().coerceAtLeast(1))
        }
        try {
            val encoded = ByteArrayOutputStream()
            while (true) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded)) throw IOException("Cannot encode image")
                if (encoded.size() <= ImageAsset.MAX_BYTES) {
                    return ImageAsset(bitmap.width, bitmap.height, encoded.toByteArray()).also { remember(it, bitmap) }
                }
                encoded.reset()
                val smaller = Bitmap.createScaledBitmap(bitmap, (bitmap.width * .75).roundToInt().coerceAtLeast(1),
                    (bitmap.height * .75).roundToInt().coerceAtLeast(1), true)
                bitmap.recycle()
                bitmap = smaller
            }
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

    /** Worker only. Retain decoded pixels for the editor and its Undo history, not the list or exports. */
    fun prepare(images: List<DocumentImage>) {
        for ((_, _, asset) in images) if (cached(asset) == null) remember(asset, decode(asset))
    }

    /** Worker only. Validate every imported raster before publishing a restored copy. */
    fun validate(images: List<DocumentImage>) {
        for ((_, _, asset) in images) decode(asset).recycle()
    }

    fun decode(asset: ImageAsset): Bitmap = allocate {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(asset.copyBytes()))) { decoder, info, _ ->
            if (info.mimeType != "image/png" || info.size.width != asset.width || info.size.height != asset.height || info.isAnimated) {
                throw IOException("Invalid embedded image")
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
    }

    private inline fun <T> allocate(work: () -> T): T = try { work() }
    catch (e: OutOfMemoryError) { throw IOException("Could not allocate image", e) }
}

internal class CanvasImages(private val camera: Viewport) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val box = RectF()

    fun draw(canvas: Canvas, image: DocumentImage, bounds: ImageBounds = image.bounds, alpha: Int = 255) {
        val bitmap = ImageRaster.cached(image.asset) ?: return // Recovery/import prepare before owner publication.
        paint.alpha = alpha.coerceIn(0, 255)
        drawBitmap(canvas, bitmap, bounds)
        paint.alpha = 255
    }

    /** Use only on a transfer/preview worker with a software output canvas. */
    fun drawForOutput(canvas: Canvas, image: DocumentImage) {
        val bitmap = ImageRaster.decode(image.asset)
        try { drawBitmap(canvas, bitmap, image.bounds) } finally { bitmap.recycle() }
    }

    private fun drawBitmap(canvas: Canvas, bitmap: Bitmap, bounds: ImageBounds) {
        val x = camera.viewX(bounds.left, bounds.top)
        val y = camera.viewY(bounds.top, bounds.left)
        box.set(0f, 0f, ((bounds.right - bounds.left) * camera.scale).toFloat(),
            ((bounds.bottom - bounds.top) * camera.scale).toFloat())
        val saved = canvas.save()
        canvas.translate(x, y)
        canvas.rotate(Math.toDegrees(camera.angle).toFloat())
        canvas.drawBitmap(bitmap, null, box, paint)
        canvas.restoreToCount(saved)
    }
}

/** Merge bounded image rows with already layer-ordered ink, keeping images below ink on each layer. */
internal inline fun replayScene(
    layers: List<DocumentLayer>, images: List<DocumentImage>, strokes: List<Stroke>,
    drawImage: (DocumentImage) -> Unit, drawStroke: (Stroke) -> Unit,
) {
    if (images.isEmpty()) {
        strokes.forEach(drawStroke)
        return
    }
    var index = 0
    for (layer in layers) {
        if (!layer.visible) continue
        for (image in images) if (image.layerId == layer.id) drawImage(image)
        while (index < strokes.size && strokes[index].layerId == layer.id) drawStroke(strokes[index++])
    }
}
