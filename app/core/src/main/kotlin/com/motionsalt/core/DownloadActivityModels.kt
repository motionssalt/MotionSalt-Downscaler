package com.motionsalt.core

import org.json.JSONArray
import org.json.JSONObject

enum class ActivityLevel { INFO, PROGRESS, SUCCESS, WARNING, ERROR }

data class ActivityEntry(
    val id: Long,
    val rev: Long,
    val ts: Double,
    val time: String,
    val level: ActivityLevel,
    val scope: String,
    val message: String,
    val key: String? = null,
    val pct: Double? = null,
    val repeat: Int = 1,
) {
    fun formattedLine(): String {
        val rep = if (repeat > 1) " (x$repeat)" else ""
        val sc = if (scope.isNotBlank()) "[$scope] " else ""
        return "[$time] ${level.name} $sc$message$rep"
    }

    companion object {
        fun parse(r: JSONObject): ActivityEntry {
            val lvl = runCatching { ActivityLevel.valueOf(r.optString("level", "INFO").uppercase()) }
                .getOrDefault(ActivityLevel.INFO)
            return ActivityEntry(
                id = r.optLong("id", 0L),
                rev = r.optLong("rev", 0L),
                ts = r.optDouble("ts", 0.0),
                time = r.optString("time", "00:00:00"),
                level = lvl,
                scope = r.optString("scope", ""),
                message = r.optString("message", ""),
                key = r.s("key"),
                pct = r.d("pct"),
                repeat = r.optInt("repeat", 1),
            )
        }
    }
}

data class ExternalSubMatch(
    val path: String,
    val filename: String,
    val kind: String = "subtitle",
    val language: String? = null,
) {
    companion object {
        fun parse(r: JSONObject): ExternalSubMatch = ExternalSubMatch(
            path = r.optString("path", ""),
            filename = r.optString("filename", r.optString("path", "").substringAfterLast('/')),
            kind = r.optString("kind", "subtitle"),
            language = r.s("language"),
        )
    }
}

data class TorrentFileItem(
    val index: Int,
    val path: String,
    val filename: String,
    val sizeBytes: Long,
    val kind: String,
    val priority: Int,
    val selected: Boolean,
    val downloadedBytes: Long,
    val pct: Double,
    val status: String,
    val matchedSubtitles: List<ExternalSubMatch> = emptyList(),
) {
    companion object {
        fun parse(r: JSONObject): TorrentFileItem = TorrentFileItem(
            index = r.optInt("index", 0),
            path = r.optString("path", ""),
            filename = r.optString("filename", ""),
            sizeBytes = r.optLong("size_bytes", 0L),
            kind = r.optString("kind", "other"),
            priority = r.optInt("priority", 0),
            selected = r.optBoolean("selected", false),
            downloadedBytes = r.optLong("downloaded_bytes", 0L),
            pct = r.optDouble("pct", 0.0),
            status = r.optString("status", "pending"),
            matchedSubtitles = r.optJSONArray("matched_subtitles").toObjectList { ExternalSubMatch.parse(it) },
        )
    }
}

data class TorrentMetadataInfo(
    val status: String,
    val name: String,
    val trackerStatus: String,
    val connectedPeers: Int,
    val error: String? = null,
    val elapsedS: Double = 0.0,
    val timeoutS: Double = 60.0,
) {
    companion object {
        fun parse(r: JSONObject?): TorrentMetadataInfo = TorrentMetadataInfo(
            status = r?.optString("status", "ready").orEmpty(),
            name = r?.optString("name", "").orEmpty(),
            trackerStatus = r?.optString("tracker_status", "").orEmpty(),
            connectedPeers = r?.optInt("connected_peers", 0) ?: 0,
            error = r?.s("error"),
            elapsedS = r?.optDouble("elapsed_s", 0.0) ?: 0.0,
            timeoutS = r?.optDouble("timeout_s", 60.0) ?: 60.0,
        )
    }
}

