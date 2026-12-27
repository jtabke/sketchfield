package org.sketchfield.platform.android

import android.graphics.Bitmap
import java.nio.ByteBuffer
import org.sketchfield.v2.document.FillObject

/**
 * Byte-budgeted, access-ordered LRU cache of decoded `ALPHA_8` [Bitmap] masks for [FillObject]s.
 * Keeps native/GPU fill memory bounded at [MAX_FILL_CACHE_BYTES] and recycles dead/evicted masks.
 */
internal class FillBitmapCache(
    private val maxBytes: Long = MAX_FILL_CACHE_BYTES,
) {
    private val cache = LinkedHashMap<Long, Bitmap>(32, 0.75f, true)
    private var totalBytes: Long = 0L

    val size: Int get() = cache.size

    fun shouldPrune(): Boolean = totalBytes > maxBytes / 2 || cache.size > 16

    fun getOrDecode(obj: FillObject): Bitmap =
        cache[obj.id] ?: run {
            val alpha = obj.mask.decodeAlpha()
            val created = Bitmap.createBitmap(obj.mask.width, obj.mask.height, Bitmap.Config.ALPHA_8).apply {
                copyPixelsFromBuffer(ByteBuffer.wrap(alpha))
            }
            cache[obj.id] = created
            totalBytes += created.allocationByteCount.toLong()
            evictToBudget(keepId = obj.id)
            created
        }

    fun pruneDead(liveIds: Set<Long>) {
        val dead = cache.keys.filter { it !in liveIds }
        for (id in dead) remove(id)
    }

    fun clear() {
        for (bmp in cache.values) bmp.recycle()
        cache.clear()
        totalBytes = 0L
    }

    private fun remove(id: Long) {
        val bmp = cache.remove(id) ?: return
        totalBytes = (totalBytes - bmp.allocationByteCount.toLong()).coerceAtLeast(0L)
        bmp.recycle()
    }

    private fun evictToBudget(keepId: Long) {
        if (totalBytes <= maxBytes) return
        val it = cache.entries.iterator()
        while (it.hasNext() && totalBytes > maxBytes) {
            val entry = it.next()
            if (entry.key == keepId) continue
            totalBytes = (totalBytes - entry.value.allocationByteCount.toLong()).coerceAtLeast(0L)
            entry.value.recycle()
            it.remove()
        }
    }

    companion object {
        const val MAX_FILL_CACHE_BYTES = 24L * 1024L * 1024L
    }
}
