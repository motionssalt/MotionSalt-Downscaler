package com.motionsalt.core

import org.json.JSONArray
import org.json.JSONObject


fun isMagnetUri(raw: String): Boolean = raw.trim().startsWith("magnet:?", ignoreCase = true)

fun isTorrentUrl(raw: String): Boolean {
    val t = raw.trim()
    if (isMagnetUri(t)) return false
    val pathOnly = t.substringBefore('?').substringBefore('#')
    return pathOnly.endsWith(".torrent", ignoreCase = true)
}

enum class DownloadBackend(val id: String, val label: String) {
    Colab("colab", "Google Colab"),
    GitHubActions("github_actions", "GitHub Actions"),
    ;

    companion object {
        fun fromId(raw: String?): DownloadBackend =
            entries.firstOrNull { it.id == raw || it.name == raw } ?: Colab
    }
}

data class BackendAvailability(
    val preferred: DownloadBackend,
    val githubConnected: Boolean,
    val githubSelectable: Boolean,
    val requiresExplicitSwitch: Boolean,
    val message: String? = null,
) {
    /** Never silently switches backends; returns null when user must confirm switching from disconnected GitHub. */
    val readyBackend: DownloadBackend?
        get() = if (preferred == DownloadBackend.GitHubActions && !githubConnected) null else preferred
}

fun resolveBackendAvailability(preferred: DownloadBackend, githubConnected: Boolean): BackendAvailability {
    if (preferred == DownloadBackend.GitHubActions && !githubConnected) {
        return BackendAvailability(
            preferred = preferred,
            githubConnected = false,
            githubSelectable = false,
            requiresExplicitSwitch = true,
            message = "GitHub Actions is selected, but GitHub is not connected. Connect a PAT in Settings or choose Continue with Google Colab.",
        )
    }
    return BackendAvailability(
        preferred = preferred,
        githubConnected = githubConnected,
        githubSelectable = githubConnected,
        requiresExplicitSwitch = false,
        message = if (!githubConnected) "Connect a GitHub PAT in Settings to enable remote GitHub Actions downloads." else null,
    )
}

enum class GitHubConnectionStatus(val label: String) {
    Disconnected("Disconnected"),
    Verifying("Verifying…"),
    Connected("Connected"),
    AuthError("Token rejected"),
    PermissionError("Insufficient permissions"),
    Error("Error"),
}

enum class GitHubRepoStatus(val label: String) {
    NotChecked("Not checked"),
    VerifiedExisting("Existing private repo verified"),
    CreatedPrivate("Created private repo"),
    PublicWarning("Existing repo is public (private recommended)"),
    InsufficientPermissions("Insufficient repository permissions"),
    Error("Repository check failed"),
}

