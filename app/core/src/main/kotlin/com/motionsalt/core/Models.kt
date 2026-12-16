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
    val ready: Boolean = false,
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
                setup?.optBoolean("ready", false) ?: false,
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
    val gpuMemTotalMb: Int? = null,
    val gpuMemFreeMb: Int? = null,
    val nvenc: Boolean = false,
    val nvencReason: String? = null,
    val cuda: Boolean = false,
    val gpuHint: String? = null,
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
                gpuMemTotalMb = r.i("gpu_mem_total_mb"),
                gpuMemFreeMb = r.i("gpu_mem_free_mb"),
                nvenc = r.optBoolean("nvenc", false),
                nvencReason = r.s("nvenc_reason"),
                cuda = r.optBoolean("cuda", false),
                gpuHint = r.s("gpu_hint"),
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
    val ready: Boolean = false,
    /** null when the backend predates dependency reporting. */
    val dependencyState: String? = null,
    val dependencies: List<Dependency> = emptyList(),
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
            r.optBoolean("ready", false),
            r.o("dependencies")?.s("state"),
            Dependency.parseAll(r.o("dependencies")),
        )
    }
}

data class JobStage(val id: String, val title: String, val state: String, val pct: Double, val tookS: Double?)


object AiSubtitleOptions {
    val modes = listOf(
        "off" to "OFF",
        "missing_only" to "Missing subtitles",
        "all" to "All selected",
    )
    val models = listOf(
        "tiny" to "Tiny",
        "base" to "Base",
        "small" to "Small",
        "medium" to "Medium",
        "large-v3" to "Large-v3",
    )
    val languages = listOf(
        "auto" to "Auto-detect",
        "en" to "English",
        "ja" to "Japanese",
        "ko" to "Korean",
        "zh" to "Chinese",
        "fr" to "French",
        "es" to "Spanish",
        "de" to "German",
        "pt" to "Portuguese",
        "it" to "Italian",
        "ru" to "Russian",
        "ar" to "Arabic",
        "hi" to "Hindi",
        "id" to "Indonesian",
        "th" to "Thai",
        "vi" to "Vietnamese",
        "tr" to "Turkish",
        "pl" to "Polish",
        "nl" to "Dutch",
        "uk" to "Ukrainian",
    )
    val outputMethods = listOf(
        "external_srt" to "External SRT",
        "embed_mkv" to "Embed into MKV",
    )
}

data class AiSubtitleRequest(
    val mode: String = "off",
    val model: String = "medium",
    val language: String = "auto",
    val outputMode: String = "external_srt",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("mode", mode)
        .put("model", model)
        .put("language", language)
        .put("output_mode", outputMode)
}

