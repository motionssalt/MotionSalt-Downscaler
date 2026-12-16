package com.motionsalt.core

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The text behind "Copy diagnostics": built from the phone's own vitals buffer, redacted, never holds the token or code. */
object DiagnosticsReport {
    private fun hms(ms: Long) = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))
    private fun mb(v: Long?) = v?.let { "${it}M" } ?: "-"

    private fun line(s: VitalsSample): String = buildString {
        append(hms(s.rxMs)).append(" up=").append(s.upS).append("s ").append(if (s.busy) "busy" else "idle")
        s.job?.let { append(' ').append(it.stage.ifBlank { "job" }).append(' ').append(it.pct.toInt()).append('%') }
        append(" ram=").append(s.ramUsedMb).append('/').append(s.ramTotalMb).append('M')
        if (s.gpuTotalMb != null) append(" gpu=").append(mb(s.gpuUsedMb)).append('/').append(mb(s.gpuTotalMb))
        s.diskGb?.let { append(" disk=").append(it).append('G') }
        s.load?.let { append(" load=").append(it) }
        s.mem?.let { append(" mem=").append(it) }
        append(" tunnel=").append(if (s.tunnelAlive) "ok" else "DOWN").append("/r").append(s.restarts)
        s.exitCode?.let { append(" exit=").append(it) }
        s.hbAgeS?.let { append(" hb=").append(it).append('s') }
        s.lagMs?.let { append(" lag=").append(it).append("ms") }
    }

    fun build(
        appVersion: String, platform: String, verdict: LossVerdict?, samples: List<VitalsSample>, nowMs: Long,
        workerDiag: JSONObject? = null, secrets: Collection<String> = emptyList(),
    ): String {
        val out = StringBuilder("MotionSalt Downscaler diagnostics\n")
        out.append("App $appVersion ($platform)\n")
        out.append("Created ").append(hms(nowMs)).append('\n')
        out.append("Verdict: ").append(verdict?.text ?: "unknown").append('\n')
        val last = samples.lastOrNull()
        if (last != null) {
            out.append("Last vitals: ").append(hms(last.rxMs)).append(" (").append(((nowMs - last.rxMs) / 1000).coerceAtLeast(0)).append(" s before this report)\n")
            out.append("Buffer: ${samples.size} one-second samples, ${(last.rxMs - samples.first().rxMs) / 1000} s span\n")
        } else out.append("No one-second vitals were received (older notebook, or the session ended before any arrived).\n")
        if (samples.isNotEmpty()) {
            out.append("\nLast 30 seconds, one line per second\n")
            samples.takeLast(30).forEach { out.append(line(it)).append('\n') }
            val earlier = samples.dropLast(30)
            if (earlier.isNotEmpty()) {
                out.append("\nEarlier, one line per 15 seconds\n")
                earlier.filterIndexed { i, _ -> (earlier.size - 1 - i) % 15 == 0 }.forEach { out.append(line(it)).append('\n') }
            }
            samples.lastOrNull { it.exc != null }?.let { out.append("\nLast error: ").append(it.exc).append('\n') }
            val logs = samples.flatMap { it.log }.distinct().takeLast(12)
            if (logs.isNotEmpty()) { out.append("\nLast log lines\n"); logs.forEach { out.append(it).append('\n') } }
        }
        workerDiag?.let { out.append("\nBlack box from the rendezvous service (redacted)\n").append(it.toString(2)).append('\n') }
        return Redaction.apply(out.toString(), secrets).trimEnd() + "\n"
    }

}