data class GitHubConnectionSummary(
    val status: GitHubConnectionStatus = GitHubConnectionStatus.Disconnected,
    val username: String? = null,
    val displayName: String? = null,
    val repoName: String = DEFAULT_REPO_NAME,
    val repoFullName: String? = null,
    val repoPrivate: Boolean = true,
    val repoStatus: GitHubRepoStatus = GitHubRepoStatus.NotChecked,
    val workflowConfigured: Boolean = false,
    val permissionsSummary: String? = null,
    val scopesHeader: String? = null,
    val errorMessage: String? = null,
    val defaultBranch: String = "main",
    val connectedAtMs: Long? = null,
) {
    val isConnected: Boolean get() = status == GitHubConnectionStatus.Connected && !username.isNullOrBlank() && !repoFullName.isNullOrBlank()

    fun toJson(): JSONObject = JSONObject()
        .put("status", status.name)
        .putOpt("username", username)
        .putOpt("display_name", displayName)
        .put("repo_name", repoName)
        .putOpt("repo_full_name", repoFullName)
        .put("repo_private", repoPrivate)
        .put("repo_status", repoStatus.name)
        .put("workflow_configured", workflowConfigured)
        .putOpt("permissions_summary", permissionsSummary)
        .putOpt("scopes_header", scopesHeader)
        .putOpt("error_message", errorMessage)
        .put("default_branch", defaultBranch)
        .putOpt("connected_at_ms", connectedAtMs)

    companion object {
        const val DEFAULT_REPO_NAME = "motionsalt-download-runner"

        fun fromJson(raw: String?): GitHubConnectionSummary {
            if (raw.isNullOrBlank()) return GitHubConnectionSummary()
            return runCatching {
                val j = JSONObject(raw)
                GitHubConnectionSummary(
                    status = runCatching { GitHubConnectionStatus.valueOf(j.optString("status")) }.getOrDefault(GitHubConnectionStatus.Disconnected),
                    username = j.optString("username").takeIf { it.isNotBlank() && !j.isNull("username") },
                    displayName = j.optString("display_name").takeIf { it.isNotBlank() && !j.isNull("display_name") },
                    repoName = j.optString("repo_name", DEFAULT_REPO_NAME).ifBlank { DEFAULT_REPO_NAME },
                    repoFullName = j.optString("repo_full_name").takeIf { it.isNotBlank() && !j.isNull("repo_full_name") },
                    repoPrivate = j.optBoolean("repo_private", true),
                    repoStatus = runCatching { GitHubRepoStatus.valueOf(j.optString("repo_status")) }.getOrDefault(GitHubRepoStatus.NotChecked),
                    workflowConfigured = j.optBoolean("workflow_configured", false),
                    permissionsSummary = j.optString("permissions_summary").takeIf { it.isNotBlank() && !j.isNull("permissions_summary") },
                    scopesHeader = j.optString("scopes_header").takeIf { it.isNotBlank() && !j.isNull("scopes_header") },
                    errorMessage = j.optString("error_message").takeIf { it.isNotBlank() && !j.isNull("error_message") },
                    defaultBranch = j.optString("default_branch", "main").ifBlank { "main" },
                    connectedAtMs = if (j.has("connected_at_ms") && !j.isNull("connected_at_ms")) j.optLong("connected_at_ms") else null,
                )
            }.getOrDefault(GitHubConnectionSummary())
        }
    }
}

enum class RemoteWorkflowState(val wire: String, val label: String) {
    WaitingForRunner("waiting_for_runner", "Waiting for GitHub runner"),
    RunnerInitializing("runner_initializing", "Runner initializing"),
    Downloading("downloading", "Downloading"),
    DownloadCompleted("download_completed", "Download completed"),
    TransferringToColab("transferring_to_colab", "Transferring to Colab"),
    TransferCompleted("transfer_completed", "Transfer completed"),
    Failed("failed", "Failed"),
    Cancelled("cancelled", "Cancelled"),
    ;

    val terminal: Boolean get() = this == TransferCompleted || this == Failed || this == Cancelled
    val active: Boolean get() = !terminal

    companion object {
        fun parse(raw: String?): RemoteWorkflowState =
            entries.firstOrNull { it.wire == raw || it.name == raw } ?: WaitingForRunner
    }
}

data class StructuredProgressEvent(
    val jobId: String,
    val eventId: String,
    val timestamp: String,
    val stage: String,
    val operation: String,
    val filename: String? = null,
    val progressPct: Double? = null,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    val downloadSpeedBps: Double? = null,
    val transferSpeedBps: Double? = null,
    val etaS: Double? = null,
    val status: String = "in_progress",
    val error: String? = null,
) {
    val shortTime: String
        get() {
            val tIdx = timestamp.indexOf('T')
            return if (tIdx >= 0 && timestamp.length >= tIdx + 9) timestamp.substring(tIdx + 1, tIdx + 9) else timestamp.take(8)
        }

    fun timelineLine(): String = if (shortTime.isNotBlank()) "$shortTime — $operation" else operation

    fun toJson(): JSONObject = JSONObject()
        .put("job_id", jobId)
        .put("event_id", eventId)
        .put("timestamp", timestamp)
        .put("stage", stage)
        .put("operation", operation)
        .putOpt("filename", filename)
        .putOpt("progress_pct", progressPct)
        .putOpt("downloaded_bytes", downloadedBytes)
        .putOpt("total_bytes", totalBytes)
        .putOpt("download_speed_bps", downloadSpeedBps)
        .putOpt("transfer_speed_bps", transferSpeedBps)
        .putOpt("eta_s", etaS)
        .put("status", status)
        .putOpt("error", error)

    companion object {
        fun parse(o: JSONObject): StructuredProgressEvent = StructuredProgressEvent(
            jobId = o.optString("job_id"),
            eventId = o.optString("event_id"),
            timestamp = o.optString("timestamp"),
            stage = o.optString("stage"),
            operation = o.optString("operation"),
            filename = o.optString("filename").takeIf { it.isNotBlank() && !o.isNull("filename") },
            progressPct = if (o.has("progress_pct") && !o.isNull("progress_pct")) o.optDouble("progress_pct") else null,
            downloadedBytes = if (o.has("downloaded_bytes") && !o.isNull("downloaded_bytes")) o.optLong("downloaded_bytes") else null,
            totalBytes = if (o.has("total_bytes") && !o.isNull("total_bytes")) o.optLong("total_bytes") else null,
            downloadSpeedBps = if (o.has("download_speed_bps") && !o.isNull("download_speed_bps")) o.optDouble("download_speed_bps") else null,
            transferSpeedBps = if (o.has("transfer_speed_bps") && !o.isNull("transfer_speed_bps")) o.optDouble("transfer_speed_bps") else null,
            etaS = if (o.has("eta_s") && !o.isNull("eta_s")) o.optDouble("eta_s") else null,
            status = o.optString("status", "in_progress"),
            error = o.optString("error").takeIf { it.isNotBlank() && !o.isNull("error") },
        )
    }
}

