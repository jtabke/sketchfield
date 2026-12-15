package org.sketchfield.core.document

import org.sketchfield.core.ink.BasicPen
import org.sketchfield.core.ink.InkBounds
import org.sketchfield.core.ink.InkColor
import org.sketchfield.core.ink.InkStyle
import org.sketchfield.core.ink.PenSize
import org.sketchfield.core.ink.StrokeSample
import java.util.Collections

/** Stable identity within one document. Stores packed primitive arrays (~28 B/sample) to avoid GC churn. */
class Stroke private constructor(
    val id: Long,
    private val xs: DoubleArray,
    private val ys: DoubleArray,
    private val times: LongArray,
    private val pressures: FloatArray,
    val size: PenSize,
    val breaks: Set<Int>,
    val style: InkStyle,
    val color: InkColor,
    val layerId: Long,
    val widthScale: Float,
    val groupId: Long,
) {
    constructor(
        id: Long,
        input: List<StrokeSample>,
        size: PenSize = PenSize.MEDIUM,
        contourBreaks: Set<Int> = emptySet(),
        style: InkStyle = InkStyle.PEN,
        color: InkColor = InkColor.BLACK,
        layerId: Long = DocumentLayer.BASE_ID,
        widthScale: Float = 1f,
        groupId: Long = 0L,
    ) : this(
        id = id,
        xs = DoubleArray(input.size) { input[it].x },
        ys = DoubleArray(input.size) { input[it].y },
        times = LongArray(input.size) { input[it].timeMs },
        pressures = FloatArray(input.size) { input[it].pressure },
        size = size,
        breaks = if (contourBreaks.isEmpty()) emptySet()
            else Collections.unmodifiableSet(LinkedHashSet(contourBreaks.sorted())),
        style = style,
        color = color,
        layerId = layerId,
        widthScale = widthScale,
        groupId = groupId,
    )

    init {
        require(xs.isNotEmpty() && ys.size == xs.size && times.size == xs.size && pressures.size == xs.size)
        require(widthScale.isFinite() && widthScale > 0f) { "Stroke width scale must be positive and finite" }
        require(groupId >= 0L) { "Stroke groupId must be non-negative" }
        for (i in xs.indices) require(xs[i].isFinite() && ys[i].isFinite() && pressures[i].isFinite())
        require(breaks.all { it in 1 until xs.size })
    }

    val sampleCount: Int get() = xs.size
    fun x(index: Int): Double = xs[index]
    fun y(index: Int): Double = ys[index]
    fun timeMs(index: Int): Long = times[index]
    fun pressure(index: Int): Float = pressures[index]

    /** Zero-copy RandomAccess list view over the packed primitive arrays. */
    val samples: List<StrokeSample> = object : AbstractList<StrokeSample>(), RandomAccess {
        override val size: Int get() = xs.size
        override fun get(index: Int): StrokeSample = StrokeSample(xs[index], ys[index], times[index], pressures[index])
    }

    val inkBounds: InkBounds = BasicPen.bounds(xs, ys, size, style, widthScale)

    /** Portable detached copy for cross-sketch copy/paste. */
    fun toBlueprint(): StrokeBlueprint =
        StrokeBlueprint(ArrayList(samples), size, breaks, style, color, widthScale, groupId)

    companion object {
        const val MIN_WIDTH_SCALE = 1f / 64f
        const val MAX_WIDTH_SCALE = 16f

        /** Build directly from freshly owned primitive arrays without boxing StrokeSamples. */
        fun fromArrays(
            id: Long,
            xs: DoubleArray,
            ys: DoubleArray,
            times: LongArray,
            pressures: FloatArray,
            size: PenSize = PenSize.MEDIUM,
            contourBreaks: Set<Int> = emptySet(),
            style: InkStyle = InkStyle.PEN,
            color: InkColor = InkColor.BLACK,
            layerId: Long = DocumentLayer.BASE_ID,
            widthScale: Float = 1f,
            groupId: Long = 0L,
        ): Stroke = Stroke(
            id, xs, ys, times, pressures, size,
            if (contourBreaks.isEmpty()) emptySet() else Collections.unmodifiableSet(LinkedHashSet(contourBreaks.sorted())),
            style, color, layerId, widthScale, groupId,
        )
    }
}

/** Portable stroke definition for cross-document copy/paste. */
data class StrokeBlueprint(
    val samples: List<StrokeSample>,
    val size: PenSize = PenSize.MEDIUM,
    val breaks: Set<Int> = emptySet(),
    val style: InkStyle = InkStyle.PEN,
    val color: InkColor = InkColor.BLACK,
    val widthScale: Float = 1f,
    val groupId: Long = 0L,
) {
    init {
        require(samples.isNotEmpty()) { "Blueprint must have at least one sample" }
        require(widthScale.isFinite() && widthScale > 0f) { "Blueprint width scale must be positive and finite" }
        require(breaks.all { it in 1 until samples.size }) { "Invalid blueprint contour break" }
        require(groupId >= 0L) { "Blueprint groupId must be non-negative" }
    }
}

/** A stable painter-order key, not the current list index and not the stroke ID. */
data class PlacedStroke(val order: Long, val stroke: Stroke)

/** One completed revision. Undo and Redo describe the effect actually applied, not its history entry. */
class StrokeDelta internal constructor(
    val base: Long, val revision: Long, val nextId: Long,
    val inserts: Boolean, touched: List<PlacedStroke>, removed: List<PlacedStroke> = emptyList(),
    val layers: List<DocumentLayer>? = null,
    val images: ImageDelta? = null,
    val texts: TextDelta? = null,
) {
    val touched: List<PlacedStroke> = Collections.unmodifiableList(ArrayList(touched))
    val removed: List<PlacedStroke> = if (removed.isEmpty()) emptyList()
        else Collections.unmodifiableList(ArrayList(removed))
}

/** Image rows written and removed by one revision, including layer deletion and its undo. */
class ImageDelta internal constructor(upsert: List<DocumentImage>, delete: List<Long>) {
    val upsert: List<DocumentImage> = Collections.unmodifiableList(ArrayList(upsert))
    val delete: List<Long> = Collections.unmodifiableList(ArrayList(delete))
}

/** Text rows written and removed by one revision, including layer deletion and its undo. */
class TextDelta internal constructor(upsert: List<DocumentText>, delete: List<Long>) {
    val upsert: List<DocumentText> = Collections.unmodifiableList(ArrayList(upsert))
    val delete: List<Long> = Collections.unmodifiableList(ArrayList(delete))
}
