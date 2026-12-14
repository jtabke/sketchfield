package org.sketchfield.core.canvas

/** Called only with fresh finger streams. Times are monotonic milliseconds. */
class ThreeFingerDoubleTap(private val slop: Float, private val doubleSlop: Float, private val gap: Int) {
    private var start = -1L
    private var firstUp = -1L
    private var firstX = 0f
    private var firstY = 0f
    private var x = 0f
    private var y = 0f
    private var joined = 0
    private var left = 0
    val pending get() = start >= 0

    fun begin(time: Long, x: Float, y: Float) {
        if (firstUp >= 0 && (time - firstUp !in 40L..gap.toLong() ||
                !near(x, y, firstX, firstY, doubleSlop))) firstUp = -1
        start = time
        this.x = x
        this.y = y
        joined = 1
        left = 0
    }

    fun join(time: Long) {
        if (!pending || left > 0 || joined >= 3 || time - start !in 0L..150L) cancel()
        else joined++
    }

    fun move(insideSlop: Boolean) {
        if (pending && !insideSlop) cancel()
    }

    fun leave(time: Long) {
        if (!pending || joined != 3 || left >= 2 || time - start !in 0L..260L) cancel()
        else left++
    }

    fun end(time: Long): Boolean {
        if (!pending || joined != 3 || left != 2 || time - start !in 0L..260L) {
            cancel()
            return false
        }
        val redo = firstUp >= 0
        firstUp = if (redo) -1 else time
        firstX = x
        firstY = y
        start = -1
        joined = 0
        left = 0
        return redo
    }

    fun cancel() {
        firstUp = -1
        start = -1
        joined = 0
        left = 0
    }

    fun inside(x: Float, y: Float, x0: Float, y0: Float) = near(x, y, x0, y0, slop)

    private fun near(x: Float, y: Float, x0: Float, y0: Float, limit: Float): Boolean {
        val dx = x - x0
        val dy = y - y0
        return dx * dx + dy * dy <= limit * limit
    }
}
