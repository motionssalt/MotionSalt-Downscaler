package com.motionsalt.core

import org.json.JSONArray
import org.json.JSONObject

sealed interface AlertTarget {
    data object Setup : AlertTarget
    data class Result(val jobId: String) : AlertTarget
    data class Log(val jobId: String?) : AlertTarget
    data object Ended : AlertTarget
    data object ColabHost : AlertTarget
    data object ConfirmStop : AlertTarget

    fun encode(): String = when (this) {
        Setup -> "setup"
        is Result -> "result:$jobId"
        is Log -> "log:${jobId.orEmpty()}"
        Ended -> "ended"
        ColabHost -> "colab_host"
        ConfirmStop -> "confirm_stop"
    }

    companion object {
        fun decode(raw: String?): AlertTarget? = when {
            raw == null -> null
            raw == "setup" -> Setup
            raw == "ended" -> Ended
            raw == "colab_host" -> ColabHost
            raw == "confirm_stop" -> ConfirmStop
            raw.startsWith("result:") -> Result(raw.removePrefix("result:"))
            raw.startsWith("log:") -> Log(raw.removePrefix("log:").ifEmpty { null })
            else -> null
        }
    }
}

enum class AlertKind { SetupDone, JobDone, JobFailed, SessionLost, SessionRecovered }

data class Alert(
    val id: String,
    val kind: AlertKind,
    val title: String,
    val body: String,
    val target: AlertTarget,
    val jobId: String? = null,
)

class NotifyLedger(initial: String? = null, private val limit: Int = 250, private val onChange: (String) -> Unit = {}) {
    private val notified = LinkedHashSet<String>()
    private val active = LinkedHashSet<String>()

    init {
        if (!initial.isNullOrBlank()) {
            runCatching {
                val o = JSONObject(initial)
                val n = o.optJSONArray("n")
                val a = o.optJSONArray("a")
                if (n != null) for (i in 0 until n.length()) notified.add(n.getString(i))
                if (a != null) for (i in 0 until a.length()) active.add(a.getString(i))
            }
        }
    }

    @Synchronized fun tryNotify(key: String): Boolean {
        if (!notified.add(key)) return false
        while (notified.size > limit) notified.remove(notified.first())
        changed()
        return true
    }

    @Synchronized fun markActive(key: String) {
        if (active.add(key)) {
            while (active.size > limit) active.remove(active.first())
            changed()
        }
    }

    @Synchronized fun wasActive(key: String) = key in active
    @Synchronized fun serialize(): String = JSONObject().put("n", JSONArray(notified.toList())).put("a", JSONArray(active.toList())).toString()
    private fun changed() = onChange(serialize())
}

data class AlertInput(
    val sessionId: String,
    val connected: Boolean,
    val ended: Boolean,
    val endedText: String?,
    val reachable: Boolean,
    val failures: Int,
    val setupState: String?,
    val jobs: List<Job>?,
    val nowMs: Long,
)

class AlertPlanner(private val ledger: NotifyLedger) {
    private var setupBefore: String? = null
    private val jobsBefore = HashMap<String, String>()
    private var lostSinceMs: Long? = null

    fun plan(i: AlertInput): List<Alert> {
        val out = ArrayList<Alert>()
        val sid = i.sessionId
        if (i.ended) {
            if (ledger.tryNotify("lost:$sid")) {
                out += Alert("lost:$sid", AlertKind.SessionLost, "Colab session ended", i.endedText ?: "The connection to Colab was lost.", AlertTarget.Ended)
            }
            return out
        }
        if (!i.connected) return out
        val setup = i.setupState
        if (setup == "running") ledger.markActive("setup:$sid")
        if (setup == "done" && (setupBefore == "running" || (setupBefore == null && ledger.wasActive("setup:$sid"))) && ledger.tryNotify("setup:$sid")) {
            out += Alert("setup:$sid", AlertKind.SetupDone, "Setup complete", "FFmpeg and tools are ready.", AlertTarget.Setup)
        }
        if (setup != null) setupBefore = setup
        i.jobs?.forEach { job ->
            val key = "job:${job.id}"
            if (job.active) ledger.markActive(key)
            val before = jobsBefore[job.id]
            val sawActive = (before != null && before in ACTIVE) || (before == null && ledger.wasActive(key))
            if (sawActive && job.state == "completed" && ledger.tryNotify("$key:completed")) {
                out += Alert("$key:completed", AlertKind.JobDone, "Downscale finished", (job.outputName ?: job.title) + " is ready to download.", AlertTarget.Result(job.id), job.id)
            }
            if (sawActive && job.state == "failed" && ledger.tryNotify("$key:failed")) {
                out += Alert("$key:failed", AlertKind.JobFailed, "Downscale failed", reason(job.error), AlertTarget.Log(job.id), job.id)
            }
            jobsBefore[job.id] = job.state
        }
        val lost = !i.reachable && i.failures >= 3
        if (lost && lostSinceMs == null) lostSinceMs = i.nowMs
        if (i.reachable && lostSinceMs != null) {
            val since = lostSinceMs!!
            lostSinceMs = null
            if (i.nowMs - since >= RECOVERED_AFTER_MS && ledger.tryNotify("recovered:$sid:${since / 1000}")) {
                out += Alert("recovered:$sid:${since / 1000}", AlertKind.SessionRecovered, "Session recovered", "Reconnected to Colab. Your job kept running.", AlertTarget.Log(null))
            }
        }
        return out
    }

    private fun reason(e: String?): String = (e ?: "The job stopped with an error.").replace('\n', ' ').trim().let { if (it.length <= 120) it else it.take(119) + "…" }

    companion object {
        private val ACTIVE = setOf("queued", "running", "paused", "downloading")
        const val RECOVERED_AFTER_MS = 20_000L
    }
}
