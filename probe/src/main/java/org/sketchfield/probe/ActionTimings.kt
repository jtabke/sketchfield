package org.sketchfield.probe

import java.io.PrintWriter

internal enum class ProbeAction(val label: String) {
    PEN_DOWN("pen_down"), PEN_MOVE("pen_move"), PEN_UP("pen_up"), NAV_UPDATE("nav_update")
}

/** UI-thread only. One row per accepted action; no clock reads, I/O or allocations in record/drawn. */
internal class ActionTimings(val session: String, capacity: Int = 4096) {
    private val actions = arrayOfNulls<ProbeAction>(capacity)
    private val events = LongArray(capacity)
    private val handled = LongArray(capacity)
    private val ready = LongArray(capacity)
    private val frames = IntArray(capacity) // 0: pending at stop; -1: canceled before draw
    private val starts = LongArray(capacity)
    private val ends = LongArray(capacity)
    private var pendingFrom = 0
    private var penFrom = 0
    var size = 0
        private set
    var dropped = 0
        private set
    var drawCount = 0
        private set
    private var canceledStrokes = 0

    fun record(action: ProbeAction, eventMs: Long, handlerMs: Long, readyMs: Long) {
        if (action == ProbeAction.PEN_DOWN) penFrom = size
        if (size == actions.size) {
            dropped++
            return
        }
        actions[size] = action
        events[size] = eventMs
        handled[size] = handlerMs
        ready[size] = readyMs
        size++
    }

    fun cancelLivePen() {
        canceledStrokes++
        // A previously drawn preview is still a valid draw sample. Don't erase timings for
        // a completed tap or a camera change awaiting the same frame.
        for (i in maxOf(penFrom, pendingFrom) until size) {
            if (actions[i] != ProbeAction.NAV_UPDATE) frames[i] = -1
        }
    }

    fun drawn(startMs: Long, endMs: Long) {
        drawCount++
        for (i in pendingFrom until size) {
            if (frames[i] != 0) continue
            frames[i] = drawCount
            starts[i] = startMs
            ends[i] = endMs
        }
        pendingFrom = size
    }

    /** Serialize only after detaching the recorder. No points, pressure, or drawing contents. */
    fun dump(out: PrintWriter) {
        out.println("SF_LATENCY_V1 BEGIN $session $size $dropped $drawCount $canceledStrokes")
        out.println("action,event_ms,handler_ms,ready_ms,frame,draw_start_ms,draw_end_ms")
        for (i in 0 until size) {
            out.println("${actions[i]!!.label},${events[i]},${handled[i]},${ready[i]}," +
                "${frames[i]},${starts[i]},${ends[i]}")
        }
        out.println("SF_LATENCY_V1 END $session")
    }
}
