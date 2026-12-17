package com.motionsalt.core.dl

import org.json.JSONArray
import org.json.JSONObject

enum class DownloadStatus {
    Queued,
    Downloading,
    Paused,
    WaitingForNetwork,
    LinkExpired,
    Done,
    Failed,
    Cancelled,
}

enum class SegmentStatus {
    Pending,
    Active,
    Done,
    Failed,
}

enum class DownloadSourceKind {
    GitHubReleaseAsset,
    SplitPackage,
    DirectUrl,
}

data class SegmentState(
    val index: Int,
    val startByte: Long,
    val endByteExclusive: Long,
    val downloadedBytes: Long = 0L,
    val status: SegmentStatus = SegmentStatus.Pending,
    val activeWorkerId: Int? = null,
) {
    val length: Long get() = (endByteExclusive - startByte).coerceAtLeast(0L)
    val currentOffset: Long get() = (startByte + downloadedBytes).coerceAtMost(endByteExclusive)
    val remainingBytes: Long get() = (endByteExclusive - currentOffset).coerceAtLeast(0L)
    val isComplete: Boolean get() = downloadedBytes >= length

    fun toJson(): JSONObject = JSONObject()
        .put("index", index)
        .put("start", startByte)
        .put("end", endByteExclusive)
        .put("downloaded", downloadedBytes)
        .put("status", status.name)

    companion object {
        fun fromJson(j: JSONObject): SegmentState = SegmentState(
            index = j.getInt("index"),
            startByte = j.getLong("start"),
            endByteExclusive = j.getLong("end"),
            downloadedBytes = j.optLong("downloaded", 0L),
            status = runCatching { SegmentStatus.valueOf(j.optString("status")) }.getOrDefault(SegmentStatus.Pending),
            activeWorkerId = null,
        )
    }
}

data class RemoteProbeResult(
    val resolvedUrl: String,
    val totalBytes: Long,
    val supportsRanges: Boolean,
    val etag: String? = null,
    val lastModified: String? = null,
    val contentType: String? = null,
    val fileName: String? = null,
    val statusCode: Int = 200,
)

data class DownloadProgressSnapshot(
    val id: String,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val speedBps: Long,
    val etaSeconds: Long?,
    val activeConnections: Int,
    val segments: List<SegmentState>,
    val status: DownloadStatus,
)

