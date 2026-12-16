package com.motionsalt.core

import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

object ActionsDefaults {
    const val PROCESSOR_REPO = "MotionSalt-Downscaler"
    const val STORAGE_REPO = "motionsalt-download-runner"
    const val WORKFLOW_FILE = "msd-process.yml"
    const val STORE_SECRET_NAME = "MSD_STORE_TOKEN"
    const val MAX_TORRENT_BYTES = 5 * 1024 * 1024
    const val MAX_SOURCES = 32
    val TARGET_HEIGHTS = listOf<Int?>(null, 144, 240, 360, 480, 540, 720, 1080, 1440, 2160)
    val SUBTITLE_LANGUAGES = listOf(
        "auto" to "Auto-detect",
        "en" to "English",
        "ja" to "Japanese",
        "ko" to "Korean",
        "zh" to "Chinese",
        "es" to "Spanish",
        "fr" to "French",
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
}

enum class CompressionMode(val id: String, val label: String, val summary: String) {
    VisuallyLossless("visually_lossless", "Visually lossless", "CRF 20 · Sharp quality with smaller size (default)"),
    Balanced("balanced", "Balanced", "CRF 25 · Best size reduction"),
    Lossless("lossless", "True lossless", "Mathematically exact after any resize · May be larger"),
    ;
    companion object {
        fun fromId(raw: String?): CompressionMode = entries.firstOrNull { it.id == raw || it.name == raw } ?: VisuallyLossless
    }
}

enum class EncoderPreset(val id: String, val label: String) {
    Fast("fast", "Fast"),
    Medium("medium", "Medium"),
    Slow("slow", "Slow"),
    ;
    companion object {
        fun fromId(raw: String?): EncoderPreset = entries.firstOrNull { it.id == raw || it.name == raw } ?: Medium
    }
}

enum class AudioMode(val id: String, val label: String) {
    Copy("copy", "Keep original"),
    Aac("aac", "AAC 192k"),
    Opus("opus", "Opus 128k"),
    ;
    companion object {
        fun fromId(raw: String?): AudioMode = entries.firstOrNull { it.id == raw || it.name == raw } ?: Copy
    }
}

enum class SubtitleKeepMode(val id: String, val label: String) {
    All("all", "Keep existing tracks"),
    None("none", "Drop existing tracks"),
    ;
    companion object {
        fun fromId(raw: String?): SubtitleKeepMode = entries.firstOrNull { it.id == raw || it.name == raw } ?: All
    }
}

enum class OutputContainer(val id: String, val label: String) {
    Mkv("mkv", "MKV (recommended)"),
    Mp4("mp4", "MP4"),
    ;
    companion object {
        fun fromId(raw: String?): OutputContainer = entries.firstOrNull { it.id == raw || it.name == raw } ?: Mkv
    }
}

enum class AiSubtitleOutput(val id: String, val label: String) {
    Off("off", "Off"),
    Srt("srt", "External SRT"),
    Embed("embed", "Embed in MKV"),
    ;
    companion object {
        fun fromId(raw: String?): AiSubtitleOutput = entries.firstOrNull { it.id == raw || it.name == raw } ?: Off
    }
}

enum class AiSubtitleWhen(val id: String, val label: String) {
    MissingOnly("missing_only", "Missing subtitles only"),
    All("all", "All videos"),
    ;
    companion object {
        fun fromId(raw: String?): AiSubtitleWhen = entries.firstOrNull { it.id == raw || it.name == raw } ?: MissingOnly
    }
}

enum class AiSubtitleModel(val id: String, val label: String) {
    Tiny("tiny", "Tiny (fastest)"),
    Base("base", "Base"),
    Small("small", "Small (balanced)"),
    Medium("medium", "Medium (slower)"),
    LargeV3("large-v3", "Large v3 (slowest)"),
    ;
    companion object {
        fun fromId(raw: String?): AiSubtitleModel = entries.firstOrNull { it.id == raw || it.name == raw } ?: Small
    }
}

data class JobConfig(
    val mode: CompressionMode = CompressionMode.VisuallyLossless,
    val preset: EncoderPreset = EncoderPreset.Medium,
    val targetHeight: Int? = 720,
    val container: OutputContainer = OutputContainer.Mkv,
    val audioMode: AudioMode = AudioMode.Copy,
    val subtitleKeep: SubtitleKeepMode = SubtitleKeepMode.All,
    val aiSubtitles: AiSubtitleOutput = AiSubtitleOutput.Off,
    val aiWhen: AiSubtitleWhen = AiSubtitleWhen.MissingOnly,
    val aiModel: AiSubtitleModel = AiSubtitleModel.Small,
    val aiLanguage: String = "auto",
    val packageZip: Boolean = false,
) {
    fun normalized(): JobConfig {
        val effAi = if (container == OutputContainer.Mp4 && aiSubtitles == AiSubtitleOutput.Embed) {
            AiSubtitleOutput.Srt
        } else {
            aiSubtitles
        }
        val effHeight = targetHeight?.takeIf { it in 144..2160 && it % 2 == 0 }
        return copy(aiSubtitles = effAi, targetHeight = effHeight)
    }

    fun applyToManifest(manifest: JSONObject): JSONObject {
        val n = normalized()
        manifest.put("mode", n.mode.id)
        manifest.put("preset", n.preset.id)
        manifest.put("container", n.container.id)
        manifest.put("audio_mode", n.audioMode.id)
        manifest.put("subtitle_keep", n.subtitleKeep.id)
        n.targetHeight?.let { manifest.put("height", it) }
        if (n.aiSubtitles != AiSubtitleOutput.Off) {
            manifest.put("subtitles", n.aiSubtitles.id)
            manifest.put("subtitles_when", n.aiWhen.id)
            manifest.put("model", n.aiModel.id)
            manifest.put("language", n.aiLanguage.ifBlank { "auto" })
        }
        if (n.packageZip) manifest.put("package", "zip")
        return manifest
    }

    fun toJsonString(): String = JSONObject()
        .put("mode", mode.id)
        .put("preset", preset.id)
        .put("height", targetHeight ?: JSONObject.NULL)
        .put("container", container.id)
        .put("audio_mode", audioMode.id)
        .put("subtitle_keep", subtitleKeep.id)
        .put("ai_sub", aiSubtitles.id)
        .put("ai_when", aiWhen.id)
        .put("ai_model", aiModel.id)
        .put("ai_lang", aiLanguage)
        .put("zip", packageZip)
        .toString()

    companion object {
        fun fromJsonString(raw: String?): JobConfig {
            if (raw.isNullOrBlank()) return JobConfig()
            val j = runCatching { JSONObject(raw) }.getOrNull() ?: return JobConfig()
            return JobConfig(
                mode = CompressionMode.fromId(j.optString("mode")),
                preset = EncoderPreset.fromId(j.optString("preset")),
                targetHeight = if (j.isNull("height") || !j.has("height")) null else j.optInt("height", -1).takeIf { it in 144..2160 && it % 2 == 0 },
                container = OutputContainer.fromId(j.optString("container")),
                audioMode = AudioMode.fromId(j.optString("audio_mode")),
                subtitleKeep = SubtitleKeepMode.fromId(j.optString("subtitle_keep")),
                aiSubtitles = AiSubtitleOutput.fromId(j.optString("ai_sub")),
                aiWhen = AiSubtitleWhen.fromId(j.optString("ai_when")),
                aiModel = AiSubtitleModel.fromId(j.optString("ai_model")),
                aiLanguage = j.optString("ai_lang", "auto").ifBlank { "auto" },
                packageZip = j.optBoolean("zip", false),
            ).normalized()
        }
    }
}

enum class StoreSecretState(val label: String) {
    Configured("Configured"),
    Missing("Missing"),
    Unknown("Managed by owner"),
}

data class ActionsConnection(
    val username: String,
    val displayName: String? = null,
    val processorOwner: String,
    val processorRepo: String = ActionsDefaults.PROCESSOR_REPO,
    val storageOwner: String,
    val storageRepo: String = ActionsDefaults.STORAGE_REPO,
    val storagePrivate: Boolean = true,
    val storageCreated: Boolean = false,
    val workflowActive: Boolean = true,
    val storeSecretState: StoreSecretState = StoreSecretState.Unknown,
    val defaultBranch: String = "main",
    val connectedAtMs: Long = System.currentTimeMillis(),
) {
    val processorFullName: String get() = "$processorOwner/$processorRepo"
    val storageFullName: String get() = "$storageOwner/$storageRepo"

    fun toJsonString(): String = JSONObject()
        .put("username", username)
        .putOpt("display_name", displayName)
        .put("processor_owner", processorOwner)
        .put("processor_repo", processorRepo)
        .put("storage_owner", storageOwner)
        .put("storage_repo", storageRepo)
        .put("storage_private", storagePrivate)
        .put("storage_created", storageCreated)
        .put("workflow_active", workflowActive)
        .put("store_secret", storeSecretState.name)
        .put("default_branch", defaultBranch)
        .put("connected_at_ms", connectedAtMs)
        .toString()

    companion object {
        fun fromJsonString(raw: String?): ActionsConnection? {
            if (raw.isNullOrBlank()) return null
            val j = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val user = j.optString("username").takeIf { it.isNotBlank() && !j.isNull("username") } ?: return null
            return ActionsConnection(
                username = user,
                displayName = j.optString("display_name").takeIf { it.isNotBlank() && !j.isNull("display_name") },
                processorOwner = j.optString("processor_owner", user).ifBlank { user },
                processorRepo = j.optString("processor_repo", ActionsDefaults.PROCESSOR_REPO).ifBlank { ActionsDefaults.PROCESSOR_REPO },
                storageOwner = j.optString("storage_owner", user).ifBlank { user },
                storageRepo = j.optString("storage_repo", ActionsDefaults.STORAGE_REPO).ifBlank { ActionsDefaults.STORAGE_REPO },
                storagePrivate = j.optBoolean("storage_private", true),
                storageCreated = j.optBoolean("storage_created", false),
                workflowActive = j.optBoolean("workflow_active", false),
                storeSecretState = runCatching { StoreSecretState.valueOf(j.optString("store_secret")) }.getOrDefault(StoreSecretState.Unknown),
                defaultBranch = j.optString("default_branch", "main").ifBlank { "main" },
                connectedAtMs = j.optLong("connected_at_ms", 0L),
            )
        }
    }
}

data class StagedTorrentSource(
    val id: String = UUID.randomUUID().toString(),
    val displayName: String,
    val bytes: ByteArray? = null,
    val releaseTag: String? = null,
    val releaseAsset: String? = null,
    val files: List<TorrentFileEntry>,
    val selectedIndices: Set<Int>,
) {
    val selectedCount: Int get() = selectedIndices.size
    val selectedBytes: Long get() = files.filter { it.index in selectedIndices }.sumOf { it.sizeBytes }
    override fun equals(other: Any?): Boolean = other is StagedTorrentSource && id == other.id && selectedIndices == other.selectedIndices
    override fun hashCode(): Int = id.hashCode() * 31 + selectedIndices.hashCode()
}

data class FileProgress(
    val fileKey: String,
    val stage: String,
    val displayName: String? = null,
    val assetName: String? = null,
    val srtAsset: String? = null,
    val percent: Double? = null,
    val bytes: Long? = null,
    val totalBytes: Long? = null,
    val speedBps: Long? = null,
    val speedMultiplier: Double? = null,
    val etaSeconds: Long? = null,
    val originalBytes: Long? = null,
    val finalBytes: Long? = null,
    val reductionPct: Double? = null,
    val encoder: String? = null,
    val mode: String? = null,
    val error: String? = null,
    val timestampSec: Double = 0.0,
) {
    val stageLabel: String
        get() = when (stage) {
            "queued" -> "Queued"
            "downloading" -> "Downloading"
            "probing" -> "Inspecting"
            "encoding" -> "Encoding"
            "subtitles" -> "Generating subtitles"
            "verifying" -> "Verifying"
            "uploading" -> "Uploading"
            "packaging" -> "Creating ZIP"
            "inspecting" -> "Fetching torrent files"
            "inspected" -> "Inspected"
            "done" -> "Done"
            "failed" -> "Failed"
            else -> stage.replaceFirstChar { it.uppercase() }
        }
}

data class ReleaseAsset(
    val id: Long,
    val name: String,
    val sizeBytes: Long,
    val state: String,
    val digest: String? = null,
)

data class InspectedTorrent(
    val torrentName: String,
    val torrentAsset: String?,
    val files: List<TorrentFileEntry>,
)

data class JobRecord(
    val jobId: String,
    val title: String? = null,
    val action: String = "process",
    val createdAtMs: Long = System.currentTimeMillis(),
    val manifestHash: String? = null,
    val runId: Long? = null,
    val runStatus: String? = null,
    val runConclusion: String? = null,
    val releaseId: Long? = null,
    val jobStage: String? = null,
    val failedCount: Int = 0,
    val continuation: Int = 0,
    val files: List<FileProgress> = emptyList(),
    val assets: List<ReleaseAsset> = emptyList(),
    val inspected: InspectedTorrent? = null,
    val lastUpdatedMs: Long = System.currentTimeMillis(),
) {
    val isInspect: Boolean get() = action == "inspect" || inspected != null
    val isComplete: Boolean get() = jobStage == "done" || (runStatus == "completed" && runConclusion == "success" && jobStage != "continuing" && jobStage != "paused_timeout")
    val isContinuing: Boolean get() = jobStage == "continuing"
    val isPausedTimeout: Boolean get() = jobStage == "paused_timeout"
    val isCancelled: Boolean get() = runStatus == "completed" && runConclusion == "cancelled" && !isComplete
    val isFailed: Boolean get() = !isComplete && !isContinuing && !isPausedTimeout && !isCancelled && (jobStage == "failed" || (runStatus == "completed" && runConclusion != null && runConclusion != "success"))
    val isActive: Boolean get() = !isComplete && !isFailed && !isCancelled && !isPausedTimeout && (
        runStatus in setOf("queued", "in_progress", "waiting", "pending", "requested") ||
            jobStage in setOf("running", "continuing") ||
            (runStatus == null && jobStage == null && (System.currentTimeMillis() - createdAtMs) < 12 * 60 * 60 * 1000L)
        )

    val statusLabel: String
        get() = when {
            isComplete -> if (isInspect) "Files ready" else "Completed"
            isContinuing -> "Continuing (part ${continuation + 1})"
            isPausedTimeout -> "Paused at time limit"
            isCancelled -> "Cancelled"
            isFailed -> "Failed"
            runStatus == "queued" || runStatus == "waiting" || runStatus == "pending" -> "Queued"
            runStatus == "in_progress" -> "Processing"
            else -> "Starting"
        }

    val displayTitle: String
        get() = title?.takeIf { it.isNotBlank() }
            ?: inspected?.torrentName?.takeIf { it.isNotBlank() }
            ?: files.firstOrNull { !it.displayName.isNullOrBlank() }?.displayName
            ?: "Job ${jobId.take(12)}"

    val outputAssets: List<ReleaseAsset>
        get() = assets.filter { it.state == "uploaded" && !it.name.endsWith(".torrent") && it.name != "outputs.zip" }

    val zipAsset: ReleaseAsset?
        get() = assets.firstOrNull { it.state == "uploaded" && it.name == "outputs.zip" }

    val allDownloadableAssets: List<ReleaseAsset>
        get() = outputAssets + listOfNotNull(zipAsset)

    val totalOriginalBytes: Long
        get() = files.filter { it.stage == "done" && it.fileKey != "package" }.sumOf { it.originalBytes ?: 0L }

    val totalFinalBytes: Long
        get() = files.filter { it.stage == "done" && it.fileKey != "package" }.sumOf { it.finalBytes ?: 0L }

    val totalReductionPct: Double?
        get() = if (totalOriginalBytes > 0L) (1.0 - totalFinalBytes.toDouble() / totalOriginalBytes.toDouble()) * 100.0 else null

    val doneFileCount: Int
        get() = files.count { it.stage == "done" && it.fileKey != "package" }

    fun displayNameForAsset(assetName: String): String {
        if (assetName == "outputs.zip") {
            val base = title?.takeIf { it.isNotBlank() }?.let { ActionsFormat.sanitizeFileName(it) } ?: jobId.take(12)
            return "$base.zip"
        }
        val byVideo = files.firstOrNull { it.assetName == assetName }?.displayName
        if (!byVideo.isNullOrBlank()) return ActionsFormat.sanitizeFileName(byVideo)
        val bySrt = files.firstOrNull { it.srtAsset == assetName }?.displayName
        if (!bySrt.isNullOrBlank()) {
            val stem = bySrt.substringBeforeLast('.', bySrt)
            return ActionsFormat.sanitizeFileName("$stem.srt")
        }
        return ActionsFormat.sanitizeFileName(assetName)
    }

    fun withRelease(release: JSONObject?): JobRecord {
        if (release == null) return this
        val relId = release.optLong("id", 0L).takeIf { it > 0L } ?: releaseId
        val safeAsset = Regex("[A-Za-z0-9._-]{1,128}")
        val rawAssets = release.optJSONArray("assets")
        val parsedAssets = mutableListOf<ReleaseAsset>()
        if (rawAssets != null) {
            for (i in 0 until rawAssets.length()) {
                val a = rawAssets.optJSONObject(i) ?: continue
                val name = a.optString("name")
                val id = a.optLong("id", 0L)
                if (id <= 0L || !safeAsset.matches(name)) continue
                parsedAssets += ReleaseAsset(
                    id = id,
                    name = name,
                    sizeBytes = a.optLong("size", 0L).coerceAtLeast(0L),
                    state = a.optString("state", "uploaded"),
                    digest = a.optString("digest").takeIf { it.isNotBlank() && !a.isNull("digest") },
                )
            }
        }
        val body = release.optString("body", "[]")
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: JSONArray()
        val fileMap = LinkedHashMap<String, FileProgress>()
        var latestJobStage = jobStage
        var latestFailed = failedCount
        var latestCont = continuation
        var foundTitle = title
        var foundAction = action
        var foundInspected = inspected
        for (i in 0 until arr.length()) {
            val ev = arr.optJSONObject(i) ?: continue
            val f = ev.optString("file").takeIf { it.isNotBlank() } ?: continue
            val stage = ev.optString("stage").takeIf { it.isNotBlank() } ?: continue
            if (f == "job") {
                latestJobStage = stage
                if (ev.has("failed_count") && !ev.isNull("failed_count")) latestFailed = ev.optInt("failed_count", 0)
                if (ev.has("continuation") && !ev.isNull("continuation")) latestCont = ev.optInt("continuation", latestCont)
                val t = ev.optString("title").takeIf { it.isNotBlank() && !ev.isNull("title") }
                if (t != null) foundTitle = t
                continue
            }
            if (stage == "inspected" && ev.has("files")) {
                foundAction = "inspect"
                val fArr = ev.optJSONArray("files") ?: JSONArray()
                val list = mutableListOf<TorrentFileEntry>()
                for (k in 0 until fArr.length()) {
                    val fo = fArr.optJSONObject(k) ?: continue
                    val idx = fo.optInt("index", -1)
                    if (idx < 1) continue
                    val fname = fo.optString("name", "file-$idx")
                    val fpath = fo.optString("path", fname)
                    val fsize = fo.optLong("size", 0L).coerceAtLeast(0L)
                    list += TorrentFileEntry(idx, fname, fpath, fsize, fo.optBoolean("is_video", TorrentParser.isVideoFileName(fname)))
                }
                foundInspected = InspectedTorrent(
                    torrentName = ev.optString("torrent_name", "Torrent"),
                    torrentAsset = ev.optString("torrent_asset").takeIf { it.isNotBlank() && !ev.isNull("torrent_asset") },
                    files = list,
                )
            }
            val prev = fileMap[f]
            fileMap[f] = FileProgress(
                fileKey = f,
                stage = stage,
                displayName = ev.optString("display_name").takeIf { it.isNotBlank() && !ev.isNull("display_name") } ?: prev?.displayName,
                assetName = ev.optString("asset_name").takeIf { it.isNotBlank() && !ev.isNull("asset_name") } ?: prev?.assetName,
                srtAsset = ev.optString("srt_asset").takeIf { it.isNotBlank() && !ev.isNull("srt_asset") } ?: prev?.srtAsset,
                percent = ev.optDoubleOrNull("percent"),
                bytes = ev.optLongOrNull("bytes"),
                totalBytes = ev.optLongOrNull("total_bytes") ?: prev?.totalBytes,
                speedBps = ev.optLongOrNull("speed_bps"),
                speedMultiplier = ev.optDoubleOrNull("speed_multiplier"),
                etaSeconds = ev.optLongOrNull("eta_seconds"),
                originalBytes = ev.optLongOrNull("original_bytes") ?: prev?.originalBytes,
                finalBytes = ev.optLongOrNull("final_bytes") ?: prev?.finalBytes,
                reductionPct = ev.optDoubleOrNull("reduction_pct") ?: prev?.reductionPct,
                encoder = ev.optString("encoder").takeIf { it.isNotBlank() && !ev.isNull("encoder") } ?: prev?.encoder,
                mode = ev.optString("mode").takeIf { it.isNotBlank() && !ev.isNull("mode") } ?: prev?.mode,
                error = ev.optString("error").takeIf { it.isNotBlank() && !ev.isNull("error") },
                timestampSec = ev.optDouble("ts", 0.0),
            )
        }
        // Collapse parent source key `file1` once child `file1-1` exists and is not failed.
        val keys = fileMap.keys.toSet()
        val displayFiles = fileMap.values.filterNot { fp ->
            Regex("file\\d+").matches(fp.fileKey) && fp.stage != "failed" && keys.any { it.startsWith("${fp.fileKey}-") }
        }
        return copy(
            title = foundTitle,
            action = foundAction,
            releaseId = relId,
            jobStage = latestJobStage,
            failedCount = latestFailed,
            continuation = latestCont,
            files = displayFiles,
            assets = parsedAssets,
            inspected = foundInspected,
            lastUpdatedMs = System.currentTimeMillis(),
        )
    }

    fun toCacheJson(): JSONObject = JSONObject()
        .put("job_id", jobId)
        .putOpt("title", title)
        .put("action", action)
        .put("created_at_ms", createdAtMs)
        .putOpt("manifest_hash", manifestHash)
        .putOpt("run_id", runId)
        .putOpt("run_status", runStatus)
        .putOpt("run_conclusion", runConclusion)
        .putOpt("release_id", releaseId)
        .putOpt("job_stage", jobStage)
        .put("failed_count", failedCount)
        .put("continuation", continuation)
        .put("last_updated_ms", lastUpdatedMs)

    companion object {
        fun fromCacheJson(j: JSONObject): JobRecord? {
            val id = j.optString("job_id").takeIf { it.isNotBlank() } ?: return null
            return JobRecord(
                jobId = id,
                title = j.optString("title").takeIf { it.isNotBlank() && !j.isNull("title") },
                action = j.optString("action", "process").ifBlank { "process" },
                createdAtMs = j.optLong("created_at_ms", System.currentTimeMillis()),
                manifestHash = j.optString("manifest_hash").takeIf { it.isNotBlank() && !j.isNull("manifest_hash") },
                runId = j.optLongOrNull("run_id")?.takeIf { it > 0L },
                runStatus = j.optString("run_status").takeIf { it.isNotBlank() && !j.isNull("run_status") },
                runConclusion = j.optString("run_conclusion").takeIf { it.isNotBlank() && !j.isNull("run_conclusion") },
                releaseId = j.optLongOrNull("release_id")?.takeIf { it > 0L },
                jobStage = j.optString("job_stage").takeIf { it.isNotBlank() && !j.isNull("job_stage") },
                failedCount = j.optInt("failed_count", 0),
                continuation = j.optInt("continuation", 0),
                lastUpdatedMs = j.optLong("last_updated_ms", System.currentTimeMillis()),
            )
        }
    }
}

enum class DownloadItemState { Queued, Downloading, Done, Failed, Cancelled }

data class DownloadItem(
    val id: String,
    val jobId: String,
    val assetId: Long,
    val assetName: String,
    val saveName: String,
    val sizeBytes: Long,
    val digest: String? = null,
    val state: DownloadItemState = DownloadItemState.Queued,
    val downloadedBytes: Long = 0L,
    val speedBps: Long = 0L,
    val savedUri: String? = null,
    val savedDisplayPath: String? = null,
    val error: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    val progress: Float
        get() = if (sizeBytes > 0L) (downloadedBytes.toDouble() / sizeBytes.toDouble()).toFloat().coerceIn(0f, 1f) else 0f

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("job_id", jobId)
        .put("asset_id", assetId)
        .put("asset_name", assetName)
        .put("save_name", saveName)
        .put("size_bytes", sizeBytes)
        .putOpt("digest", digest)
        .put("state", if (state == DownloadItemState.Downloading) DownloadItemState.Cancelled.name else state.name)
        .put("downloaded_bytes", downloadedBytes)
        .putOpt("saved_uri", savedUri)
        .putOpt("saved_path", savedDisplayPath)
        .putOpt("error", error)
        .put("updated_at_ms", updatedAtMs)

    companion object {
        fun fromJson(j: JSONObject): DownloadItem? {
            val id = j.optString("id").takeIf { it.isNotBlank() } ?: return null
            return DownloadItem(
                id = id,
                jobId = j.optString("job_id"),
                assetId = j.optLong("asset_id", 0L),
                assetName = j.optString("asset_name"),
                saveName = j.optString("save_name"),
                sizeBytes = j.optLong("size_bytes", 0L),
                digest = j.optString("digest").takeIf { it.isNotBlank() && !j.isNull("digest") },
                state = runCatching { DownloadItemState.valueOf(j.optString("state")) }.getOrDefault(DownloadItemState.Failed),
                downloadedBytes = j.optLong("downloaded_bytes", 0L),
                savedUri = j.optString("saved_uri").takeIf { it.isNotBlank() && !j.isNull("saved_uri") },
                savedDisplayPath = j.optString("saved_path").takeIf { it.isNotBlank() && !j.isNull("saved_path") },
                error = j.optString("error").takeIf { it.isNotBlank() && !j.isNull("error") },
                updatedAtMs = j.optLong("updated_at_ms", System.currentTimeMillis()),
            )
        }
    }
}

data class LocalLogEntry(
    val timestampMs: Long = System.currentTimeMillis(),
    val level: String = "INFO",
    val message: String,
)

private fun JSONObject.optLongOrNull(key: String): Long? =
    if (has(key) && !isNull(key)) runCatching { getLong(key) }.getOrNull() else null

private fun JSONObject.optDoubleOrNull(key: String): Double? =
    if (has(key) && !isNull(key)) runCatching { getDouble(key) }.getOrNull()?.takeUnless { it.isNaN() || it.isInfinite() } else null

object ActionsFormat {
    fun isMagnetUri(raw: String): Boolean = raw.trim().startsWith("magnet:?", ignoreCase = true)

