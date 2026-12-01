package org.sketchfield.probe

internal data class Sample(val x: Double, val y: Double, val pressure: Float, val timeMs: Long)

/** Lab only: one temporary pen trace. No persistence, editing or sample decimation. */
internal class InkBuffer {
    class Live(val pointerId: Int, val points: MutableList<Sample>)

    private val finished = mutableListOf<List<Sample>>()
    val strokes: List<List<Sample>> get() = finished
    var live: Live? = null
        private set

    fun begin(pointerId: Int, first: Sample) {
        live = Live(pointerId, mutableListOf(first))
    }

    fun end(commit: Boolean) {
        val trace = live ?: return
        if (commit) finished.add(trace.points)
        live = null
    }
}
