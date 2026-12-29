package org.sketchfield.app

import kotlin.math.cos
import kotlin.math.sin
import org.sketchfield.v2.document.SceneDocument
import org.sketchfield.v2.document.WorldBounds
import org.sketchfield.v2.ink.InputPoint
import org.sketchfield.v2.ink.PackedSamples
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.tools.PackedMask

/**
 * Deterministic in-memory heavy multi-layer stress fixture for `scripts/bench-boox-heavy`.
 * Never persisted to SQLite; only activated in debuggable builds via `sketchfield.bench_heavy`.
 *
 * Mirrors a dense colorful illustration (2 layers, 48 large 1024x1024 fill masks, 200 multi-brush
 * strokes) so HWUI GrResourceCache pressure, software fill rasterization, live 4-way symmetry
 * Pencil rendering, pen-up commit, and undo/redo can all be gated automatically on hardware.
 */
internal object BenchHeavyFixture {
    fun buildDocument(): SceneDocument {
        val doc = SceneDocument()
        val layer1 = doc.activeLayerId
        val layer2 = doc.addLayer("Color Overlay")?.id ?: layer1

        // Reuse one realistic 1024x1024 circular-lobe mask across 48 distinct FillObjects
        // (each FillObject gets its own id -> distinct FillBitmapCache entry & HWUI Bitmap).
        val maskDim = 1024
        val alpha = ByteArray(maskDim * maskDim)
        val cx = maskDim * 0.5f
        val cy = maskDim * 0.5f
        val r2 = (maskDim * 0.42f) * (maskDim * 0.42f)
        for (y in 0 until maskDim) {
            val dy = y - cy
            val row = y * maskDim
            for (x in 0 until maskDim) {
                val dx = x - cx
                if (dx * dx + dy * dy <= r2) alpha[row + x] = 0xFF.toByte()
            }
        }
        val sharedMask = PackedMask.fromAlpha(maskDim, maskDim, alpha)

        val palette = listOf(
            PaletteColor.RED,
            PaletteColor.ORANGE,
            PaletteColor.YELLOW,
            PaletteColor.GREEN,
            PaletteColor.BLUE,
            PaletteColor.PURPLE,
        )

        // 24 fills on Layer 1 + 24 fills on Layer 2 arranged around the origin (4-quadrant spread).
        for (layerIdx in 0..1) {
            val lid = if (layerIdx == 0) layer1 else layer2
            doc.selectLayer(lid)
            for (i in 0 until 24) {
                val angle = (i / 24.0) * Math.PI * 2.0 + layerIdx * 0.13
                val rad = 1600.0 + (i % 4) * 900.0
                val ox = cos(angle) * rad
                val oy = sin(angle) * rad
                val half = 1100.0 + (i % 3) * 250.0
                doc.addFill(
                    bounds = WorldBounds(ox - half, oy - half, ox + half, oy + half),
                    color = palette[(i + layerIdx * 2) % palette.size],
                    mask = sharedMask,
                    layerId = lid,
                )
            }
            // 100 strokes per layer (200 total) mixing Pencil, Fineliner, and Contour.
            val brushes = listOf(ProductBrush.PENCIL, ProductBrush.FINELINER, ProductBrush.CONTOUR)
            for (i in 0 until 100) {
                val angle = (i / 100.0) * Math.PI * 2.0
                val r0 = 400.0 + (i % 10) * 350.0
                val pts = ArrayList<InputPoint>(16)
                for (k in 0 until 16) {
                    val t = k / 15.0
                    val a = angle + t * 0.35
                    val r = r0 + sin(t * Math.PI) * 420.0
                    pts.add(InputPoint(cos(a) * r, sin(a) * r, k * 12L, 0.35f + 0.45f * sin(t * Math.PI).toFloat(), 0.2f))
                }
                doc.addStroke(
                    brush = brushes[i % brushes.size],
                    color = PaletteColor.BLACK,
                    widthScale = 2.2f,
                    samples = PackedSamples.from(pts),
                    layerId = lid,
                )
            }
        }
        doc.selectLayer(layer2)
        // Add 4 closed square loops (one per quadrant near the origin) so 4-way Fill tests
        // deterministically enclose and flood-fill 4 regions at both fit-zoom and 100% zoom.
        for (qx in listOf(-1.0, 1.0)) {
            for (qy in listOf(-1.0, 1.0)) {
                val bx = qx * 260.0
                val by = qy * 260.0
                val h = 140.0
                val corners = listOf(
                    bx - h to by - h,
                    bx + h to by - h,
                    bx + h to by + h,
                    bx - h to by + h,
                    bx - h to by - h,
                )
                val pts = corners.mapIndexed { idx, (x, y) -> InputPoint(x, y, idx * 10L, 0.7f, 0f) }
                doc.addStroke(
                    brush = ProductBrush.FINELINER,
                    color = PaletteColor.BLACK,
                    widthScale = 2.0f,
                    samples = PackedSamples.from(pts),
                    layerId = layer2,
                )
            }
        }
        return doc
    }
}
