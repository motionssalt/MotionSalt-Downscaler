package com.motionsalt.core

import org.json.JSONArray
import org.json.JSONObject

fun JSONObject.s(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
fun JSONObject.d(key: String): Double? = if (isNull(key)) null else optDouble(key).takeUnless { it.isNaN() }
fun JSONObject.i(key: String): Int? = d(key)?.toInt()
fun JSONObject.l(key: String): Long? = d(key)?.toLong()
fun JSONObject.o(key: String): JSONObject? = if (isNull(key)) null else optJSONObject(key)
fun JSONObject.a(key: String): List<JSONObject> = if (isNull(key)) emptyList() else optJSONArray(key).objects()
fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

data class Gpu(val name: String, val memTotalMb: Int, val memUsedMb: Int, val util: Int, val tempC: Int?) {
    companion object {
        fun parse(r: JSONObject?): Gpu? {
            if (r == null || r.optBoolean("available", true).not()) return null
            val name = r.s("name") ?: return null
            return Gpu(name, r.i("mem_total_mb") ?: 0, r.i("mem_used_mb") ?: 0, r.i("util") ?: 0, r.i("temp_c"))
        }
    }
}

data class Health(
    val sessionId: String,
    val runtimeId: String,
    val gpu: Gpu?,
    val setupState: String,
    val setupPercent: Int,
    val setupStep: String?,
    val activeJob: String?,
    val queueLength: Int,
    val diskFreeGb: Double?,
    val watchdog: String,
    val lastSeq: Long,
    val activityRev: Long,
) {
    companion object {
        fun parse(r: JSONObject): Health {
            val setup = r.o("setup")
            return Health(
                r.s("session_id").orEmpty(),
                r.s("runtime_id").orEmpty(),
                Gpu.parse(r.o("gpu")),
                setup?.s("state") ?: "idle",
                setup?.i("percent") ?: 0,
                setup?.s("current_step"),
                r.s("active_job"),
                r.i("queue_length") ?: 0,
                r.d("disk_free_gb"),
                r.s("watchdog") ?: "idle",
                r.l("last_seq") ?: 0L,
                r.l("activity_rev") ?: 0L,
            )
        }
    }
}

data class SubStep(val id: String, val title: String, val state: String, val percent: Int, val message: String?, val tookS: Double?)

data class SetupStep(
    val id: String,
    val title: String,
    val state: String,
    val percent: Int,
    val message: String?,
    val bytes: Long?,
    val totalBytes: Long?,
    val speedBps: Double?,
    val tookS: Double?,
    val sub: List<SubStep>,
    val errorMessage: String?,
    val logExcerpt: List<String>,
)

data class SetupCapabilities(
    val gpu: Boolean = false,
    val gpuName: String? = null,
    val nvenc: Boolean = false,
    val ffmpegVersion: String? = null,
    val ffprobeVersion: String? = null,
    val libtorrentVersion: String? = null,
    val fasterWhisperVersion: String? = null,
) {
    companion object {
        fun parse(r: JSONObject?): SetupCapabilities {
            if (r == null) return SetupCapabilities()
            return SetupCapabilities(
                gpu = r.optBoolean("gpu", false),
                gpuName = r.s("gpu_name"),
                nvenc = r.optBoolean("nvenc", false),
                ffmpegVersion = r.s("ffmpeg_version"),
                ffprobeVersion = r.s("ffprobe_version"),
                libtorrentVersion = r.s("libtorrent_version"),
                fasterWhisperVersion = r.s("faster_whisper_version"),
            )
        }
    }
}

data class SetupStatus(
    val state: String,
    val percent: Int,
    val currentStep: String?,
    val steps: List<SetupStep>,
    val capabilities: SetupCapabilities = SetupCapabilities(),
) {
    val doneCount get() = steps.count { it.state == "done" || it.state == "skipped" }
    val running get() = steps.firstOrNull { it.state == "running" } ?: steps.firstOrNull { it.id == currentStep }
    val failed get() = steps.firstOrNull { it.state == "failed" }

    companion object {
        fun parse(r: JSONObject) = SetupStatus(
            r.s("state") ?: "idle",
            r.i("percent") ?: 0,
            r.s("current_step"),
            r.a("steps").map { st ->
                SetupStep(
                    st.s("id").orEmpty(),
                    st.s("title").orEmpty(),
                    st.s("state") ?: "pending",
                    st.i("percent") ?: 0,
                    st.s("message"),
                    st.l("bytes"),
                    st.l("total_bytes"),
                    st.d("speed_bps"),
                    st.d("took_s"),
                    st.a("sub").map {
                        SubStep(
                            it.s("id").orEmpty(),
                            it.s("title").orEmpty(),
                            it.s("state") ?: "pending",
                            it.i("percent") ?: 0,
                            it.s("message"),
                            it.d("took_s"),
                        )
                    },
                    st.o("error")?.s("message"),
                    st.o("error")?.optJSONArray("log_excerpt")?.let { arr ->
                        (0 until arr.length()).map { arr.optString(it) }
                    } ?: emptyList(),
                )
            },
            SetupCapabilities.parse(r.o("capabilities")),
        )
    }
}

data class JobStage(val id: String, val title: String, val state: String, val pct: Double, val tookS: Double?)

data class Job(
    val id: String,
    val state: String,
    val title: String,
    val currentFile: String? = null,
    val stageId: String? = null,
    val stageTitle: String? = null,
    val stageIndex: Int? = null,
    val stageTotal: Int? = null,
    val stages: List<JobStage> = emptyList(),
    val pct: Double? = null,
    val speedBps: Double? = null,
    val etaS: Double? = null,
    val elapsedS: Double? = null,
    val doneCount: Int = 0,
    val totalCount: Int = 0,
    val failedCount: Int = 0,
    val error: String? = null,
    val outputName: String? = null,
    val outputBytes: Long? = null,
    val createdAt: Double? = null,
    val finishedAt: Double? = null,
) {
    val active get() = state == "running" || state == "queued" || state == "paused" || state == "downloading"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("state", state)
        .put("title", title)
        .put("current_file", currentFile)
        .put("stage", JSONObject().put("id", stageId).put("title", stageTitle).put("index", stageIndex).put("total", stageTotal))
        .put("progress", JSONObject().put("pct", pct).put("speed_bps", speedBps).put("eta_s", etaS).put("elapsed_s", elapsedS))
        .put("counts", JSONObject().put("done", doneCount).put("total", totalCount).put("failed", failedCount))
        .put("error", error?.let { JSONObject().put("message", it) })
        .put("output", JSONObject().put("filename", outputName).put("size_bytes", outputBytes))
        .put("created_at", createdAt)
        .put("finished_at", finishedAt)

    companion object {
        fun parse(r: JSONObject): Job {
            val st = r.o("stage")
            val p = r.o("progress")
            val cnt = r.o("counts")
            val out = r.o("output")
            return Job(
                id = r.s("id").orEmpty(),
                state = r.s("state") ?: "queued",
                title = r.s("title") ?: r.s("current_file") ?: "Downscale job",
                currentFile = r.s("current_file"),
                stageId = st?.s("id"),
                stageTitle = st?.s("title"),
                stageIndex = st?.i("index"),
                stageTotal = st?.i("total"),
                stages = r.a("stages").map {
                    JobStage(it.s("id").orEmpty(), it.s("title").orEmpty(), it.s("state") ?: "pending", it.d("pct") ?: 0.0, it.d("took_s"))
                },
                pct = p?.d("pct"),
                speedBps = p?.d("speed_bps"),
                etaS = p?.d("eta_s"),
                elapsedS = p?.d("elapsed_s"),
                doneCount = cnt?.i("done") ?: 0,
                totalCount = cnt?.i("total") ?: 0,
                failedCount = cnt?.i("failed") ?: 0,
                error = r.o("error")?.s("message") ?: r.s("error"),
                outputName = out?.s("filename"),
                outputBytes = out?.l("size_bytes"),
                createdAt = r.d("created_at"),
                finishedAt = r.d("finished_at"),
            )
        }
    }
}
