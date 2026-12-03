package org.sketchfield.prototype.editor

import android.view.MotionEvent

/** Main-thread scratch storage shared by preview and document input for one synchronous dispatch. */
internal class StylusSampleBatch {
    private val coords = MotionEvent.PointerCoords()
    private var values = FloatArray(24)
    private var times = LongArray(8)
    var size = 0
        private set

    fun clear() { size = 0 }

    fun x(i: Int) = values[i * 3]
    fun y(i: Int) = values[i * 3 + 1]
    fun pressure(i: Int) = values[i * 3 + 2]
    fun time(i: Int) = times[i]

    /**
     * Read each point once. Test the whole batch before the first firmware command, but keep
     * even an out-of-bounds batch for canonical Android input, which has its own clipping rules.
     */
    fun capture(event: MotionEvent, inset: Float, width: Int, height: Int): Boolean {
        size = event.historySize + 1
        if (times.size < size) {
            val capacity = maxOf(times.size * 2, size)
            values = FloatArray(capacity * 3)
            times = LongArray(capacity)
        }
        val upperX = width - inset
        val upperY = height - inset
        var inside = true
        for (i in 0 until size) {
            if (i == size - 1) {
                event.getPointerCoords(0, coords)
                times[i] = event.eventTime
            } else {
                event.getHistoricalPointerCoords(0, i, coords)
                times[i] = event.getHistoricalEventTime(i)
            }
            val offset = i * 3
            values[offset] = coords.x
            values[offset + 1] = coords.y
            values[offset + 2] = coords.pressure
            if (!(coords.x >= inset && coords.x < upperX && coords.y >= inset && coords.y < upperY &&
                    coords.pressure.isFinite())) inside = false
        }
        return inside
    }
}