    fun isTorrentUrl(raw: String): Boolean {
        val t = raw.trim()
        if (isMagnetUri(t)) return false
        val path = t.substringBefore('?').substringBefore('#')
        return path.endsWith(".torrent", ignoreCase = true)
    }

    fun isDriveUrl(raw: String): Boolean {
        val host = runCatching { URI(raw.trim()).host?.lowercase() }.getOrNull() ?: return false
        return host == "drive.google.com" || host == "drive.usercontent.google.com"
    }

    fun isValidSource(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty() || t.length > 16384 || t.any { it.code < 32 }) return false
        if (isMagnetUri(t)) return t.lowercase().startsWith("magnet:?xt=") || t.contains("&xt=", ignoreCase = true)
        val uri = runCatching { URI(t) }.getOrNull() ?: return false
        return (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()
    }

    fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L).toDouble()
        return when {
            b >= 1_073_741_824.0 -> String.format(Locale.US, "%.2f GB", b / 1_073_741_824.0)
            b >= 1_048_576.0 -> String.format(Locale.US, "%.1f MB", b / 1_048_576.0)
            b >= 1024.0 -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "${bytes.coerceAtLeast(0L)} B"
        }
    }

    fun formatSpeed(bps: Long): String = "${formatBytes(bps)}/s"

    fun formatEta(seconds: Long): String {
        val s = seconds.coerceAtLeast(0L)
        val h = s / 3600
        val m = (s % 3600) / 60
        val rem = s % 60
        return when {
            h > 0 -> "${h}h ${m}m"
            m > 0 -> "${m}m ${rem}s"
            else -> "${rem}s"
        }
    }

    fun formatSavings(reductionPct: Double): String = if (reductionPct >= 0.0) {
        String.format(Locale.US, "%.1f%% saved", reductionPct)
    } else {
        String.format(Locale.US, "%.1f%% larger", -reductionPct)
    }

    fun sanitizeFileName(raw: String): String {
        val leaf = raw.replace('\\', '/').substringAfterLast('/').trim()
        val cleaned = leaf.replace(Regex("[\\x00-\\x1f\\x7f<>:\"|?*]+"), "_")
        return cleaned.take(180).ifBlank { "output.mkv" }
    }

    fun mimeForFileName(name: String): String {
        return when (name.lowercase().substringAfterLast('.', "")) {
            "mkv" -> "video/x-matroska"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "zip" -> "application/zip"
            else -> "application/octet-stream"
        }
    }

    fun generateJobId(prefix: String = "job"): String {
        val hex = UUID.randomUUID().toString().replace("-", "").take(16)
        val ts = (System.currentTimeMillis() / 1000L).toString(36)
        return "${prefix}_${ts}_$hex"
    }

    fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun computeManifestHash(manifest: JSONObject): String =
        sha256Hex(manifest.toString().toByteArray(Charsets.UTF_8))

    fun friendlyError(code: String?): String = when (code) {
        "source_fetch_failed" -> "Could not download the source file."
        "processing_or_publish_failed" -> "Encoding or uploading failed (files must be under 2 GiB)."
        "package_or_publish_failed" -> "ZIP creation failed (archive must be under 2 GiB)."
        "inspect_failed" -> "Could not retrieve torrent metadata (no peers or invalid link)."
        null -> "Unknown error"
        else -> code.replace('_', ' ')
    }
}