data class TorrentCurrentFile(
    val filename: String,
    val pct: Double,
    val downloadedBytes: Long,
    val sizeBytes: Long,
    val speedBps: Double,
) {
    companion object {
        fun parse(r: JSONObject?): TorrentCurrentFile? {
            if (r == null) return null
            val fn = r.optString("filename", "")
            if (fn.isBlank()) return null
            return TorrentCurrentFile(
                filename = fn,
                pct = r.optDouble("pct", 0.0),
                downloadedBytes = r.optLong("downloaded_bytes", 0L),
                sizeBytes = r.optLong("size_bytes", 0L),
                speedBps = r.optDouble("speed_bps", 0.0),
            )
        }
    }
}

data class TorrentProgressInfo(
    val pct: Double,
    val downloadedBytes: Long,
    val totalWantedBytes: Long,
    val sharedPieceOverheadBytes: Long,
    val speedBps: Double,
    val peers: Int,
    val elapsedHms: String,
    val etaS: Double? = null,
    val etaHms: String = "--:--:--",
    val currentFile: TorrentCurrentFile? = null,
) {
    companion object {
        fun parse(r: JSONObject?): TorrentProgressInfo = TorrentProgressInfo(
            pct = r?.optDouble("pct", 0.0) ?: 0.0,
            downloadedBytes = r?.optLong("downloaded_bytes", 0L) ?: 0L,
            totalWantedBytes = r?.optLong("total_wanted_bytes", 0L) ?: 0L,
            sharedPieceOverheadBytes = r?.optLong("shared_piece_overhead_bytes", 0L) ?: 0L,
            speedBps = r?.optDouble("speed_bps", 0.0) ?: 0.0,
            peers = r?.optInt("peers", 0) ?: 0,
            elapsedHms = r?.optString("elapsed_hms", "00:00:00") ?: "00:00:00",
            etaS = r?.d("eta_s"),
            etaHms = r?.optString("eta_hms", "--:--:--") ?: "--:--:--",
            currentFile = TorrentCurrentFile.parse(r?.optJSONObject("current_file")),
        )
    }
}

data class TorrentItem(
    val id: String,
    val name: String,
    val isMagnet: Boolean,
    val status: String,
    val metadata: TorrentMetadataInfo,
    val files: List<TorrentFileItem>,
    val progress: TorrentProgressInfo,
    val error: String? = null,
) {
    val active: Boolean
        get() = status in setOf("resolving_metadata", "downloading", "paused")

    companion object {
        fun parse(r: JSONObject): TorrentItem = TorrentItem(
            id = r.optString("id", ""),
            name = r.optString("name", "Torrent"),
            isMagnet = r.optBoolean("is_magnet", false),
            status = r.optString("status", "resolving_metadata"),
            metadata = TorrentMetadataInfo.parse(r.optJSONObject("metadata")),
            files = r.optJSONArray("files").toObjectList { TorrentFileItem.parse(it) },
            progress = TorrentProgressInfo.parse(r.optJSONObject("progress")),
            error = r.s("error"),
        )
    }
}

data class ProbeAudioTrack(
    val index: Int,
    val order: Int,
    val codec: String,
    val channels: Int?,
    val language: String?,
    val title: String?,
) {
    companion object {
        fun parse(r: JSONObject): ProbeAudioTrack = ProbeAudioTrack(
            index = r.optInt("index", 0),
            order = r.optInt("order", 0),
            codec = r.optString("codec", ""),
            channels = if (r.isNull("channels")) null else r.optInt("channels", 0),
            language = r.s("language"),
            title = r.s("title"),
        )
    }
}

data class ProbeSubtitleTrack(
    val index: Int,
    val order: Int,
    val codec: String,
    val language: String?,
    val title: String?,
    val isImageSub: Boolean,
) {
    companion object {
        fun parse(r: JSONObject): ProbeSubtitleTrack = ProbeSubtitleTrack(
            index = r.optInt("index", 0),
            order = r.optInt("order", 0),
            codec = r.optString("codec", ""),
            language = r.s("language"),
            title = r.s("title"),
            isImageSub = r.optBoolean("is_image_sub", false),
        )
    }
}

