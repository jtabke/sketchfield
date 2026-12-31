package org.sketchfield.app

import android.content.SharedPreferences
import org.sketchfield.v2.canvas.PaperPattern
import org.sketchfield.v2.canvas.PaperTone
import org.sketchfield.v2.ink.PaletteColor
import org.sketchfield.v2.ink.PressureFeel
import org.sketchfield.v2.ink.ProductBrush
import org.sketchfield.v2.ink.StylusProfile
import org.sketchfield.v2.tools.EraserStyle
import org.sketchfield.v2.tools.LineStyle

/**
 * Typed persistence wrapper for [StudioActivity] user preferences.
 * Preserves exact SharedPreferences keys so existing user settings migrate losslessly.
 */
internal class StudioPreferences(private val prefs: SharedPreferences) {

    var railOnRight: Boolean
        get() = prefs.getBoolean(KEY_RAIL_RIGHT, false)
        set(value) = prefs.edit().putBoolean(KEY_RAIL_RIGHT, value).apply()

    var rotationLocked: Boolean
        get() = prefs.getBoolean(KEY_ROTATION_LOCKED, false)
        set(value) = prefs.edit().putBoolean(KEY_ROTATION_LOCKED, value).apply()

    var shapeRecognition: Boolean
        get() = prefs.getBoolean(KEY_SHAPE_RECOGNITION, true)
        set(value) = prefs.edit().putBoolean(KEY_SHAPE_RECOGNITION, value).apply()

    var activeBrush: ProductBrush
        get() = ProductBrush.decode(prefs.getInt(KEY_ACTIVE_BRUSH, ProductBrush.PENCIL.wire))
        set(value) = prefs.edit().putInt(KEY_ACTIVE_BRUSH, value.wire).apply()

    var pressureFeel: PressureFeel
        get() = PressureFeel.decode(prefs.getInt(KEY_PRESSURE_FEEL, PressureFeel.BALANCED.wire))
        set(value) = prefs.edit().putInt(KEY_PRESSURE_FEEL, value.wire).apply()

    var paperTone: PaperTone
        get() = PaperTone.decode(prefs.getInt(KEY_PAPER_TONE, PaperTone.WHITE.wire))
        set(value) = prefs.edit().putInt(KEY_PAPER_TONE, value.wire).apply()

    var paperPattern: PaperPattern
        get() = PaperPattern.decode(prefs.getInt(KEY_PAPER_PATTERN, PaperPattern.NONE.wire))
        set(value) = prefs.edit().putInt(KEY_PAPER_PATTERN, value.wire).apply()

    var eraserStyle: EraserStyle
        get() = EraserStyle.decode(prefs.getInt(KEY_ERASER_STYLE, EraserStyle.PARTIAL.wire))
        set(value) = prefs.edit().putInt(KEY_ERASER_STYLE, value.wire).apply()

    var eraserRadiusPx: Float
        get() = prefs.getFloat(KEY_ERASER_RADIUS_PX, DEFAULT_ERASER_RADIUS_PX)
            .coerceIn(MIN_ERASER_RADIUS_PX, MAX_ERASER_RADIUS_PX)
        set(value) = prefs.edit()
            .putFloat(KEY_ERASER_RADIUS_PX, value.coerceIn(MIN_ERASER_RADIUS_PX, MAX_ERASER_RADIUS_PX))
            .apply()

    var lineStyle: LineStyle
        get() = LineStyle.decode(prefs.getInt(KEY_LINE_STYLE, LineStyle.SOLID.wire))
        set(value) = prefs.edit().putInt(KEY_LINE_STYLE, value.wire).apply()

    var lastNotebookId: String?
        get() = prefs.getString(KEY_LAST_NOTEBOOK_ID, null)
        set(value) = prefs.edit().putString(KEY_LAST_NOTEBOOK_ID, value).apply()

    var stylusProfile: StylusProfile
        get() = StylusProfile(
            minForce = prefs.getFloat(KEY_STYLUS_MIN, StylusProfile.DEFAULT_MIN_FORCE),
            midForce = prefs.getFloat(KEY_STYLUS_MID, StylusProfile.DEFAULT_MID_FORCE),
            maxForce = prefs.getFloat(KEY_STYLUS_MAX, StylusProfile.DEFAULT_MAX_FORCE),
        )
        set(value) {
            prefs.edit()
                .putFloat(KEY_STYLUS_MIN, value.minForce)
                .putFloat(KEY_STYLUS_MID, value.midForce)
                .putFloat(KEY_STYLUS_MAX, value.maxForce)
                .apply()
        }

    fun resetStylusProfile() {
        prefs.edit()
            .remove(KEY_STYLUS_MIN)
            .remove(KEY_STYLUS_MID)
            .remove(KEY_STYLUS_MAX)
            .apply()
    }

    fun brushColor(brush: ProductBrush, default: PaletteColor): PaletteColor =
        PaletteColor.decode(prefs.getInt("$KEY_COLOR_PREFIX${brush.wire}", default.wire))

    fun setBrushColor(brush: ProductBrush, color: PaletteColor) {
        prefs.edit().putInt("$KEY_COLOR_PREFIX${brush.wire}", color.wire).apply()
    }

    fun brushScale(brush: ProductBrush): Float =
        prefs.getFloat("$KEY_SCALE_PREFIX${brush.wire}", brush.defaultScale)
            .coerceIn(MIN_BRUSH_SCALE, MAX_BRUSH_SCALE)

    fun setBrushScale(brush: ProductBrush, scale: Float) {
        prefs.edit()
            .putFloat("$KEY_SCALE_PREFIX${brush.wire}", scale.coerceIn(MIN_BRUSH_SCALE, MAX_BRUSH_SCALE))
            .apply()
    }

    companion object {
        private const val KEY_RAIL_RIGHT = "rail_right"
        private const val KEY_ROTATION_LOCKED = "rotation_locked"
        private const val KEY_SHAPE_RECOGNITION = "shape_recognition"
        private const val KEY_ACTIVE_BRUSH = "active_brush"
        private const val KEY_PRESSURE_FEEL = "pressure_feel"
        private const val KEY_PAPER_TONE = "paper_tone"
        private const val KEY_PAPER_PATTERN = "paper_pattern"
        private const val KEY_ERASER_STYLE = "eraser_style"
        private const val KEY_ERASER_RADIUS_PX = "eraser_radius_px"
        private const val KEY_LINE_STYLE = "line_style"
        private const val KEY_LAST_NOTEBOOK_ID = "last_notebook_id"
        private const val KEY_STYLUS_MIN = "stylus_min"
        private const val KEY_STYLUS_MID = "stylus_mid"
        private const val KEY_STYLUS_MAX = "stylus_max"
        private const val KEY_COLOR_PREFIX = "col_"
        private const val KEY_SCALE_PREFIX = "scale_"

        private const val DEFAULT_ERASER_RADIUS_PX = 18f
        private const val MIN_ERASER_RADIUS_PX = 6f
        private const val MAX_ERASER_RADIUS_PX = 64f
        private const val MIN_BRUSH_SCALE = 0.35f
        private const val MAX_BRUSH_SCALE = 5.0f
    }
}