data class DownloadMetadata(
    val id: String,
    val jobId: String,
    val sourceKind: DownloadSourceKind,
    val assetId: Long = 0L,
    val assetName: String = "",
    val saveName: String,
    val relPath: String = saveName,
    val owner: String = "",
    val repo: String = "",
    val sourceUrl: String? = null,
    val resolvedUrl: String? = null,
    val resolvedUrlFetchedAtMs: Long = 0L,
    val totalBytes: Long = 0L,
    val supportsRanges: Boolean = true,
    val etag: String? = null,
    val lastModified: String? = null,
    val expectedSha256: String? = null,
    val partialFilePath: String,
    val connections: Int = DEFAULT_CONNECTIONS,
    val segments: List<SegmentState> = emptyList(),
    val status: DownloadStatus = DownloadStatus.Queued,
    val errorMessage: String? = null,
    val expiryReason: String? = null,
    val needsUserLinkUpdate: Boolean = false,
    val bytesDownloaded: Long = 0L,
    val speedBps: Long = 0L,
    val etaSeconds: Long? = null,
    val activeConnections: Int = 0,
    val queueOrder: Long = 0L,
    val isSubtitle: Boolean = false,
    val parentVideoId: String? = null,
    val savedUri: String? = null,
    val savedDisplayPath: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    val progress: Float
        get() = if (totalBytes > 0L) (bytesDownloaded.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f) else 0f

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("job_id", jobId)
        .put("source_kind", sourceKind.name)
        .put("asset_id", assetId)
        .put("asset_name", assetName)
        .put("save_name", saveName)
        .put("rel_path", relPath)
        .put("owner", owner)
        .put("repo", repo)
        .putOpt("source_url", sourceUrl)
        .putOpt("resolved_url", resolvedUrl)
        .put("resolved_url_fetched_at_ms", resolvedUrlFetchedAtMs)
        .put("total_bytes", totalBytes)
        .put("supports_ranges", supportsRanges)
        .putOpt("etag", etag)
        .putOpt("last_modified", lastModified)
        .putOpt("expected_sha256", expectedSha256)
        .put("partial_file_path", partialFilePath)
        .put("connections", connections)
        .put("segments", JSONArray().apply { segments.forEach { put(it.toJson()) } })
        .put("status", status.name)
        .putOpt("error_message", errorMessage)
        .putOpt("expiry_reason", expiryReason)
        .put("needs_user_link_update", needsUserLinkUpdate)
        .put("bytes_downloaded", bytesDownloaded)
        .put("queue_order", queueOrder)
        .put("is_subtitle", isSubtitle)
        .putOpt("parent_video_id", parentVideoId)
        .putOpt("saved_uri", savedUri)
        .putOpt("saved_display_path", savedDisplayPath)
        .put("created_at_ms", createdAtMs)
        .put("updated_at_ms", updatedAtMs)

    companion object {
        const val DEFAULT_CONNECTIONS = 8
        const val TURBO_CONNECTIONS = 16
        const val MAX_CONNECTIONS = 32
        const val DEFAULT_BUFFER_SIZE = 512 * 1024
        const val MIN_SPLIT_SIZE = 512L * 1024L

        fun fromJson(j: JSONObject): DownloadMetadata? {
            val id = j.optString("id").takeIf { it.isNotBlank() } ?: return null
            val segArr = j.optJSONArray("segments")
            val segments = if (segArr != null) {
                (0 until segArr.length()).mapNotNull { segArr.optJSONObject(it)?.let(SegmentState::fromJson) }
            } else emptyList()
            val rawStatus = runCatching { DownloadStatus.valueOf(j.optString("status")) }.getOrDefault(DownloadStatus.Paused)
            // If process died mid-download, restore as Paused (never Cancelled or lost).
            val safeStatus = if (rawStatus == DownloadStatus.Downloading) DownloadStatus.Paused else rawStatus
            return DownloadMetadata(
                id = id,
                jobId = j.optString("job_id"),
                sourceKind = runCatching { DownloadSourceKind.valueOf(j.optString("source_kind")) }.getOrDefault(DownloadSourceKind.GitHubReleaseAsset),
                assetId = j.optLong("asset_id", 0L),
                assetName = j.optString("asset_name"),
                saveName = j.optString("save_name"),
                relPath = j.optString("rel_path").ifBlank { j.optString("save_name") },
                owner = j.optString("owner"),
                repo = j.optString("repo"),
                sourceUrl = j.optString("source_url").takeIf { it.isNotBlank() && !j.isNull("source_url") },
                resolvedUrl = j.optString("resolved_url").takeIf { it.isNotBlank() && !j.isNull("resolved_url") },
                resolvedUrlFetchedAtMs = j.optLong("resolved_url_fetched_at_ms", 0L),
                totalBytes = j.optLong("total_bytes", 0L),
                supportsRanges = j.optBoolean("supports_ranges", true),
                etag = j.optString("etag").takeIf { it.isNotBlank() && !j.isNull("etag") },
                lastModified = j.optString("last_modified").takeIf { it.isNotBlank() && !j.isNull("last_modified") },
                expectedSha256 = j.optString("expected_sha256").takeIf { it.isNotBlank() && !j.isNull("expected_sha256") },
                partialFilePath = j.optString("partial_file_path"),
                connections = j.optInt("connections", DEFAULT_CONNECTIONS).coerceIn(1, MAX_CONNECTIONS),
                segments = segments,
                status = safeStatus,
                errorMessage = j.optString("error_message").takeIf { it.isNotBlank() && !j.isNull("error_message") },
                expiryReason = j.optString("expiry_reason").takeIf { it.isNotBlank() && !j.isNull("expiry_reason") },
                needsUserLinkUpdate = j.optBoolean("needs_user_link_update", false),
                bytesDownloaded = j.optLong("bytes_downloaded", segments.sumOf { it.downloadedBytes }),
                queueOrder = j.optLong("queue_order", 0L),
                isSubtitle = j.optBoolean("is_subtitle", false),
                parentVideoId = j.optString("parent_video_id").takeIf { it.isNotBlank() && !j.isNull("parent_video_id") },
                savedUri = j.optString("saved_uri").takeIf { it.isNotBlank() && !j.isNull("saved_uri") },
                savedDisplayPath = j.optString("saved_display_path").takeIf { it.isNotBlank() && !j.isNull("saved_display_path") },
                createdAtMs = j.optLong("created_at_ms", System.currentTimeMillis()),
                updatedAtMs = j.optLong("updated_at_ms", System.currentTimeMillis()),
            )
        }
    }
}

class LinkExpiredException(val httpCode: Int?, message: String) : Exception(message)
class HttpStatusException(val httpCode: Int, message: String) : Exception(message)
class LinkChangedException(message: String) : Exception(message)
class DownloadPausedException : Exception("Download paused")
class DownloadCancelledException : Exception("Download cancelled")
