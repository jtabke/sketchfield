package org.sketchfield.prototype.editor

import org.sketchfield.core.document.Stroke
import org.sketchfield.core.document.StrokeBlueprint
import org.sketchfield.core.geometry.LassoSelection

/** Process-wide in-memory stroke clipboard supporting Copy/Paste within and across sketches. */
internal object SketchClipboard {
    data class Entry(
        val blueprints: List<StrokeBlueprint>,
        val centerX: Double,
        val centerY: Double,
    )

    @Volatile
    private var entry: Entry? = null

    val hasContent: Boolean get() = entry != null

    fun copy(strokes: List<Stroke>): Boolean {
        if (strokes.isEmpty()) return false
        val bounds = LassoSelection.boundsOf(strokes) ?: return false
        val cx = (bounds.left + bounds.right) * 0.5
        val cy = (bounds.top + bounds.bottom) * 0.5
        entry = Entry(strokes.map { it.toBlueprint() }, cx, cy)
        return true
    }

    fun get(): Entry? = entry

    fun clear() { entry = null }
}