data class ProbeVideoMeta(
    val filename: String,
    val sizeBytes: Long,
    val container: String,
    val width: Int,
    val height: Int,
    val resolution: String,
    val durationS: Double?,
    val videoCodec: String,
    val bitDepth: Int,
    val isHdr: Boolean,
    val audioTracks: List<ProbeAudioTrack>,
    val subtitleTracks: List<ProbeSubtitleTrack>,
    val chaptersCount: Int,
    val attachmentsCount: Int,
) {
    companion object {
        fun parse(r: JSONObject): ProbeVideoMeta = ProbeVideoMeta(
            filename = r.optString("filename", ""),
            sizeBytes = r.optLong("size_bytes", 0L),
            container = r.optString("container", ""),
            width = r.optInt("width", 0),
            height = r.optInt("height", 0),
            resolution = r.optString("resolution", ""),
            durationS = r.d("duration_s"),
            videoCodec = r.optString("video_codec", ""),
            bitDepth = r.optInt("bit_depth", 8),
            isHdr = r.optBoolean("is_hdr", false),
            audioTracks = r.optJSONArray("audio_tracks").toObjectList { ProbeAudioTrack.parse(it) },
            subtitleTracks = r.optJSONArray("subtitle_tracks").toObjectList { ProbeSubtitleTrack.parse(it) },
            chaptersCount = r.optInt("chapters_count", 0),
            attachmentsCount = r.optInt("attachments_count", 0),
        )
    }
}

data class BatchItem(
    val id: String,
    val filename: String,
    val relPath: String,
    val sourceType: String,
    val selected: Boolean,
    val probe: ProbeVideoMeta,
    val externalSubtitles: List<ExternalSubMatch>,
) {
    companion object {
        fun parse(r: JSONObject): BatchItem = BatchItem(
            id = r.optString("id", ""),
            filename = r.optString("filename", ""),
            relPath = r.optString("rel_path", ""),
            sourceType = r.optString("source_type", "links"),
            selected = r.optBoolean("selected", true),
            probe = ProbeVideoMeta.parse(r.optJSONObject("probe") ?: JSONObject()),
            externalSubtitles = r.optJSONArray("external_subtitles").toObjectList { ExternalSubMatch.parse(it) },
        )
    }
}

data class BatchSelection(
    val selectedCount: Int,
    val totalCount: Int,
    val selectedBytes: Long,
    val totalBytes: Long,
) {
    companion object {
        fun parse(r: JSONObject?): BatchSelection = BatchSelection(
            selectedCount = r?.optInt("selected_count", 0) ?: 0,
            totalCount = r?.optInt("total_count", 0) ?: 0,
            selectedBytes = r?.optLong("selected_bytes", 0L) ?: 0L,
            totalBytes = r?.optLong("total_bytes", 0L) ?: 0L,
        )
    }
}

data class BatchProgress(
    val doneLinks: Int,
    val totalLinks: Int,
    val currentFile: String?,
    val pct: Double?,
    val bytes: Long,
    val totalBytes: Long?,
    val speedBps: Double,
    val files: List<FileTransfer> = emptyList(),
) {
    companion object {
        fun parse(r: JSONObject?): BatchProgress = BatchProgress(
            doneLinks = r?.optInt("done_links", 0) ?: 0,
            totalLinks = r?.optInt("total_links", 0) ?: 0,
            currentFile = r?.s("current_file"),
            pct = r?.d("pct"),
            bytes = r?.optLong("bytes", 0L) ?: 0L,
            totalBytes = if (r == null || r.isNull("total_bytes")) null else r.optLong("total_bytes", 0L),
            speedBps = r?.optDouble("speed_bps", 0.0) ?: 0.0,
            files = r?.optJSONArray("files").objects().map { FileTransfer.parse(it) },
        )
    }
}