data class RemoteFileProgress(
    val index: Int,
    val filename: String,
    val relPath: String,
    val url: String,
    val totalBytes: Long? = null,
    val downloadedBytes: Long = 0L,
    val downloadPct: Double = 0.0,
    val downloadSpeedBps: Double? = null,
    val downloadEtaS: Double? = null,
    val downloadStatus: String = "waiting",
    val verificationStatus: String = "waiting",
    val sha256: String? = null,
    val transferStatus: String = "not_started",
    val transferredBytes: Long = 0L,
    val transferPct: Double = 0.0,
    val transferSpeedBps: Double? = null,
    val transferEtaS: Double? = null,
    val artifactStaged: Boolean = false,
    val queuedForProcessing: Boolean = false,
    val error: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("index", index)
        .put("filename", filename)
        .put("rel_path", relPath)
        .put("url", url)
        .putOpt("total_bytes", totalBytes)
        .put("downloaded_bytes", downloadedBytes)
        .put("download_pct", downloadPct)
        .putOpt("download_speed_bps", downloadSpeedBps)
        .putOpt("download_eta_s", downloadEtaS)
        .put("download_status", downloadStatus)
        .put("verification_status", verificationStatus)
        .putOpt("sha256", sha256)
        .put("transfer_status", transferStatus)
        .put("transferred_bytes", transferredBytes)
        .put("transfer_pct", transferPct)
        .putOpt("transfer_speed_bps", transferSpeedBps)
        .putOpt("transfer_eta_s", transferEtaS)
        .put("artifact_staged", artifactStaged)
        .put("queued_for_processing", queuedForProcessing)
        .putOpt("error", error)

    companion object {
        fun parse(o: JSONObject): RemoteFileProgress = RemoteFileProgress(
            index = o.optInt("index", 0),
            filename = o.optString("filename", "video.bin"),
            relPath = o.optString("rel_path").ifBlank { o.optString("filename", "video.bin") },
            url = o.optString("url"),
            totalBytes = if (o.has("total_bytes") && !o.isNull("total_bytes")) o.optLong("total_bytes") else null,
            downloadedBytes = o.optLong("downloaded_bytes", 0L),
            downloadPct = o.optDouble("download_pct", 0.0),
            downloadSpeedBps = if (o.has("download_speed_bps") && !o.isNull("download_speed_bps")) o.optDouble("download_speed_bps") else null,
            downloadEtaS = if (o.has("download_eta_s") && !o.isNull("download_eta_s")) o.optDouble("download_eta_s") else null,
            downloadStatus = o.optString("download_status", "waiting"),
            verificationStatus = o.optString("verification_status", "waiting"),
            sha256 = o.optString("sha256").takeIf { it.isNotBlank() && !o.isNull("sha256") },
            transferStatus = o.optString("transfer_status", "not_started"),
            transferredBytes = o.optLong("transferred_bytes", 0L),
            transferPct = o.optDouble("transfer_pct", 0.0),
            transferSpeedBps = if (o.has("transfer_speed_bps") && !o.isNull("transfer_speed_bps")) o.optDouble("transfer_speed_bps") else null,
            transferEtaS = if (o.has("transfer_eta_s") && !o.isNull("transfer_eta_s")) o.optDouble("transfer_eta_s") else null,
            artifactStaged = o.optBoolean("artifact_staged", false),
            queuedForProcessing = o.optBoolean("queued_for_processing", false),
            error = o.optString("error").takeIf { it.isNotBlank() && !o.isNull("error") },
        )
    }
}

