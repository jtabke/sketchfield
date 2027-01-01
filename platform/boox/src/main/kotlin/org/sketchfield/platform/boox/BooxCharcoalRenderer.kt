package org.sketchfield.platform.boox

import android.util.Log
import com.onyx.android.sdk.base.data.TouchPoint
import com.onyx.android.sdk.pen.NeoCharcoalPen
import com.onyx.android.sdk.pen.NeoPenConfig
import com.onyx.android.sdk.pen.PenResult
import com.onyx.android.sdk.pen.PenTextureResult
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.roundToInt
import org.sketchfield.platform.android.NativePencilRenderer
import org.sketchfield.v2.ink.PackedSamples

/**
 * Renders committed Pencil strokes through Onyx's exact native C++ [NeoCharcoalPen] engine
 * (`libneopen_jni.so`), giving pixel-for-pixel parity with BOOX `TouchHelper.STROKE_STYLE_CHARCOAL`
 * live raw ink (exact grain, lightness, soft edges, tilt widening, and overlap buildup).
 */
class BooxCharcoalRenderer : NativePencilRenderer {
    private val lock = Any()
    @Volatile private var nativeAvailable = true

    override fun renderCharcoal(
        originX: Double,
        originY: Double,
        samples: PackedSamples,
        strokeWidthPx: Float,
        argb: Int,
    ): List<NativePencilRenderer.TextureChunk>? {
        if (!nativeAvailable) return null
        val n = samples.size
        if (n == 0) return null

        // Shift stroke into strictly positive coordinates so NeoPenNative never clips negative axes.
        var minX = 0f
        var minY = 0f
        val relX = FloatArray(n)
        val relY = FloatArray(n)
        for (i in 0 until n) {
            val rx = (samples.x(i) - originX).toFloat()
            val ry = (samples.y(i) - originY).toFloat()
            relX[i] = rx
            relY[i] = ry
            if (rx < minX) minX = rx
            if (ry < minY) minY = ry
        }
        val pad = maxOf(32f, strokeWidthPx * 4f)
        val shiftX = pad - minX
        val shiftY = pad - minY

        val pts = ArrayList<TouchPoint>(maxOf(n, 2))
        for (i in 0 until n) {
            val tiltDeg = ((samples.tiltRad(i) * 180.0 / PI).roundToInt()).coerceIn(0, 85)
            // PackedSamples stores PressureFeel.BALANCED-calibrated pressure (which boosts light
            // 0.18 sketching force to ~0.50). Invert back to linear raw Wacom force so NeoCharcoalPen
            // receives the exact same pressure distribution as BOOX hardware TouchHelper!
            val rawPressure = uncalibrateBalancedPressure(samples.pressure(i))
            pts.add(
                TouchPoint(
                    relX[i] + shiftX,
                    relY[i] + shiftY,
                    rawPressure,
                    1f,
                    tiltDeg,
                    0,
                    samples.timeMs(i),
                ),
            )
        }
        if (pts.size == 1) {
            val p0 = pts[0]
            pts.add(TouchPoint(p0.x + 0.5f, p0.y + 0.5f, p0.pressure, 1f, p0.tiltX, 0, p0.timestamp + 4L))
        }

        val chunks = ArrayList<NativePencilRenderer.TextureChunk>(4)
        fun collect(pair: Pair<PenResult?, PenResult?>?) {
            val tex = pair?.first as? PenTextureResult ?: return
            for (ink in tex.textures) {
                val bmp = ink.bitmap
                if (bmp.width > 0 && bmp.height > 0) {
                    chunks.add(
                        NativePencilRenderer.TextureChunk(
                            x = ink.x - shiftX,
                            y = ink.y - shiftY,
                            bitmap = bmp,
                        ),
                    )
                }
            }
        }

        return synchronized(lock) {
            if (!nativeAvailable) return@synchronized null
            var pen: NeoCharcoalPen? = null
            try {
                val config = NeoPenConfig()
                    .setType(NeoPenConfig.NEOPEN_PEN_TYPE_CHARCOAL)
                    .setColor(argb)
                    .setWidth(strokeWidthPx)
                    .setTiltEnabled(true)
                    .setTiltScale(CHARCOAL_TILT_SCALE)
                    .setMaxTouchPressure(1.0f)
                pen = NeoCharcoalPen.create(config)
                if (pen == null) {
                    Log.w(TAG, "NeoCharcoalPen.create returned null; falling back to GPU PencilDabs")
                    nativeAvailable = false
                    return@synchronized null
                }
                collect(pen.onPenDown(pts[0], false))
                if (pts.size > 2) {
                    collect(pen.onPenMove(pts.subList(1, pts.size - 1), pts[0], false))
                }
                collect(pen.onPenUp(pts[pts.size - 1], false))
                if (chunks.isEmpty()) null else chunks
            } catch (t: Throwable) {
                Log.w(TAG, "NeoCharcoalPen unavailable; falling back to GPU PencilDabs", t)
                nativeAvailable = false
                null
            } finally {
                runCatching { pen?.destroy() }
            }
        }
    }

    companion object {
        private const val TAG = "SketchfieldBooxCharcoal"
        internal const val CHARCOAL_TILT_SCALE = 1.8f

        /** Exact closed-form inverse of PressureFeel.BALANCED (gamma=0.78, k=0.55). */
        private fun uncalibrateBalancedPressure(cal: Float): Float {
            val c = cal.coerceIn(0.005f, 1.0f).toDouble()
            if (c >= 0.999) return 1.0f
            val pg = (0.55 * c) / (1.55 - c)
            return pg.pow(1.0 / 0.78).toFloat().coerceIn(0.01f, 1.0f)
        }
    }
}
