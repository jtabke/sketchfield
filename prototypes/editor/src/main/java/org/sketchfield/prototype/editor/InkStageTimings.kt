package org.sketchfield.prototype.editor

/** UI-thread diagnostics only. Keeps durations, never input coordinates or pressure. */
internal class InkStageTimings {
    enum class Stage {
        INPUT_CURRENT_AGE, INPUT_OLDEST_AGE, PAGE_INPUT, FRAME_WAIT, HOLDER_LOCK, FRAME_DRAW,
        VECTOR_REPLAY, DRAFT_RASTER, RETAINED_BUILD, RETAINED_LIFT, HOLDER_POST,
    }

    private val windows = Array(Stage.entries.size) { Window() }

    fun record(stage: Stage, nanos: Long) { windows[stage.ordinal].add(nanos.coerceAtLeast(0)) }
    fun count(stage: Stage) = windows[stage.ordinal].count
    fun reset() { windows.forEach { it.count = 0 } }

    fun report(): String = buildString {
        appendLine("stage total window p50_us p95_us max_us")
        for (stage in Stage.entries) {
            val w = windows[stage.ordinal]
            if (w.count == 0L) continue
            val values = w.sorted()
            appendLine("${stage.name.lowercase()} ${w.count} ${values.size} " +
                "${values[(values.size - 1) / 2] / 1000} ${values[(values.size * 95 + 99) / 100 - 1] / 1000} ${values.last() / 1000}")
        }
    }

    private class Window {
        private val samples = LongArray(256)
        var count = 0L
        fun add(nanos: Long) { samples[(count % samples.size).toInt()] = nanos; count++ }
        fun sorted(): LongArray = samples.copyOf(minOf(count, samples.size.toLong()).toInt()).apply { sort() }
    }
}

/** On normal builds the null collector does not read the clock. */
internal inline fun <T> InkStageTimings?.measure(stage: InkStageTimings.Stage, action: () -> T): T {
    if (this == null) return action()
    val start = System.nanoTime()
    try { return action() } finally { record(stage, System.nanoTime() - start) }
}
