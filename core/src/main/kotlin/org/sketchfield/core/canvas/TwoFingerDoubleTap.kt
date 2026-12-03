package org.sketchfield.core.canvas

/** Called only with fresh finger streams. Times are monotonic milliseconds. */
class TwoFingerDoubleTap(private val slop: Float, private val doubleSlop: Float, private val gap: Int) {
    private var start = -1L
    private var firstUp = -1L
    private var firstX = 0f
    private var firstY = 0f
    private var x = 0f
    private var y = 0f
    private var pair = false
    private var released = false
    val pending get() = start >= 0

    fun begin(time: Long, x: Float, y: Float) {
        if (firstUp >= 0 && (time - firstUp !in 40L..gap.toLong() ||
                !near(x, y, firstX, firstY, doubleSlop))) firstUp = -1
        start = time
        this.x = x
        this.y = y
        pair = false
        released = false
    }

    fun join(time: Long) {
        if (!pending || pair || time - start !in 0L..120L) cancel()
        else pair = true
    }

    fun move(insideSlop: Boolean) {
        if (pending && !insideSlop) cancel()
    }

    fun leave(time: Long) {
        if (!pair || released || time - start !in 0L..220L) cancel()
        else released = true
    }

    fun end(time: Long): Boolean {
        if (!pending || !released || time - start !in 0L..220L) {
            cancel()
            return false
        }
        val undo = firstUp >= 0
        firstUp = if (undo) -1 else time
        firstX = x
        firstY = y
        start = -1
        return undo
    }

    fun cancel() {
        firstUp = -1
        start = -1
        pair = false
        released = false
    }

    fun inside(x: Float, y: Float, x0: Float, y0: Float) = near(x, y, x0, y0, slop)

    private fun near(x: Float, y: Float, x0: Float, y0: Float, limit: Float): Boolean {
        val dx = x - x0
        val dy = y - y0
        return dx * dx + dy * dy <= limit * limit
    }
}
