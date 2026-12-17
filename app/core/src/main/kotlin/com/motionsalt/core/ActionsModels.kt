package com.motionsalt.core

import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import com.motionsalt.core.dl.DownloadMetadata
import com.motionsalt.core.dl.SegmentState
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
    const val DEFAULT_STORAGE_WARN_GB = 50
    val UUID_TAG_REGEX = Regex("^job-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    val SPLIT_PART_REGEX = Regex("^(.+)\\.part(\\d{3,})$")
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
    Compact("compact", "Compact", "CRF 28 · Smallest output to stay under GitHub limits"),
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
    val downloadOnly: Boolean = false,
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
        if (n.downloadOnly) manifest.put("storage_mode", "download_only")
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
        .put("download_only", downloadOnly)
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
                downloadOnly = j.optBoolean("download_only", false),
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
    val manifestAsset: String? = null,
    val partAssets: List<String> = emptyList(),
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
    val handoverGeneration: Int = 0,
    val leaseOwner: String? = null,
    val lastHeartbeatMs: Long? = null,
    val leaseExpiryMs: Long? = null,
    val stateStatus: String? = null,
    val needsAttentionReason: String? = null,
    val deleteError: String? = null,
    val files: List<FileProgress> = emptyList(),
    val assets: List<ReleaseAsset> = emptyList(),
    val inspected: InspectedTorrent? = null,
    val lastUpdatedMs: Long = System.currentTimeMillis(),
) {
    val isInspect: Boolean get() = action == "inspect" || inspected != null
    val isComplete: Boolean get() = jobStage == "done" || stateStatus == "done" || (runStatus == "completed" && runConclusion == "success" && jobStage != "continuing" && jobStage != "paused_timeout" && jobStage != "needs_attention" && stateStatus != "needs_attention")
    val isContinuing: Boolean get() = jobStage == "continuing"
    val isPausedTimeout: Boolean get() = jobStage == "paused_timeout"
    val isNeedsAttention: Boolean get() = !isComplete && !isCancelled && (jobStage == "needs_attention" || stateStatus == "needs_attention")
    val isCancelled: Boolean get() = stateStatus == "cancelled" || (runStatus == "completed" && runConclusion == "cancelled" && !isComplete)
    val isFailed: Boolean get() = !isComplete && !isContinuing && !isPausedTimeout && !isNeedsAttention && !isCancelled && (jobStage == "failed" || stateStatus == "failed" || (runStatus == "completed" && runConclusion != null && runConclusion != "success"))
    val isActive: Boolean get() = !isComplete && !isFailed && !isNeedsAttention && !isCancelled && !isPausedTimeout && (
        runStatus in setOf("queued", "in_progress", "waiting", "pending", "requested") ||
            jobStage in setOf("running", "continuing") ||
            stateStatus == "running" ||
            (runStatus == null && jobStage == null && (System.currentTimeMillis() - createdAtMs) < 12 * 60 * 60 * 1000L)
        )
    val effectiveGeneration: Int get() = maxOf(handoverGeneration, continuation)

    val statusLabel: String
        get() = when {
            isComplete -> if (isInspect) "Files ready" else "Completed"
            isNeedsAttention -> "Needs attention"
            isContinuing -> "Continuing (gen ${effectiveGeneration + 1})"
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
        get() = assets.filter {
            it.state == "uploaded" &&
                !it.name.endsWith(".torrent") &&
                !it.name.endsWith(".manifest.json") &&
                !ActionsDefaults.SPLIT_PART_REGEX.matches(it.name) &&
                !it.name.endsWith(".uploading") &&
                it.name != "outputs.zip"
        }
    val splitPackages: List<SplitPackage>
        get() {
            val uploaded = assets.filter { it.state == "uploaded" }
            val byName = uploaded.associateBy { it.name }
            val manifests = uploaded.filter { it.name.endsWith(".manifest.json") }
            val bases = LinkedHashSet<String>()
            manifests.forEach { bases += it.name.removeSuffix(".manifest.json") }
            uploaded.forEach { a ->
                ActionsDefaults.SPLIT_PART_REGEX.matchEntire(a.name)?.let { m ->
                    bases += m.groupValues[1]
                }
            }
            return bases.map { base ->
                val man = byName["$base.manifest.json"]
                val parts = uploaded.filter { it.name.startsWith("$base.part") }.sortedBy { it.name }
                val missing = mutableListOf<String>()
                if (man == null) {
                    missing += "$base.manifest.json"
                } else {
                    val fp = files.firstOrNull { it.manifestAsset == man.name || it.assetName == base }
                    val expectedParts = fp?.partAssets ?: emptyList()
                    for (pn in expectedParts) {
                        if (pn !in byName) missing += pn
                    }
                }
                SplitPackage(
                    baseName = base,
                    displayName = displayNameForAsset(base),
                    manifestAsset = man,
                    partAssets = parts,
                    missingParts = missing,
                    totalBytes = parts.sumOf { it.sizeBytes },
                    savePath = savePathForAsset(base),
                )
            }
        }


    val totalOriginalBytes: Long
        get() = files.filter { it.stage == "done" && it.fileKey != "package" }.sumOf { it.originalBytes ?: 0L }

    val totalFinalBytes: Long
        get() = files.filter { it.stage == "done" && it.fileKey != "package" }.sumOf { it.finalBytes ?: 0L }

    val totalReductionPct: Double?
        get() = if (totalOriginalBytes > 0L) (1.0 - totalFinalBytes.toDouble() / totalOriginalBytes.toDouble()) * 100.0 else null

    val doneFileCount: Int
        get() = files.count { it.stage == "done" && it.fileKey != "package" }

    fun displayNameForAsset(assetName: String): String {
        val byVideo = files.firstOrNull { it.assetName == assetName }?.displayName
        if (!byVideo.isNullOrBlank()) return ActionsFormat.sanitizeFileName(byVideo)
        val bySrt = files.firstOrNull { it.srtAsset == assetName }?.displayName
        if (!bySrt.isNullOrBlank()) {
            val leaf = bySrt.replace('\\', '/').substringAfterLast('/')
            val stem = leaf.substringBeforeLast('.', leaf)
            return ActionsFormat.sanitizeFileName("$stem.srt")
        }
        return ActionsFormat.sanitizeFileName(assetName)
    }

    /** Preserves relative subfolder paths (e.g. "Season 1/Ep 01.mkv" and "Season 1/Ep 01.srt"). */
    fun savePathForAsset(assetName: String): String {
        val byVideo = files.firstOrNull { it.assetName == assetName }?.displayName
        if (!byVideo.isNullOrBlank()) return ActionsFormat.sanitizeRelativePath(byVideo)
        val bySrt = files.firstOrNull { it.srtAsset == assetName }?.displayName
        if (!bySrt.isNullOrBlank()) {
            val norm = bySrt.replace('\\', '/')
            val dot = norm.lastIndexOf('.')
            val slash = norm.lastIndexOf('/')
            val stem = if (dot > slash) norm.substring(0, dot) else norm
            return ActionsFormat.sanitizeRelativePath("$stem.srt")
        }
        return ActionsFormat.sanitizeFileName(assetName)
    }

    /** Finds the companion external subtitle asset (if any) for a video or split package. */
    fun subtitleAssetFor(videoAssetName: String): ReleaseAsset? {
        val srtName = files.firstOrNull {
            it.assetName == videoAssetName || it.manifestAsset == "$videoAssetName.manifest.json"
        }?.srtAsset ?: return null
        return outputAssets.firstOrNull { it.name == srtName }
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
                manifestAsset = ev.optString("manifest_asset").takeIf { it.isNotBlank() && !ev.isNull("manifest_asset") } ?: prev?.manifestAsset,
                partAssets = ev.optJSONArray("part_assets")?.let { pa -> (0 until pa.length()).mapNotNull { k -> pa.optString(k).takeIf { it.isNotBlank() } } } ?: prev?.partAssets ?: emptyList(),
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

    fun withState(stateJson: JSONObject?): JobRecord {
        if (stateJson == null) return this
        val gen = stateJson.optInt("handover_generation", handoverGeneration)
        val owner = stateJson.optString("lease_owner").takeIf { it.isNotBlank() && !stateJson.isNull("lease_owner") }
        val hbSec = stateJson.optDoubleOrNull("last_heartbeat") ?: stateJson.optDoubleOrNull("heartbeat")
        val expSec = stateJson.optDoubleOrNull("lease_expiry")
        val stStatus = stateJson.optString("status").takeIf { it.isNotBlank() && !stateJson.isNull("status") }
        val reason = stateJson.optString("reason").takeIf { it.isNotBlank() && !stateJson.isNull("reason") }
        val stateRunId = stateJson.optString("run_id").toLongOrNull()?.takeIf { it > 0L }
            ?: stateJson.optLongOrNull("run_id")?.takeIf { it > 0L }
        return copy(
            runId = if (stateRunId != null && (runId == null || stateRunId > runId)) stateRunId else runId,
            handoverGeneration = maxOf(handoverGeneration, gen),
            leaseOwner = owner,
            lastHeartbeatMs = hbSec?.let { (it * 1000.0).toLong() } ?: lastHeartbeatMs,
            leaseExpiryMs = expSec?.let { (it * 1000.0).toLong() } ?: leaseExpiryMs,
            stateStatus = stStatus ?: stateStatus,
            needsAttentionReason = reason ?: needsAttentionReason,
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
        .put("handover_generation", handoverGeneration)
        .putOpt("lease_owner", leaseOwner)
        .putOpt("last_heartbeat_ms", lastHeartbeatMs)
        .putOpt("state_status", stateStatus)
        .putOpt("needs_attention_reason", needsAttentionReason)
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
                handoverGeneration = j.optInt("handover_generation", 0),
                leaseOwner = j.optString("lease_owner").takeIf { it.isNotBlank() && !j.isNull("lease_owner") },
                lastHeartbeatMs = j.optLongOrNull("last_heartbeat_ms"),
                stateStatus = j.optString("state_status").takeIf { it.isNotBlank() && !j.isNull("state_status") },
                needsAttentionReason = j.optString("needs_attention_reason").takeIf { it.isNotBlank() && !j.isNull("needs_attention_reason") },
                lastUpdatedMs = j.optLong("last_updated_ms", System.currentTimeMillis()),
            )
        }
    }
}

enum class DownloadItemState {
    Queued,
    Downloading,
    Paused,
    WaitingForNetwork,
    LinkExpired,
    Done,
    Failed,
    Cancelled,
}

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
    val etaSeconds: Long? = null,
    val activeConnections: Int = 0,
    val maxConnections: Int = DownloadMetadata.DEFAULT_CONNECTIONS,
    val supportsRanges: Boolean = true,
    val segments: List<SegmentState> = emptyList(),
    val needsUserLinkUpdate: Boolean = false,
    val linkMismatchMessage: String? = null,
    val queueOrder: Long = 0L,
    val isSubtitle: Boolean = false,
    val parentVideoId: String? = null,
    val relPath: String = saveName,
    val savedUri: String? = null,
    val savedDisplayPath: String? = null,
    val error: String? = null,
    val sourceUrl: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    val progress: Float
        get() = if (sizeBytes > 0L) (downloadedBytes.toDouble() / sizeBytes.toDouble()).toFloat().coerceIn(0f, 1f) else 0f

    val isActiveOrPaused: Boolean
        get() = state == DownloadItemState.Downloading ||
            state == DownloadItemState.Queued ||
            state == DownloadItemState.Paused ||
            state == DownloadItemState.WaitingForNetwork ||
            state == DownloadItemState.LinkExpired

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("job_id", jobId)
        .put("asset_id", assetId)
        .put("asset_name", assetName)
        .put("save_name", saveName)
        .put("rel_path", relPath)
        .put("size_bytes", sizeBytes)
        .putOpt("digest", digest)
        .put("state", if (state == DownloadItemState.Downloading) DownloadItemState.Paused.name else state.name)
        .put("downloaded_bytes", downloadedBytes)
        .put("max_connections", maxConnections)
        .put("supports_ranges", supportsRanges)
        .put("needs_user_link_update", needsUserLinkUpdate)
        .put("queue_order", queueOrder)
        .put("is_subtitle", isSubtitle)
        .putOpt("parent_video_id", parentVideoId)
        .putOpt("saved_uri", savedUri)
        .putOpt("saved_path", savedDisplayPath)
        .putOpt("error", error)
        .putOpt("source_url", sourceUrl)
        .put("updated_at_ms", updatedAtMs)

    companion object {
        fun fromJson(j: JSONObject): DownloadItem? {
            val id = j.optString("id").takeIf { it.isNotBlank() } ?: return null
            val rawState = runCatching { DownloadItemState.valueOf(j.optString("state")) }.getOrDefault(DownloadItemState.Paused)
            val restoredState = if (rawState == DownloadItemState.Downloading) DownloadItemState.Paused else rawState
            val saveName = j.optString("save_name")
            return DownloadItem(
                id = id,
                jobId = j.optString("job_id"),
                assetId = j.optLong("asset_id", 0L),
                assetName = j.optString("asset_name"),
                saveName = saveName,
                relPath = j.optString("rel_path").ifBlank { saveName },
                sizeBytes = j.optLong("size_bytes", 0L),
                digest = j.optString("digest").takeIf { it.isNotBlank() && !j.isNull("digest") },
                state = restoredState,
                downloadedBytes = j.optLong("downloaded_bytes", 0L),
                maxConnections = j.optInt("max_connections", DownloadMetadata.DEFAULT_CONNECTIONS),
                supportsRanges = j.optBoolean("supports_ranges", true),
                needsUserLinkUpdate = j.optBoolean("needs_user_link_update", false),
                queueOrder = j.optLong("queue_order", 0L),
                isSubtitle = j.optBoolean("is_subtitle", false),
                parentVideoId = j.optString("parent_video_id").takeIf { it.isNotBlank() && !j.isNull("parent_video_id") },
                savedUri = j.optString("saved_uri").takeIf { it.isNotBlank() && !j.isNull("saved_uri") },
                savedDisplayPath = j.optString("saved_path").takeIf { it.isNotBlank() && !j.isNull("saved_path") },
                error = j.optString("error").takeIf { it.isNotBlank() && !j.isNull("error") },
                sourceUrl = j.optString("source_url").takeIf { it.isNotBlank() && !j.isNull("source_url") },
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

    fun sanitizeRelativePath(raw: String): String {
        val parts = raw.replace('\\', '/').split('/')
            .map { it.trim() }
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .map { seg -> seg.replace(Regex("[\\x00-\\x1f\\x7f<>:\"|?*]+"), "_").take(140) }
            .filter { it.isNotBlank() }
        if (parts.isEmpty()) return "output.mkv"
        return parts.joinToString("/")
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
            else -> "application/octet-stream"
        }
    }

    fun generateJobId(@Suppress("UNUSED_PARAMETER") prefix: String = "job"): String =
        UUID.randomUUID().toString().lowercase(Locale.US)

    fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun computeManifestHash(manifest: JSONObject): String =
        sha256Hex(manifest.toString().toByteArray(Charsets.UTF_8))

    fun friendlyError(code: String?): String = when (code) {
        "source_fetch_failed" -> "Could not download the source file."
        "processing_or_publish_failed" -> "Encoding or uploading failed (files must be under 2 GiB)."
        "insufficient_disk_space" -> "Runner did not have enough free disk space for this file."
        "handover_failed" -> "Automatic handover failed; checkpoint preserved for retry."
        "inspect_failed" -> "Could not retrieve torrent metadata (no peers or invalid link)."
        null -> "Unknown error"
        else -> code.replace('_', ' ')
    }
}
