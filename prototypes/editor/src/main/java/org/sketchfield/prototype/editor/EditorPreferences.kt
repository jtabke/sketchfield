package org.sketchfield.prototype.editor

import android.content.Context
import android.content.SharedPreferences
import org.sketchfield.core.canvas.CanvasScale
import org.sketchfield.core.canvas.PaperTone
import org.sketchfield.core.ink.DashPattern
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.PressureCurve
import org.sketchfield.core.ink.ShapeKind

/** Typed SharedPreferences wrapper for editor tool presets, quick colors, and canvas toggles. */
internal class EditorPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    data class BrushPreset(val size: PenSize, val color: InkColor, val widthMultiplier: Float, val smoothing: Float = 0f)

    data class FavoriteBrush(
        val style: InkStyle,
        val size: PenSize,
        val color: InkColor,
        val widthMultiplier: Float,
        val smoothing: Float,
        val pressureCurve: PressureCurve,
    )

    var penStyle: InkStyle
        get() {
            val wire = prefs.getInt(PEN_STYLE, InkStyle.PEN.wire)
            return InkStyle.entries.firstOrNull { it.wire == wire } ?: InkStyle.PEN
        }
        set(value) { prefs.edit().putInt(PEN_STYLE, value.wire).apply() }

    var zoomRelativeSize: Boolean
        get() = prefs.getBoolean(ZOOM_RELATIVE_SIZE, false)
        set(value) { prefs.edit().putBoolean(ZOOM_RELATIVE_SIZE, value).apply() }

    var rotationLocked: Boolean
        get() = prefs.getBoolean(ROTATION_LOCKED, false)
        set(value) { prefs.edit().putBoolean(ROTATION_LOCKED, value).apply() }

    var angleSnap: Boolean
        get() = prefs.getBoolean(ANGLE_SNAP, true)
        set(value) { prefs.edit().putBoolean(ANGLE_SNAP, value).apply() }

    var gridSnap: Boolean
        get() = prefs.getBoolean(GRID_SNAP, false)
        set(value) { prefs.edit().putBoolean(GRID_SNAP, value).apply() }

    var railOnRight: Boolean
        get() = prefs.getBoolean(RAIL_ON_RIGHT, false)
        set(value) { prefs.edit().putBoolean(RAIL_ON_RIGHT, value).apply() }

    var stylusButtonAction: EditorPage.StylusButtonAction
        get() = EditorPage.StylusButtonAction.fromWire(
            prefs.getInt(STYLUS_BUTTON, EditorPage.StylusButtonAction.ERASER.wire),
        )
        set(value) { prefs.edit().putInt(STYLUS_BUTTON, value.wire).apply() }

    var textFontSize: Float
        get() = prefs.getFloat(TEXT_FONT_SIZE, 20f)
        set(value) { prefs.edit().putFloat(TEXT_FONT_SIZE, value).apply() }

    var pressureCurve: PressureCurve
        get() = PressureCurve.decode(prefs.getInt(PRESSURE_CURVE, PressureCurve.LINEAR.wire))
        set(value) { prefs.edit().putInt(PRESSURE_CURVE, value.wire).apply() }

    var shapeKind: ShapeKind
        get() = ShapeKind.decode(prefs.getInt(SHAPE_KIND, ShapeKind.LINE.wire))
        set(value) { prefs.edit().putInt(SHAPE_KIND, value.wire).apply() }

    var shapeFilled: Boolean
        get() = prefs.getBoolean(SHAPE_FILLED, false)
        set(value) { prefs.edit().putBoolean(SHAPE_FILLED, value).apply() }

    var dashPattern: DashPattern
        get() = DashPattern.decode(prefs.getInt(DASH_PATTERN, DashPattern.SOLID.wire))
        set(value) { prefs.edit().putInt(DASH_PATTERN, value.wire).apply() }

    var canvasScale: CanvasScale
        get() = CanvasScale.decode(prefs.getInt(CANVAS_SCALE, CanvasScale.PIXELS.wire))
        set(value) { prefs.edit().putInt(CANVAS_SCALE, value.wire).apply() }

    var paperTone: PaperTone
        get() = PaperTone.decode(prefs.getInt(PAPER_TONE, PaperTone.WHITE.wire))
        set(value) { prefs.edit().putInt(PAPER_TONE, value.wire).apply() }

    var calligraphyNib: Boolean
        get() = prefs.getBoolean(CALLIGRAPHY_NIB, false)
        set(value) { prefs.edit().putBoolean(CALLIGRAPHY_NIB, value).apply() }

    var eraserRadiusDp: Float
        get() = prefs.getFloat(ERASER_RADIUS_DP, 10f).coerceIn(6f, 40f)
        set(value) { prefs.edit().putFloat(ERASER_RADIUS_DP, value.coerceIn(6f, 40f)).apply() }

    fun defaultPreset(style: InkStyle): Pair<PenSize, InkColor> = when (style) {
        InkStyle.PENCIL -> PenSize.MEDIUM to InkColor.GRAY
        InkStyle.FINELINER -> PenSize.MEDIUM to InkColor.BLACK
        InkStyle.PEN -> PenSize.MEDIUM to InkColor.BLACK
        InkStyle.HIGHLIGHTER -> PenSize.MEDIUM to InkColor.LIGHT_GRAY
        InkStyle.BRUSH -> PenSize.MEDIUM to InkColor.BLACK
    }

    fun defaultWidthMultiplier(style: InkStyle): Float = when (style) {
        InkStyle.PENCIL -> 1.3f      // ~2.6–5.7 px sketching graphite
        InkStyle.FINELINER -> 0.9f   // ~2.3 px crisp technical Micron
        InkStyle.PEN -> 1.2f         // ~2.4–7.2 px dynamic contour pen
        InkStyle.HIGHLIGHTER -> 1.3f // ~18.2 px Copic chisel marker
        InkStyle.BRUSH -> 1.2f       // ~2.2–15.6 px bold fill / highlights
    }

    fun loadBrushPreset(style: InkStyle): BrushPreset {
        val (defSize, defColor) = defaultPreset(style)
        val sizeKey = "${PEN_SIZE}_${style.wire}"
        val colorKey = "${INK_COLOR}_${style.wire}"
        val multKey = "${PEN_WIDTH_MULT}_${style.wire}"
        val smoothKey = "${SMOOTHING}_${style.wire}"
        val sizeWire = if (prefs.contains(sizeKey)) prefs.getInt(sizeKey, defSize.wire)
        else if (style == InkStyle.PEN) prefs.getInt(PEN_SIZE, defSize.wire) else defSize.wire
        val colorWire = if (prefs.contains(colorKey)) prefs.getInt(colorKey, defColor.wire)
        else if (style == InkStyle.PEN) prefs.getInt(INK_COLOR, defColor.wire) else defColor.wire
        val size = PenSize.entries.firstOrNull { it.wire == sizeWire } ?: defSize
        val color = InkColor.entries.firstOrNull { it.wire == colorWire } ?: defColor
        val mult = prefs.getFloat(multKey, defaultWidthMultiplier(style)).coerceIn(0.4f, 3.0f)
        val smoothing = prefs.getFloat(smoothKey, 0f).coerceIn(0f, 1f)
        return BrushPreset(size, color, mult, smoothing)
    }

    fun saveBrushPreset(style: InkStyle, size: PenSize, color: InkColor, widthMult: Float, smoothing: Float = 0f) {
        prefs.edit()
            .putInt(PEN_SIZE, size.wire)
            .putInt(INK_COLOR, color.wire)
            .putInt("${PEN_SIZE}_${style.wire}", size.wire)
            .putInt("${INK_COLOR}_${style.wire}", color.wire)
            .putFloat("${PEN_WIDTH_MULT}_${style.wire}", widthMult)
            .putFloat("${SMOOTHING}_${style.wire}", smoothing.coerceIn(0f, 1f))
            .apply()
    }

    fun loadQuickColors(defaults: List<InkColor>): MutableList<InkColor> =
        defaults.mapIndexed { i, fallback ->
            val savedWire = prefs.getInt("${QUICK_COLOR_PREFIX}$i", fallback.wire)
            InkColor.entries.firstOrNull { it.wire == savedWire } ?: fallback
        }.toMutableList()

    fun saveQuickColor(slotIndex: Int, color: InkColor) {
        prefs.edit().putInt("${QUICK_COLOR_PREFIX}$slotIndex", color.wire).apply()
    }

    fun loadFavoriteBrush(slotIndex: Int): FavoriteBrush {
        val fallback = when (slotIndex) {
            0 -> FavoriteBrush(InkStyle.PENCIL, PenSize.THIN, InkColor.GRAY, 1.3f, 0.1f, PressureCurve.SOFT)
            1 -> FavoriteBrush(InkStyle.FINELINER, PenSize.MEDIUM, InkColor.BLACK, 0.9f, 0f, PressureCurve.LINEAR)
            else -> FavoriteBrush(InkStyle.HIGHLIGHTER, PenSize.MEDIUM, InkColor.LIGHT_GRAY, 1.3f, 0f, PressureCurve.LINEAR)
        }
        val prefix = "${FAV_BRUSH_PREFIX}${slotIndex}_"
        if (!prefs.contains("${prefix}style")) return fallback
        val style = InkStyle.entries.firstOrNull { it.wire == prefs.getInt("${prefix}style", fallback.style.wire) } ?: fallback.style
        val size = PenSize.entries.firstOrNull { it.wire == prefs.getInt("${prefix}size", fallback.size.wire) } ?: fallback.size
        val color = InkColor.entries.firstOrNull { it.wire == prefs.getInt("${prefix}color", fallback.color.wire) } ?: fallback.color
        val mult = prefs.getFloat("${prefix}mult", fallback.widthMultiplier).coerceIn(0.4f, 3.0f)
        val smooth = prefs.getFloat("${prefix}smooth", fallback.smoothing).coerceIn(0f, 1f)
        val curve = PressureCurve.decode(prefs.getInt("${prefix}curve", fallback.pressureCurve.wire))
        return FavoriteBrush(style, size, color, mult, smooth, curve)
    }

    fun saveFavoriteBrush(slotIndex: Int, fav: FavoriteBrush) {
        val prefix = "${FAV_BRUSH_PREFIX}${slotIndex}_"
        prefs.edit()
            .putInt("${prefix}style", fav.style.wire)
            .putInt("${prefix}size", fav.size.wire)
            .putInt("${prefix}color", fav.color.wire)
            .putFloat("${prefix}mult", fav.widthMultiplier.coerceIn(0.4f, 3.0f))
            .putFloat("${prefix}smooth", fav.smoothing.coerceIn(0f, 1f))
            .putInt("${prefix}curve", fav.pressureCurve.wire)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "editor-tools"
        private const val PEN_SIZE = "penSize"
        private const val PEN_STYLE = "penStyle"
        private const val PEN_WIDTH_MULT = "penWidthMult"
        private const val INK_COLOR = "inkColor"
        private const val QUICK_COLOR_PREFIX = "quickColor_"
        private const val FAV_BRUSH_PREFIX = "favBrush_"
        private const val ZOOM_RELATIVE_SIZE = "zoomRelativeSize"
        private const val RAIL_ON_RIGHT = "railOnRight"
        private const val ROTATION_LOCKED = "rotationLocked"
        private const val ANGLE_SNAP = "angleSnap"
        private const val GRID_SNAP = "gridSnap"
        private const val STYLUS_BUTTON = "stylusButton"
        private const val TEXT_FONT_SIZE = "textFontSize"
        private const val PRESSURE_CURVE = "pressureCurve"
        private const val SMOOTHING = "smoothing"
        private const val SHAPE_KIND = "shapeKind"
        private const val SHAPE_FILLED = "shapeFilled"
        private const val DASH_PATTERN = "dashPattern"
        private const val CANVAS_SCALE = "canvasScale"
        private const val PAPER_TONE = "paperTone"
        private const val CALLIGRAPHY_NIB = "calligraphyNib"
        private const val ERASER_RADIUS_DP = "eraserRadiusDp"
    }
}
