package org.sketchfield.prototype.editor

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.sketchfield.core.document.ImageAsset

/** Zero-dependency PDF page rasterizer using Android's PdfRenderer on an isolated worker thread. */
internal object PdfPageImport {
    private val main = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(2)) {
        Thread(it, "sketch-pdf-import")
    }

    fun inspectPageCount(resolver: ContentResolver, uri: Uri, done: (Result<Int>) -> Unit) {
        submit(done) {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Expected content URI" }
            val pfd = resolver.openFileDescriptor(uri, "r") ?: throw IOException("Cannot open PDF")
            pfd.use { fd ->
                PdfRenderer(fd).use { renderer ->
                    val count = renderer.pageCount
                    if (count <= 0) throw IOException("PDF contains no pages")
                    count
                }
            }
        }
    }

    fun renderPages(
        resolver: ContentResolver,
        uri: Uri,
        startPageZeroBased: Int,
        count: Int,
        done: (Result<List<ImageAsset>>) -> Unit,
    ) {
        submit(done) {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Expected content URI" }
            require(startPageZeroBased >= 0 && count > 0) { "Invalid PDF page range" }
            val pfd = resolver.openFileDescriptor(uri, "r") ?: throw IOException("Cannot open PDF")
            pfd.use { fd ->
                PdfRenderer(fd).use { renderer ->
                    val total = renderer.pageCount
                    if (startPageZeroBased >= total) throw IOException("PDF page out of range")
                    val end = minOf(total, startPageZeroBased + count)
                    val assets = ArrayList<ImageAsset>(end - startPageZeroBased)
                    for (index in startPageZeroBased until end) {
                        renderer.openPage(index).use { page ->
                            assets.add(renderSinglePage(page))
                        }
                    }
                    assets
                }
            }
        }
    }

    private fun renderSinglePage(page: PdfRenderer.Page): ImageAsset {
        val pw = page.width.coerceAtLeast(1)
        val ph = page.height.coerceAtLeast(1)
        val scale = ImageAsset.MAX_EDGE.toDouble() / maxOf(pw, ph)
        var width = (pw * scale).roundToInt().coerceIn(1, ImageAsset.MAX_EDGE)
        var height = (ph * scale).roundToInt().coerceIn(1, ImageAsset.MAX_EDGE)
        var bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val encoded = ByteArrayOutputStream()
            while (true) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, encoded)) {
                    throw IOException("Cannot encode PDF page")
                }
                if (encoded.size() <= ImageAsset.MAX_BYTES) {
                    val asset = ImageAsset(bitmap.width, bitmap.height, encoded.toByteArray())
                    ImageRaster.rememberExternal(asset, bitmap)
                    return asset
                }
                encoded.reset()
                width = (bitmap.width * 0.8).roundToInt().coerceAtLeast(1)
                height = (bitmap.height * 0.8).roundToInt().coerceAtLeast(1)
                val smaller = Bitmap.createScaledBitmap(bitmap, width, height, true)
                bitmap.recycle()
                bitmap = smaller
            }
        } catch (t: Throwable) {
            bitmap.recycle()
            throw t
        }
    }

    private fun <T> submit(done: (Result<T>) -> Unit, work: () -> T) {
        try {
            worker.execute {
                val result = try { Result.success(work()) }
                catch (e: Exception) { Result.failure(e) }
                catch (e: OutOfMemoryError) { Result.failure(IOException("Not enough memory to render PDF page", e)) }
                main.post { done(result) }
            }
        } catch (e: RejectedExecutionException) {
            done(Result.failure(e))
        }
    }
}