data class RemoteArtifactInfo(
    val artifactId: Long? = null,
    val name: String,
    val sizeBytes: Long,
    val expectedFiles: List<Pair<String, String?>> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .putOpt("artifact_id", artifactId)
        .put("name", name)
        .put("size_bytes", sizeBytes)
        .put("expected_files", JSONArray().apply {
            expectedFiles.forEach { (fn, sha) ->
                put(JSONObject().put("filename", fn).putOpt("sha256", sha))
            }
        })

    companion object {
        fun parse(o: JSONObject): RemoteArtifactInfo {
            val ef = o.optJSONArray("expected_files") ?: JSONArray()
            val files = (0 until ef.length()).mapNotNull { i ->
                val it = ef.optJSONObject(i) ?: return@mapNotNull null
                it.optString("filename") to it.optString("sha256").takeIf { s -> s.isNotBlank() && !it.isNull("sha256") }
            }
            return RemoteArtifactInfo(
                artifactId = if (o.has("artifact_id") && !o.isNull("artifact_id")) o.optLong("artifact_id") else null,
                name = o.optString("name"),
                sizeBytes = o.optLong("size_bytes", 0L),
                expectedFiles = files,
            )
        }
    }
}

data class RemoteBenchmarkStats(
    val initDurationS: Double? = null,
    val downloadDurationS: Double? = null,
    val transferDurationS: Double? = null,
    val totalDurationS: Double? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .putOpt("init_duration_s", initDurationS)
        .putOpt("download_duration_s", downloadDurationS)
        .putOpt("transfer_duration_s", transferDurationS)
        .putOpt("total_duration_s", totalDurationS)

    companion object {
        fun parse(o: JSONObject?): RemoteBenchmarkStats {
            if (o == null) return RemoteBenchmarkStats()
            return RemoteBenchmarkStats(
                initDurationS = if (o.has("init_duration_s") && !o.isNull("init_duration_s")) o.optDouble("init_duration_s") else null,
                downloadDurationS = if (o.has("download_duration_s") && !o.isNull("download_duration_s")) o.optDouble("download_duration_s") else null,
                transferDurationS = if (o.has("transfer_duration_s") && !o.isNull("transfer_duration_s")) o.optDouble("transfer_duration_s") else null,
                totalDurationS = if (o.has("total_duration_s") && !o.isNull("total_duration_s")) o.optDouble("total_duration_s") else null,
            )
        }
    }
}

