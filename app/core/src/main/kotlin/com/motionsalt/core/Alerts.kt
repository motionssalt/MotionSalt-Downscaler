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

enum class AlertKind { SetupDone, JobDone, JobFailed, JobCancelled, SessionLost, SessionRecovered, MetadataReady, MetadataFailed, FetchDone, FetchFailed, LowDisk }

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
    val torrents: List<TorrentItem> = emptyList(),
    val batches: List<InputBatch> = emptyList(),
    val diskFreeGb: Double? = null,
)

class AlertPlanner(private val ledger: NotifyLedger) {
    private var setupBefore: String? = null
    private val jobsBefore = HashMap<String, String>()
    private var lostSinceMs: Long? = null
    private val torrentsBefore = HashMap<String, String>()
    private val batchesBefore = HashMap<String, Boolean>()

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
            if (sawActive && job.state == "cancelled" && ledger.tryNotify("$key:cancelled")) {
                out += Alert("$key:cancelled", AlertKind.JobCancelled, "Job cancelled", job.title, AlertTarget.Log(job.id), job.id)
            }
            jobsBefore[job.id] = job.state
        }
        for (t in i.torrents) {
            val before = torrentsBefore.put(t.id, t.status)
            if (before != "resolving_metadata" || t.status == "resolving_metadata") continue
            if (t.error != null || t.status == "failed") {
                if (ledger.tryNotify("meta:${t.id}:failed")) {
                    out += Alert("meta:${t.id}:failed", AlertKind.MetadataFailed, "Torrent metadata failed", reason(t.error), AlertTarget.Log(null))
                }
            } else if (t.status != "cancelled" && ledger.tryNotify("meta:${t.id}:ok")) {
                out += Alert("meta:${t.id}:ok", AlertKind.MetadataReady, "Torrent files listed", "Choose what to download.", AlertTarget.Log(null))
            }
        }
        for (b in i.batches) {
            val before = batchesBefore.put(b.id, b.active)
            if (before != true || b.active || b.state == "cancelled") continue
            val failed = b.state == "failed"
            if (ledger.tryNotify("batch:${b.id}:${b.state}")) {
                out += if (failed) Alert("batch:${b.id}:failed", AlertKind.FetchFailed, "Download to Colab failed", "Open the app for the reason and retry.", AlertTarget.Log(null))
                else Alert("batch:${b.id}:done", AlertKind.FetchDone, "Videos ready on Colab", "Choose what to process.", AlertTarget.Log(null))
            }
        }
        val free = i.diskFreeGb
        if (free != null && free < LOW_DISK_GB && ledger.tryNotify("disk:$sid")) {
            out += Alert("disk:$sid", AlertKind.LowDisk, "Colab disk almost full", "Only %.1f GB free. Download or delete finished files.".format(free), AlertTarget.Log(null))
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
        const val LOW_DISK_GB = 1.0
    }
}
