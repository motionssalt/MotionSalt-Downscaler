package com.motionsalt.core

import org.json.JSONObject

/**
 * Everything the user chooses BEFORE a download starts. One plan is stored on the phone and applied to every file of
 * the batch, so nothing has to wait for a download to finish before it can be configured.
 */
data class ProcessPlan(
    val downscaleEnabled: Boolean = true,
    val targetHeight: String = "720p",
    val preset: String = "medium",
    val crf: Int = 23,
    /** Use the GPU encoder whenever the backend proved it works; `normalized` turns it off otherwise. */
    val useNvenc: Boolean = true,
    val outputFormat: String = "mkv",
    val aiMode: String = "off",
    val aiModel: String = "medium",
    val aiLanguage: String = "auto",
    val aiOutputMode: String = "external_srt",
    /** Start processing each video as soon as it has downloaded instead of waiting for the whole batch. */
    val autoProcess: Boolean = true,
    /** Files downloaded at the same time (1..4). */
    val parallelDownloads: Int = 1,
) {
    /** The values the backend can accept. MP4 cannot carry embedded generated subtitles, so they stay external. */
    fun normalized(nvencAvailable: Boolean = true): ProcessPlan = copy(
        crf = crf.coerceIn(16, 32),
        parallelDownloads = parallelDownloads.coerceIn(1, 4),
        useNvenc = useNvenc && nvencAvailable,
        aiOutputMode = if (outputFormat == "mp4" || aiOutputMode !in setOf("external_srt", "embed_mkv")) "external_srt" else aiOutputMode,
        targetHeight = if (targetHeight in TARGETS) targetHeight else "720p",
        preset = if (preset in PRESETS) preset else "medium",
        outputFormat = if (outputFormat == "mp4") "mp4" else "mkv",
    )

    private fun ai() = AiSubtitleRequest(mode = aiMode, model = aiModel, language = aiLanguage, outputMode = normalized().aiOutputMode)

    /** For the manual flow after a batch has been inspected. */
    fun toJobConfig(batchId: String, nvencAvailable: Boolean = true): JobConfigRequest {
        val n = normalized(nvencAvailable)
        return JobConfigRequest(batchId, n.downscaleEnabled, n.targetHeight, n.preset, n.crf, n.useNvenc, n.outputFormat, n.ai())
    }

    /** For the pipeline: same fields as a job, without a batch id (the backend creates the job with the download). */
    fun toAutoProcessJson(nvencAvailable: Boolean = true): JSONObject =
        toJobConfig("auto", nvencAvailable).toJson().also { it.remove("batch_id") }

    fun toStoredJson(): String = JSONObject()
        .put("downscale", downscaleEnabled).put("height", targetHeight).put("preset", preset).put("crf", crf)
        .put("gpu_encode", useNvenc).put("format", outputFormat).put("ai_mode", aiMode).put("ai_model", aiModel)
        .put("ai_lang", aiLanguage).put("ai_out", aiOutputMode).put("auto", autoProcess).put("parallel", parallelDownloads)
        .toString()

    companion object {
        val TARGETS = listOf("144p", "240p", "360p", "480p", "540p", "720p", "1080p", "original")
        val PRESETS = listOf("ultrafast", "fast", "medium", "slow")

        /** A damaged or missing saved value never breaks the screen: it falls back to defaults field by field. */
        fun fromStoredJson(raw: String?): ProcessPlan {
            val d = ProcessPlan()
            val j = runCatching { JSONObject(raw ?: "") }.getOrNull() ?: return d
            return ProcessPlan(
                downscaleEnabled = j.optBoolean("downscale", d.downscaleEnabled),
                targetHeight = j.optString("height", d.targetHeight),
                preset = j.optString("preset", d.preset),
                crf = j.optInt("crf", d.crf),
                useNvenc = j.optBoolean("gpu_encode", d.useNvenc),
                outputFormat = j.optString("format", d.outputFormat),
                aiMode = j.optString("ai_mode", d.aiMode),
                aiModel = j.optString("ai_model", d.aiModel),
                aiLanguage = j.optString("ai_lang", d.aiLanguage),
                aiOutputMode = j.optString("ai_out", d.aiOutputMode),
                autoProcess = j.optBoolean("auto", d.autoProcess),
                parallelDownloads = j.optInt("parallel", d.parallelDownloads),
            ).normalized()
        }
    }
}

/** One row of the per-file download list (separate from the processing progress of the same file). */
data class FileTransfer(
    val key: String,
    val filename: String,
    val state: String,
    val pct: Double,
    val bytes: Long,
    val totalBytes: Long?,
    val speedBps: Double,
    val error: String? = null,
) {
    val finished: Boolean get() = state == "downloaded" || state == "failed"

    companion object {
        fun parse(r: JSONObject) = FileTransfer(
            key = r.optString("key"),
            filename = r.optString("filename", r.optString("key")),
            state = r.optString("state", "waiting"),
            pct = r.optDouble("pct", 0.0).takeUnless { it.isNaN() } ?: 0.0,
            bytes = r.optLong("bytes", 0L),
            totalBytes = if (r.isNull("total_bytes")) null else r.optLong("total_bytes", 0L),
            speedBps = r.optDouble("speed_bps", 0.0).takeUnless { it.isNaN() } ?: 0.0,
            error = r.s("error"),
        )
    }
}
