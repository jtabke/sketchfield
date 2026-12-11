package org.sketchfield.prototype.editor

import android.view.MotionEvent

/** Main-thread scratch storage shared by preview and document input for one synchronous dispatch. */
internal class StylusSampleBatch {
    private val coords = MotionEvent.PointerCoords()
    private var values = FloatArray(24)
    private var times = LongArray(8)
    var size = 0
        private set
    var pointerId = MotionEvent.INVALID_POINTER_ID
        private set

    fun clear() {
        size = 0
        pointerId = MotionEvent.INVALID_POINTER_ID
    }

    fun x(i: Int) = values[i * 3]
    fun y(i: Int) = values[i * 3 + 1]
    fun pressure(i: Int) = values[i * 3 + 2]
    fun time(i: Int) = times[i]

    fun capture(event: MotionEvent, inset: Float, width: Int, height: Int): Boolean =
        capture(event, 0, inset, inset, inset, inset, width, height)

    /**
     * Read each point once for [pointerIndex]. Test the whole batch before the first firmware
     * command, but keep even an out-of-bounds batch for canonical Android input, which has its
     * own clipping rules.
     */
    fun capture(
        event: MotionEvent, pointerIndex: Int,
        insetLeft: Float, insetTop: Float, insetRight: Float, insetBottom: Float,
        width: Int, height: Int,
    ): Boolean {
        pointerId = event.getPointerId(pointerIndex)
        size = event.historySize + 1
        if (times.size < size) {
            val capacity = maxOf(times.size * 2, size)
            values = FloatArray(capacity * 3)
            times = LongArray(capacity)
        }
        val upperX = width - insetRight
        val upperY = height - insetBottom
        var inside = true
        for (i in 0 until size) {
            if (i == size - 1) {
                event.getPointerCoords(pointerIndex, coords)
                times[i] = event.eventTime
            } else {
                event.getHistoricalPointerCoords(pointerIndex, i, coords)
                times[i] = event.getHistoricalEventTime(i)
            }
            val offset = i * 3
            values[offset] = coords.x
            values[offset + 1] = coords.y
            values[offset + 2] = coords.pressure
            if (!(coords.x >= insetLeft && coords.x < upperX && coords.y >= insetTop && coords.y < upperY &&
                    coords.pressure.isFinite())) inside = false
        }
        return inside
    }
}