data class BatchError(
    val message: String,
    val code: String,
    val url: String? = null,
    val file: String? = null,
) {
    companion object {
        fun parse(r: JSONObject): BatchError = BatchError(
            message = r.optString("message", ""),
            code = r.optString("code", ""),
            url = r.s("url"),
            file = r.s("file"),
        )
    }
}

data class InputBatch(
    val id: String,
    val sourceType: String,
    val torrentId: String?,
    val state: String,
    val items: List<BatchItem>,
    val selection: BatchSelection,
    val progress: BatchProgress,
    val errors: List<BatchError>,
    val autoProcess: Boolean = false,
    val jobId: String? = null,
) {
    val active: Boolean
        get() = state in setOf("downloading", "inspecting")

    companion object {
        fun parse(r: JSONObject): InputBatch = InputBatch(
            id = r.optString("id", ""),
            sourceType = r.optString("source_type", "links"),
            torrentId = r.s("torrent_id"),
            state = r.optString("state", "downloading"),
            items = r.optJSONArray("items").toObjectList { BatchItem.parse(it) },
            selection = BatchSelection.parse(r.optJSONObject("selection")),
            progress = BatchProgress.parse(r.optJSONObject("progress")),
            errors = r.optJSONArray("errors").toObjectList { BatchError.parse(it) },
            autoProcess = r.optBoolean("auto_process", false),
            jobId = r.s("job_id"),
        )
    }
}

data class ActiveDownloadNotification(
    val operation: String,
    val label: String,
    val pct: Int?,
    val indeterminate: Boolean,
    val speedBps: Double?,
    val etaS: Double?,
)

data class DownloadSnapshot(
    val torrents: List<TorrentItem>,
    val batches: List<InputBatch>,
) {
    fun activeNotification(): ActiveDownloadNotification? {
        val tor = torrents.firstOrNull { it.active }
        if (tor != null) {
            return when (tor.status) {
                "resolving_metadata" -> ActiveDownloadNotification(
                    operation = "Retrieving torrent metadata",
                    label = tor.name,
                    pct = null,
                    indeterminate = true,
                    speedBps = null,
                    etaS = null,
                )
                "paused" -> ActiveDownloadNotification(
                    operation = "Torrent paused",
                    label = tor.progress.currentFile?.filename ?: tor.name,
                    pct = tor.progress.pct.toInt().coerceIn(0, 100),
                    indeterminate = false,
                    speedBps = 0.0,
                    etaS = null,
                )
                else -> ActiveDownloadNotification(
                    operation = "Downloading torrent",
                    label = tor.progress.currentFile?.filename ?: tor.name,
                    pct = tor.progress.pct.toInt().coerceIn(0, 100),
                    indeterminate = false,
                    speedBps = tor.progress.speedBps,
                    etaS = tor.progress.etaS,
                )
            }
        }
        val batch = batches.firstOrNull { it.active }
        if (batch != null) {
            val pctInt = batch.progress.pct?.toInt()?.coerceIn(0, 100)
            return ActiveDownloadNotification(
                operation = if (batch.state == "inspecting") "Inspecting videos" else "Downloading links",
                label = batch.progress.currentFile ?: "${batch.progress.doneLinks}/${batch.progress.totalLinks} link(s)",
                pct = pctInt,
                indeterminate = pctInt == null,
                speedBps = batch.progress.speedBps,
                etaS = null,
            )
        }
        return null
    }

    companion object {
        fun parse(r: JSONObject): DownloadSnapshot = DownloadSnapshot(
            torrents = r.optJSONArray("torrents").toObjectList { TorrentItem.parse(it) },
            batches = r.optJSONArray("batches").toObjectList { InputBatch.parse(it) },
        )
    }
}

private inline fun <T> JSONArray?.toObjectList(mapper: (JSONObject) -> T): List<T> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { optJSONObject(it)?.let(mapper) }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return "%.1f MB".format(mb)
    val gb = mb / 1024.0
    return "%.2f GB".format(gb)
}

fun formatDuration(seconds: Double?): String {
    if (seconds == null || seconds <= 0) return "--:--"
    val total = seconds.toInt()
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
