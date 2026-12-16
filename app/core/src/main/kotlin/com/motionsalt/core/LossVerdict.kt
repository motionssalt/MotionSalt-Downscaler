package com.motionsalt.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class LossKind { HEALTHY_SILENT, OUT_OF_MEMORY, TUNNEL_STOPPED, RUNTIME_STOPPED, CELL_STOPPED, STOPPED_BY_USER, CRASHED, NO_SIGNAL }

data class LossVerdict(val kind: LossKind, val text: String, val lastSignalMs: Long?)

/**
 * What happened to the Colab session, from the vitals the phone kept (one per second) and, when it has
 * one, the black-box verdict from the rendezvous service. A single function so every case is tested.
 */
object LossVerdicts {
    const val RAM_NEAR = 0.90            // same line the Colab-side memory guard calls critical
    const val RAM_FREE_NEAR_MB = 1024L
    const val GPU_NEAR = 0.97
    const val LOOKBACK = 5               // seconds of vitals before the silence that count as "just before"
    const val TUNNEL_FLAP_WINDOW = 30    // a restart counter that rose within this many seconds before the end
    const val STUCK_HEARTBEAT_S = 90.0   // busy but no engine heartbeat for this long is not "healthy"

    const val T_HEALTHY = "Colab stopped responding while it looked healthy. Colab may have ended the session, or it became unresponsive."
    const val T_OOM = "Colab probably ran out of memory."
    const val T_TUNNEL = "The tunnel stopped. Re-run the cell in Colab."
    const val T_RUNTIME = "Colab stopped the runtime (idle or usage limit)."
    const val T_CELL = "The notebook cell was stopped."
    const val T_USER = "The session was stopped from the app."
    const val T_CRASH = "The program in Colab crashed."

    fun clock(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))

    private fun healthy(s: VitalsSample): Boolean =
        s.tunnelAlive && !nearLimit(listOf(s)) && !(s.busy && (s.hbAgeS ?: 0.0) > STUCK_HEARTBEAT_S)

    private fun nearLimit(tail: List<VitalsSample>): Boolean = tail.any {
        it.mem == "critical" || (it.ramTotalMb > 0 && (it.ramFrac >= RAM_NEAR || it.ramTotalMb - it.ramUsedMb < RAM_FREE_NEAR_MB)) ||
            (it.gpuFrac ?: 0.0) >= GPU_NEAR
    }

    /**
     * [samples] oldest first. [worker] is the rendezvous black-box verdict (null when there is none) and
     * [workerFinal] says that Colab itself sent last words. [fallbackSignalMs] is the last time anything at all
     * was heard from Colab when there are no vitals (an older notebook).
     */
    fun decide(
        samples: List<VitalsSample>, worker: Verdict? = null, workerFinal: Boolean = false,
        fallbackSignalMs: Long? = null, format: (Long) -> String = ::clock,
    ): LossVerdict {
        val last = samples.lastOrNull()
        val signal = last?.rxMs ?: fallbackSignalMs
        fun v(kind: LossKind, text: String) = LossVerdict(kind, text, signal)
        // Colab's own last words are certain, so they come first.
        when (worker) {
            Verdict.STOPPED_BY_USER -> return v(LossKind.STOPPED_BY_USER, T_USER)
            Verdict.CELL_STOPPED -> return v(LossKind.CELL_STOPPED, T_CELL)
            else -> Unit
        }
        val tail = samples.takeLast(LOOKBACK)
        if (worker == Verdict.OUT_OF_MEMORY || nearLimit(tail)) return v(LossKind.OUT_OF_MEMORY, T_OOM)
        if (worker == Verdict.CRASHED) return v(LossKind.CRASHED, T_CRASH)
        val flapped = samples.takeLast(TUNNEL_FLAP_WINDOW).let { w -> w.size > 1 && w.last().restarts > w.first().restarts }
        if (worker == Verdict.TUNNEL_DOWN || (last != null && (!last.tunnelAlive || flapped))) return v(LossKind.TUNNEL_STOPPED, T_TUNNEL)
        if (workerFinal && worker == Verdict.RUNTIME_STOPPED) return v(LossKind.RUNTIME_STOPPED, T_RUNTIME)
        if (last != null && healthy(last)) return v(LossKind.HEALTHY_SILENT, T_HEALTHY)
        return v(LossKind.NO_SIGNAL, signal?.let { "No signal since ${format(it)}." } ?: "No signal from Colab.")
    }
}
