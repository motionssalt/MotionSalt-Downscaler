package com.motionsalt.core

import org.json.JSONObject

/** Why the session was lost. Same rules as backend/msu/verdict.py; both run tests/vectors/verdicts.json. */
enum class Verdict { ALIVE, TUNNEL_DOWN, OUT_OF_MEMORY, RUNTIME_STOPPED, CELL_STOPPED, STOPPED_BY_USER, CRASHED, NO_SIGNAL }

const val SILENT_AFTER_S = 720L
/** With no usable answer from the rendezvous service, keep trying this long before concluding anything. */
const val GIVE_UP_UNKNOWN_S = 480L

fun classify(diag: JSONObject?, silentS: Long): Verdict {
    if (diag == null || diag.length() == 0) return Verdict.NO_SIGNAL
    val reason = if (diag.isNull("reason")) null else diag.optString("reason")
    if (reason == "user_stopped") return Verdict.STOPPED_BY_USER
    if (reason == "sigint" || reason == "cell_interrupted") return Verdict.CELL_STOPPED
    if (reason == null && silentS < SILENT_AFTER_S) {
        val tunnel = diag.optJSONObject("tunnel")
        return if (tunnel != null && !tunnel.optBoolean("alive", true)) Verdict.TUNNEL_DOWN else Verdict.ALIVE
    }
    val ram = diag.optJSONArray("ram_mb")
    val used = ram?.optDouble(0, 0.0) ?: 0.0
    val total = ram?.optDouble(1, 0.0) ?: 0.0
    if (diag.optBoolean("oom") || diag.optString("mem_level") == "critical" || (total > 0 && used / total >= 0.9)) return Verdict.OUT_OF_MEMORY
    if (reason == "crash") return Verdict.CRASHED
    if (reason == "sigterm" || reason == "atexit" || !diag.optBoolean("busy")) return Verdict.RUNTIME_STOPPED
    return Verdict.NO_SIGNAL
}

/** What the rendezvous service said; null means unreachable, refused or unknown session. */
data class RvAnswer(val url: String, val silentS: Long, val diag: JSONObject?)

sealed interface Step {
    data class Switch(val url: String) : Step
    data object Retry : Step
    data object End : Step
}

object ReconnectPolicy {
    /** [lostS]: seconds since the first missed request. Only called after several misses. */
    fun decide(current: String, answer: RvAnswer?, lostS: Long): Step {
        if (answer == null) return if (lostS >= GIVE_UP_UNKNOWN_S) Step.End else Step.Retry
        val final = answer.diag?.optBoolean("final") == true
        if (final) return Step.End
        if (answer.url != current) return Step.Switch(answer.url)
        return if (answer.silentS >= SILENT_AFTER_S && lostS >= 60) Step.End else Step.Retry
    }
}

/** Plain-language text for the ended screen. [lastSignal] is a clock time such as "23:02", when known. */
object VerdictText {
    fun message(v: Verdict, lastSignal: String?): String = when (v) {
        Verdict.OUT_OF_MEMORY -> "Colab ran out of memory."
        Verdict.RUNTIME_STOPPED -> "Colab stopped the runtime (idle or usage limit)."
        Verdict.CELL_STOPPED -> "The notebook cell was stopped."
        Verdict.STOPPED_BY_USER -> "The session was stopped from the app."
        Verdict.CRASHED -> "The program in Colab crashed."
        Verdict.TUNNEL_DOWN -> "The tunnel stopped but your job kept running."
        Verdict.ALIVE -> "Colab is still running, but this phone cannot reach it."
        Verdict.NO_SIGNAL -> if (lastSignal != null) "No signal since $lastSignal." else "No signal from Colab."
    }

    fun lastState(diag: JSONObject?): String? {
        val job = diag?.optJSONObject("job") ?: return null
        val stage = if (job.isNull("stage")) "Working" else job.optString("stage")
        return "Last known: $stage, ${job.optDouble("pct", 0.0).toInt()}% done."
    }
}