data class RemoteDownloadJob(
    val jobId: String,
    val owner: String,
    val repo: String,
    val defaultBranch: String = "main",
    val runId: Long? = null,
    val transferId: String? = null,
    val colabBatchId: String? = null,
    val colabJobId: String? = null,
    val urls: List<String> = emptyList(),
    val transferMode: String = "auto",
    val workflowState: RemoteWorkflowState = RemoteWorkflowState.WaitingForRunner,
    val stage: String = "initialization",
    val currentOperation: String = "Workflow queued.",
    val overallPct: Double = 0.0,
    val downloadSpeedBps: Double? = null,
    val transferSpeedBps: Double? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val transferredBytes: Long = 0L,
    val etaS: Double? = null,
    val completedCount: Int = 0,
    val activeCount: Int = 0,
    val pendingCount: Int = 0,
    val failedCount: Int = 0,
    val files: List<RemoteFileProgress> = emptyList(),
    val artifacts: List<RemoteArtifactInfo> = emptyList(),
    val artifactsCleaned: Boolean = false,
    val timeline: List<StructuredProgressEvent> = emptyList(),
    val benchmarks: RemoteBenchmarkStats = RemoteBenchmarkStats(),
    val error: String? = null,
    val lastEtag: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    val active: Boolean get() = workflowState.active

    fun mergeRunnerState(stateJson: JSONObject, etag: String? = lastEtag): RemoteDownloadJob {
        val cnt = stateJson.optJSONObject("counts")
        val fArr = stateJson.optJSONArray("files") ?: JSONArray()
        val parsedFiles = (0 until fArr.length()).mapNotNull { i -> fArr.optJSONObject(i)?.let { RemoteFileProgress.parse(it) } }
        val tArr = stateJson.optJSONArray("timeline") ?: JSONArray()
        val parsedTimeline = (0 until tArr.length()).mapNotNull { i -> tArr.optJSONObject(i)?.let { StructuredProgressEvent.parse(it) } }
        val aArr = stateJson.optJSONArray("artifacts") ?: JSONArray()
        val stagedExpected = (0 until aArr.length()).mapNotNull { i ->
            val it = aArr.optJSONObject(i) ?: return@mapNotNull null
            it.optString("filename") to it.optString("sha256").takeIf { s -> s.isNotBlank() && !it.isNull("sha256") }
        }
        val mergedArtifacts = if (artifacts.isEmpty() && stagedExpected.isNotEmpty()) {
            listOf(RemoteArtifactInfo(name = "msd-job-$jobId", sizeBytes = aArr.let { arr -> (0 until arr.length()).sumOf { arr.optJSONObject(it)?.optLong("size_bytes", 0L) ?: 0L } }, expectedFiles = stagedExpected))
        } else artifacts

        val parsedState = RemoteWorkflowState.parse(stateJson.optString("workflow_state", workflowState.wire))
        val dlCompletedStaged = parsedState == RemoteWorkflowState.DownloadCompleted && parsedFiles.any { it.artifactStaged }
        val nextState = if (dlCompletedStaged && workflowState == RemoteWorkflowState.TransferringToColab) {
            RemoteWorkflowState.TransferringToColab
        } else if (workflowState == RemoteWorkflowState.TransferCompleted) {
            RemoteWorkflowState.TransferCompleted
        } else parsedState

        return copy(
            workflowState = nextState,
            stage = stateJson.optString("stage", stage),
            currentOperation = stateJson.optString("current_operation", currentOperation),
            overallPct = stateJson.optDouble("overall_pct", overallPct),
            downloadSpeedBps = if (stateJson.has("download_speed_bps") && !stateJson.isNull("download_speed_bps")) stateJson.optDouble("download_speed_bps") else null,
            transferSpeedBps = if (stateJson.has("transfer_speed_bps") && !stateJson.isNull("transfer_speed_bps")) stateJson.optDouble("transfer_speed_bps") else null,
            downloadedBytes = stateJson.optLong("downloaded_bytes", downloadedBytes),
            totalBytes = stateJson.optLong("total_bytes", totalBytes),
            transferredBytes = stateJson.optLong("transferred_bytes", transferredBytes),
            etaS = if (stateJson.has("eta_s") && !stateJson.isNull("eta_s")) stateJson.optDouble("eta_s") else null,
            completedCount = cnt?.optInt("completed", completedCount) ?: parsedFiles.count { it.transferStatus == "completed" || it.artifactStaged },
            activeCount = cnt?.optInt("active", activeCount) ?: 0,
            pendingCount = cnt?.optInt("pending", pendingCount) ?: 0,
            failedCount = cnt?.optInt("failed", failedCount) ?: 0,
            files = if (parsedFiles.isNotEmpty()) parsedFiles else files,
            artifacts = mergedArtifacts,
            timeline = if (parsedTimeline.isNotEmpty()) parsedTimeline else timeline,
            benchmarks = RemoteBenchmarkStats.parse(stateJson.optJSONObject("benchmarks")),
            error = stateJson.optString("error").takeIf { it.isNotBlank() && !stateJson.isNull("error") } ?: error,
            lastEtag = etag,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    fun toJson(): JSONObject = JSONObject()
        .put("job_id", jobId)
        .put("owner", owner)
        .put("repo", repo)
        .put("default_branch", defaultBranch)
        .putOpt("run_id", runId)
        .putOpt("transfer_id", transferId)
        .putOpt("colab_batch_id", colabBatchId)
        .putOpt("colab_job_id", colabJobId)
        .put("urls", JSONArray(urls))
        .put("transfer_mode", transferMode)
        .put("workflow_state", workflowState.wire)
        .put("stage", stage)
        .put("current_operation", currentOperation)
        .put("overall_pct", overallPct)
        .putOpt("download_speed_bps", downloadSpeedBps)
        .putOpt("transfer_speed_bps", transferSpeedBps)
        .put("downloaded_bytes", downloadedBytes)
        .put("total_bytes", totalBytes)
        .put("transferred_bytes", transferredBytes)
        .putOpt("eta_s", etaS)
        .put("completed_count", completedCount)
        .put("active_count", activeCount)
        .put("pending_count", pendingCount)
        .put("failed_count", failedCount)
        .put("files", JSONArray().apply { files.forEach { put(it.toJson()) } })
        .put("artifacts", JSONArray().apply { artifacts.forEach { put(it.toJson()) } })
        .put("artifacts_cleaned", artifactsCleaned)
        .put("timeline", JSONArray().apply { timeline.forEach { put(it.toJson()) } })
        .put("benchmarks", benchmarks.toJson())
        .putOpt("error", error)
        .putOpt("last_etag", lastEtag)
        .put("created_at_ms", createdAtMs)
        .put("updated_at_ms", updatedAtMs)

    companion object {
        fun parse(o: JSONObject): RemoteDownloadJob {
            val uArr = o.optJSONArray("urls") ?: JSONArray()
            val urls = (0 until uArr.length()).mapNotNull { uArr.optString(it).takeIf { s -> s.isNotBlank() } }
            val fArr = o.optJSONArray("files") ?: JSONArray()
            val files = (0 until fArr.length()).mapNotNull { fArr.optJSONObject(it)?.let { RemoteFileProgress.parse(it) } }
            val aArr = o.optJSONArray("artifacts") ?: JSONArray()
            val arts = (0 until aArr.length()).mapNotNull { aArr.optJSONObject(it)?.let { RemoteArtifactInfo.parse(it) } }
            val tArr = o.optJSONArray("timeline") ?: JSONArray()
            val timeline = (0 until tArr.length()).mapNotNull { tArr.optJSONObject(it)?.let { StructuredProgressEvent.parse(it) } }
            return RemoteDownloadJob(
                jobId = o.optString("job_id"),
                owner = o.optString("owner"),
                repo = o.optString("repo"),
                defaultBranch = o.optString("default_branch", "main"),
                runId = if (o.has("run_id") && !o.isNull("run_id")) o.optLong("run_id") else null,
                transferId = o.optString("transfer_id").takeIf { it.isNotBlank() && !o.isNull("transfer_id") },
                colabBatchId = o.optString("colab_batch_id").takeIf { it.isNotBlank() && !o.isNull("colab_batch_id") },
                colabJobId = o.optString("colab_job_id").takeIf { it.isNotBlank() && !o.isNull("colab_job_id") },
                urls = urls,
                transferMode = o.optString("transfer_mode", "auto"),
                workflowState = RemoteWorkflowState.parse(o.optString("workflow_state")),
                stage = o.optString("stage", "initialization"),
                currentOperation = o.optString("current_operation", "Workflow queued."),
                overallPct = o.optDouble("overall_pct", 0.0),
                downloadSpeedBps = if (o.has("download_speed_bps") && !o.isNull("download_speed_bps")) o.optDouble("download_speed_bps") else null,
                transferSpeedBps = if (o.has("transfer_speed_bps") && !o.isNull("transfer_speed_bps")) o.optDouble("transfer_speed_bps") else null,
                downloadedBytes = o.optLong("downloaded_bytes", 0L),
                totalBytes = o.optLong("total_bytes", 0L),
                transferredBytes = o.optLong("transferred_bytes", 0L),
                etaS = if (o.has("eta_s") && !o.isNull("eta_s")) o.optDouble("eta_s") else null,
                completedCount = o.optInt("completed_count", 0),
                activeCount = o.optInt("active_count", 0),
                pendingCount = o.optInt("pending_count", 0),
                failedCount = o.optInt("failed_count", 0),
                files = files,
                artifacts = arts,
                artifactsCleaned = o.optBoolean("artifacts_cleaned", false),
                timeline = timeline,
                benchmarks = RemoteBenchmarkStats.parse(o.optJSONObject("benchmarks")),
                error = o.optString("error").takeIf { it.isNotBlank() && !o.isNull("error") },
                lastEtag = o.optString("last_etag").takeIf { it.isNotBlank() && !o.isNull("last_etag") },
                createdAtMs = o.optLong("created_at_ms", System.currentTimeMillis()),
                updatedAtMs = o.optLong("updated_at_ms", System.currentTimeMillis()),
            )
        }
    }
}
