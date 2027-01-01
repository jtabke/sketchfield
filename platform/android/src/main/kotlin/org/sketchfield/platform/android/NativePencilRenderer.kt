package org.sketchfield.platform.android

import android.graphics.Bitmap
import org.sketchfield.v2.ink.PackedSamples

/**
 * Optional hardware-matched Charcoal/Pencil renderer hook (implemented by `platform/boox`
 * via Onyx's native `NeoCharcoalPen` so committed Pencil strokes match BOOX live raw ink
 * pixel-for-pixel). Null on generic Android devices (falls back to GPU `PencilDabs`).
 */
interface NativePencilRenderer {
    data class TextureChunk(val x: Float, val y: Float, val bitmap: Bitmap)

    fun renderCharcoal(
        originX: Double,
        originY: Double,
        samples: PackedSamples,
        strokeWidthPx: Float,
        argb: Int,
    ): List<TextureChunk>?
}

object NativePencilRegistry {
    @Volatile
    var renderer: NativePencilRenderer? = null
}
