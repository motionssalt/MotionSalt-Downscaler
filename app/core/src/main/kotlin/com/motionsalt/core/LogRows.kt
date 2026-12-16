package com.motionsalt.core

/** What the log list actually draws: stage headers, lines, and collapsed heartbeat runs. */
sealed interface LogRow {
    val key: String
    data class Header(val stage: String, val seq: Long) : LogRow { override val key get() = "h$seq" }
    data class Line(val e: LogEvent) : LogRow { override val key get() = "l${e.seq}" }
    data class Beats(val count: Int, val firstSeq: Long, val lastTs: Double) : LogRow { override val key get() = "b$firstSeq" }
}

object LogRows {
    /** [events] must be ordered by seq. A header appears whenever the stage changes; consecutive heartbeats become one row. */
    fun build(events: List<LogEvent>): List<LogRow> {
        val out = ArrayList<LogRow>(events.size + 16)
        var stage: String? = null
        var beats = 0; var beatFirst = 0L; var beatTs = 0.0
        fun flush() { if (beats > 0) { out += LogRow.Beats(beats, beatFirst, beatTs); beats = 0 } }
        for (e in events) {
            if (e.kind == "heartbeat") { if (beats == 0) beatFirst = e.seq; beats++; beatTs = e.ts; continue }
            flush()
            if (e.stage.isNotBlank() && e.stage != stage) { out += LogRow.Header(e.stage, e.seq); stage = e.stage }
            out += LogRow.Line(e)
        }
        flush()
        return out
    }
}