data class JobConfigRequest(
    val batchId: String,
    val downscaleEnabled: Boolean = true,
    val targetHeight: String = "720p",
    val preset: String = "medium",
    val crf: Int = 23,
    val useNvenc: Boolean = false,
    val outputFormat: String = "mkv",
    val aiSubtitles: AiSubtitleRequest = AiSubtitleRequest(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("batch_id", batchId)
        .put("downscale_enabled", downscaleEnabled)
        .put("target_height", targetHeight)
        .put("preset", preset)
        .put("crf", crf)
        .put("use_nvenc", useNvenc)
        .put("output_format", outputFormat)
        .put("ai_subtitles", aiSubtitles.toJson())
}

data class JobVerification(
    val verified: Boolean = false,
    val sourceResolution: String = "",
    val outputResolution: String = "",
    val sourceSizeBytes: Long = 0L,
    val outputSizeBytes: Long = 0L,
    val audioPreserved: Boolean = false,
    val subtitlesPreserved: Boolean = false,
    val chaptersPreserved: Boolean = false,
    val attachmentsPreserved: Boolean = false,
    val differences: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("verified", verified)
        .put("source_resolution", sourceResolution)
        .put("output_resolution", outputResolution)
        .put("source_size_bytes", sourceSizeBytes)
        .put("output_size_bytes", outputSizeBytes)
        .put("audio_preserved", audioPreserved)
        .put("subtitles_preserved", subtitlesPreserved)
        .put("chapters_preserved", chaptersPreserved)
        .put("attachments_preserved", attachmentsPreserved)
        .put("differences", JSONArray(differences))

    companion object {
        fun parse(r: JSONObject?): JobVerification? {
            if (r == null) return null
            val arr = r.optJSONArray("differences")
            val diffs = if (arr == null) emptyList() else (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }
            return JobVerification(
                verified = r.optBoolean("verified", false),
                sourceResolution = r.s("source_resolution").orEmpty(),
                outputResolution = r.s("output_resolution").orEmpty(),
                sourceSizeBytes = r.l("source_size_bytes") ?: 0L,
                outputSizeBytes = r.l("output_size_bytes") ?: 0L,
                audioPreserved = r.optBoolean("audio_preserved", false),
                subtitlesPreserved = r.optBoolean("subtitles_preserved", false),
                chaptersPreserved = r.optBoolean("chapters_preserved", false),
                attachmentsPreserved = r.optBoolean("attachments_preserved", false),
                differences = diffs,
            )
        }
    }
}

data class JobAiSubtitleResult(
    val skipped: Boolean = false,
    val reason: String? = null,
    val filename: String? = null,
    val language: String? = null,
    val languageName: String? = null,
    val cues: Int = 0,
    val model: String? = null,
    val device: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("skipped", skipped)
        .put("reason", reason)
        .put("filename", filename)
        .put("language", language)
        .put("language_name", languageName)
        .put("cues", cues)
        .put("model", model)
        .put("device", device)

    companion object {
        fun parse(r: JSONObject?): JobAiSubtitleResult? {
            if (r == null) return null
            return JobAiSubtitleResult(
                skipped = r.optBoolean("skipped", false),
                reason = r.s("reason"),
                filename = r.s("filename"),
                language = r.s("language"),
                languageName = r.s("language_name"),
                cues = r.i("cues") ?: 0,
                model = r.s("model"),
                device = r.s("device"),
            )
        }
    }
}

data class JobFileResult(
    val status: String,
    val itemId: String? = null,
    val sourceFilename: String,
    val outputFilename: String? = null,
    val outputRelPath: String? = null,
    val downscaled: Boolean = false,
    val containerFallbackReason: String? = null,
    val verification: JobVerification? = null,
    val aiSubtitle: JobAiSubtitleResult? = null,
    val error: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("status", status)
        .put("item_id", itemId)
        .put("source_filename", sourceFilename)
        .put("output_filename", outputFilename)
        .put("output_rel_path", outputRelPath)
        .put("downscaled", downscaled)
        .put("container_fallback_reason", containerFallbackReason)
        .put("verification", verification?.toJson())
        .put("ai_subtitle", aiSubtitle?.toJson())
        .put("error", error)

    companion object {
        fun parse(r: JSONObject) = JobFileResult(
            status = r.s("status") ?: "ok",
            itemId = r.s("item_id"),
            sourceFilename = r.s("source_filename").orEmpty(),
            outputFilename = r.s("output_filename"),
            outputRelPath = r.s("output_rel_path"),
            downscaled = r.optBoolean("downscaled", false),
            containerFallbackReason = r.s("container_fallback_reason"),
            verification = JobVerification.parse(r.o("verification")),
            aiSubtitle = JobAiSubtitleResult.parse(r.o("ai_subtitle")),
            error = r.s("error"),
        )
    }
}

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
    val remainingCount: Int = 0,
    val sourceTotalBytes: Long = 0L,
    val outputTotalBytes: Long = 0L,
    val results: List<JobFileResult> = emptyList(),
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
        .put("counts", JSONObject().put("done", doneCount).put("total", totalCount).put("failed", failedCount).put("remaining", remainingCount))
        .put("summary", JSONObject().put("total_source_bytes", sourceTotalBytes).put("total_output_bytes", outputTotalBytes))
        .put("results", JSONArray().apply { results.forEach { put(it.toJson()) } })
        .put("error", error?.let { JSONObject().put("message", it) })
        .put("output", JSONObject().put("filename", outputName).put("size_bytes", outputBytes))
        .put("created_at", createdAt)
        .put("finished_at", finishedAt)

    companion object {
        fun parse(r: JSONObject): Job {
            val st = r.o("stage")
            val p = r.o("progress")
            val cnt = r.o("counts")
            val sum = r.o("summary")
            val out = r.o("output")
            val total = cnt?.i("total") ?: 0
            val done = cnt?.i("done") ?: 0
            val failed = cnt?.i("failed") ?: 0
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
                doneCount = done,
                totalCount = total,
                failedCount = failed,
                remainingCount = cnt?.i("remaining") ?: (total - done - failed).coerceAtLeast(0),
                sourceTotalBytes = sum?.l("total_source_bytes") ?: 0L,
                outputTotalBytes = sum?.l("total_output_bytes") ?: 0L,
                results = r.a("results").map { JobFileResult.parse(it) },
                error = r.o("error")?.s("message") ?: r.s("error"),
                outputName = out?.s("filename"),
                outputBytes = out?.l("size_bytes"),
                createdAt = r.d("created_at"),
                finishedAt = r.d("finished_at"),
            )
        }
    }
}
