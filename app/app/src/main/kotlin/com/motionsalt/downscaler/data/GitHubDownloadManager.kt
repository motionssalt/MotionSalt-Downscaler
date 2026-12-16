package com.motionsalt.downscaler.data

import android.content.Context
import com.motionsalt.core.DownloadBackend
import com.motionsalt.core.GitHubApiException
import com.motionsalt.core.GitHubClient
import com.motionsalt.core.GitHubConnectionStatus
import com.motionsalt.core.GitHubConnectionSummary
import com.motionsalt.core.GitHubPollResult
import com.motionsalt.core.Pairing
import com.motionsalt.core.ProcessPlan
import com.motionsalt.core.isMagnetUri
import com.motionsalt.core.isTorrentUrl
import com.motionsalt.core.Redaction
import com.motionsalt.core.RemoteArtifactInfo
import com.motionsalt.core.RemoteDownloadJob
import com.motionsalt.core.RemoteFileProgress
import com.motionsalt.core.RemoteWorkflowState
import com.motionsalt.core.StructuredProgressEvent
import com.motionsalt.downscaler.Api
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job as CoJob
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object GitHubDownloadManager {
    private lateinit var appContext: Context
    private lateinit var prefs: AppPrefs
    private lateinit var credStore: SecureCredentialStore
    private val client = GitHubClient()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pollJob: CoJob? = null

    private val _connection = MutableStateFlow(GitHubConnectionSummary())
    val connection: StateFlow<GitHubConnectionSummary> = _connection

    private val _selectedBackend = MutableStateFlow(DownloadBackend.Colab)
    val selectedBackend: StateFlow<DownloadBackend> = _selectedBackend

    private val _remoteJobs = MutableStateFlow<List<RemoteDownloadJob>>(emptyList())
    val remoteJobs: StateFlow<List<RemoteDownloadJob>> = _remoteJobs

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    fun init(context: Context, appPrefs: AppPrefs) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        prefs = appPrefs
        credStore = SecureCredentialStore(appContext)
        _selectedBackend.value = prefs.downloadBackend

        val loaded = GitHubConnectionSummary.fromJson(prefs.githubConnectionJson)
        val hasPat = credStore.hasPat()
        _connection.value = if (loaded.isConnected && !hasPat) {
            GitHubConnectionSummary(repoName = prefs.githubRepoName)
        } else if (loaded.repoName.isBlank()) {
            loaded.copy(repoName = prefs.githubRepoName)
        } else {
            loaded
        }
        _remoteJobs.value = loadSavedJobs()
        ensurePollingIfNeeded()
    }

    fun selectBackend(backend: DownloadBackend) {
        _selectedBackend.value = backend
        if (::prefs.isInitialized) prefs.downloadBackend = backend
    }

    fun clearError() {
        _error.value = null
    }

    private fun loadSavedJobs(): List<RemoteDownloadJob> {
        val raw = prefs.remoteJobsJson ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { RemoteDownloadJob.parse(it) } }
        }.getOrDefault(emptyList())
    }

    private fun saveJobs(jobs: List<RemoteDownloadJob>) {
        _remoteJobs.value = jobs
        if (::prefs.isInitialized) {
            val trimmed = jobs.take(25)
            prefs.remoteJobsJson = JSONArray().apply { trimmed.forEach { put(it.toJson()) } }.toString()
        }
    }

    private fun updateJob(jobId: String, transform: (RemoteDownloadJob) -> RemoteDownloadJob) {
        val cur = _remoteJobs.value
        val next = cur.map { if (it.jobId == jobId) transform(it) else it }
        saveJobs(next)
    }

    private fun readAsset(path: String): String =
        appContext.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }

    fun connectAndVerify(patInput: String?, repoNameInput: String) {
        if (!::appContext.isInitialized) return
        val repoName = repoNameInput.trim().ifBlank { GitHubConnectionSummary.DEFAULT_REPO_NAME }
        prefs.githubRepoName = repoName
        scope.launch {
            val effectivePat = patInput?.trim()?.takeIf { it.isNotBlank() } ?: credStore.loadPat().orEmpty()
            if (effectivePat.isBlank()) {
                _connection.value = _connection.value.copy(
                    status = GitHubConnectionStatus.AuthError,
                    repoName = repoName,
                    errorMessage = "Enter a GitHub Personal Access Token.",
                )
                return@launch
            }
            _busy.value = true
            _error.value = null
            _connection.value = _connection.value.copy(status = GitHubConnectionStatus.Verifying, repoName = repoName, errorMessage = null)
            try {
                val summary = withContext(Dispatchers.IO) {
                    val wf = readAsset("github/msd-remote-download.yml")
                    val py = readAsset("github/msd_gh_downloader.py")
                    client.connectAndPrepareRepo(effectivePat, repoName, wf, py)
                }
                if (summary.status == GitHubConnectionStatus.Connected) {
                    withContext(Dispatchers.IO) { credStore.savePat(effectivePat) }
                    prefs.githubConnectionJson = summary.toJson().toString()
                    SessionRepository.state.value.pairing?.let { pair ->
                        pushConfigToColabSuspend(pair, effectivePat, summary)
                    }
                } else {
                    prefs.githubConnectionJson = summary.toJson().toString()
                }
                _connection.value = summary
            } catch (e: GitHubApiException) {
                val safeMsg = Redaction.redactSecrets(e.message ?: "Verification failed", listOf(effectivePat))
                val nextStatus = when {
                    e.isAuthError -> GitHubConnectionStatus.AuthError
                    e.isPermissionError -> GitHubConnectionStatus.PermissionError
                    else -> GitHubConnectionStatus.Error
                }
                val fail = _connection.value.copy(status = nextStatus, repoName = repoName, errorMessage = safeMsg)
                _connection.value = fail
                prefs.githubConnectionJson = fail.toJson().toString()
            } catch (e: Exception) {
                val safeMsg = Redaction.redactSecrets(e.message ?: "Unexpected verification error", listOf(effectivePat))
                val fail = _connection.value.copy(status = GitHubConnectionStatus.Error, repoName = repoName, errorMessage = safeMsg)
                _connection.value = fail
                prefs.githubConnectionJson = fail.toJson().toString()
            } finally {
                _busy.value = false
            }
        }
    }

    fun syncConfigToColab(pair: Pairing) {
        if (!::appContext.isInitialized) return
        val conn = _connection.value
        val pat = credStore.loadPat()
        if (!conn.isConnected || pat.isNullOrBlank()) return
        scope.launch {
            pushConfigToColabSuspend(pair, pat, conn)
        }
    }

    private suspend fun pushConfigToColabSuspend(pair: Pairing, pat: String, conn: GitHubConnectionSummary): Boolean {
        val owner = conn.username ?: return false
        val repo = conn.repoName.takeIf { it.isNotBlank() } ?: return false
        val body = JSONObject()
            .put("pat", pat)
            .put("owner", owner)
            .put("repo", repo)
            .put("default_branch", conn.defaultBranch)
        return runCatching {
            withContext(Dispatchers.IO) { Api.call(pair, "/github/configure", "POST", body) }
            true
        }.getOrDefault(false)
    }

    fun disconnect() {
        val repoName = prefs.githubRepoName
        SessionRepository.state.value.pairing?.let { pair ->
            scope.launch { runCatching { withContext(Dispatchers.IO) { Api.call(pair, "/github/configure", "DELETE") } } }
        }
        credStore.clearPat()
        val blank = GitHubConnectionSummary(status = GitHubConnectionStatus.Disconnected, repoName = repoName)
        _connection.value = blank
        prefs.githubConnectionJson = blank.toJson().toString()
        _error.value = null
        // Note: Do NOT silently flip prefs.downloadBackend! User sees explicit warning/choice if GitHub was selected.
    }

    fun submitTorrentSelection(tid: String, fileIndices: List<Int>, plan: ProcessPlan) {
        if (!::appContext.isInitialized || _busy.value) return
        val pair = SessionRepository.state.value.pairing
        val conn = _connection.value
        val pat = credStore.loadPat()
        val owner = conn.username
        if (pair == null || !conn.isConnected || pat.isNullOrBlank() || owner.isNullOrBlank()) {
            _error.value = "GitHub torrent downloads require a paired Colab session and a verified GitHub connection. No Colab download was started."
            return
        }
        scope.launch {
            _busy.value = true
            _error.value = null
            try {
                check(pushConfigToColabSuspend(pair, pat, conn)) { "Could not connect the paired backend to GitHub Actions." }
                val req = JSONObject()
                    .put("colab_url", pair.url)
                    .put("file_indices", JSONArray(fileIndices))
                if (plan.autoProcess) {
                    req.put("auto_process", plan.toAutoProcessJson(SessionRepository.state.value.setup?.capabilities?.nvenc == true))
                }
                val resp = withContext(Dispatchers.IO) {
                    Api.call(pair, "/inputs/torrent/$tid/github-select", "POST", req)
                }
                fun field(name: String) = resp.optString(name).takeUnless { it.isBlank() || resp.isNull(name) }
                val id = resp.getString("job_id")
                val remote = RemoteDownloadJob(
                    jobId = id,
                    owner = owner,
                    repo = conn.repoName,
                    defaultBranch = conn.defaultBranch,
                    runId = field("run_id")?.toLongOrNull(),
                    transferId = field("transfer_id"),
                    colabBatchId = field("batch_id"),
                    colabJobId = field("colab_job_id"),
                    urls = emptyList(),
                    transferMode = "direct_colab",
                    workflowState = RemoteWorkflowState.WaitingForRunner,
                    currentOperation = "Torrent selection sent to GitHub Actions. Waiting for runner.",
                    pendingCount = fileIndices.size,
                )
                saveJobs(listOf(remote) + _remoteJobs.value.filterNot { it.jobId == id })
                ensurePollingIfNeeded()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = Redaction.redactSecrets(e.message ?: "GitHub torrent dispatch failed.", listOf(pat))
                _error.value = "$msg No fallback to Colab. If the runner or paired backend is outdated, update both and re-verify GitHub in Settings."
            } finally {
                _busy.value = false
                SessionRepository.kick()
            }
        }
    }

    fun submitRemoteJob(
        urls: List<String>,
        plan: ProcessPlan,
        connections: Int = 4,
        onDispatched: (() -> Unit)? = null,
    ) {
        val conn = _connection.value
        val pat = credStore.loadPat()
        if (!conn.isConnected || pat.isNullOrBlank() || conn.username.isNullOrBlank() || conn.repoFullName.isNullOrBlank()) {
            _error.value = "GitHub is not connected. Add and verify your PAT in Settings first."
            return
        }
        val cleanUrls = urls.map { it.trim() }.filter { it.isNotBlank() }
        if (cleanUrls.isEmpty()) {
            _error.value = "Paste at least one HTTP(S) or Google Drive link."
            return
        }
        val magnets = cleanUrls.filter { isMagnetUri(it) }
        if (magnets.isNotEmpty()) {
            if (cleanUrls.size == 1 && SessionRepository.state.value.pairing != null) {
                SessionRepository.submitMagnet(magnets.first(), 60.0)
                onDispatched?.invoke()
                return
            }
            _error.value = "Magnet links must be inspected first so you can select videos before downloading. Open the Magnet tab to list files and select videos."
            return
        }
        if (cleanUrls.any { isTorrentUrl(it) }) {
            _error.value = ".torrent files must be inspected first so you can select videos before downloading. Open the .torrent tab."
            return
        }
        scope.launch {
            _busy.value = true
            _error.value = null
            val jobId = "gh_" + UUID.randomUUID().toString().replace("-", "").take(10)
            try {
                val pair = SessionRepository.state.value.pairing
                val owner = conn.username!!
                val repo = conn.repoName

                // Preferred path: let Colab communicate directly with GitHub Actions using the PAT in RAM.
                if (pair != null && pushConfigToColabSuspend(pair, pat, conn)) {
                    val req = JSONObject()
                        .put("job_id", jobId)
                        .put("urls", JSONArray().apply { cleanUrls.forEach { put(it) } })
                        .put("colab_url", pair.url)
                        .put("transfer_mode", "auto")
                        .put("connections", connections)
                    if (plan.autoProcess) {
                        req.put("auto_process", plan.toAutoProcessJson(SessionRepository.state.value.setup?.capabilities?.nvenc ?: false))
                    }
                    val resp = withContext(Dispatchers.IO) {
                        runCatching { Api.call(pair, "/github/dispatch", "POST", req) }.getOrNull()
                    }
                    if (resp != null) {
                        val runId = if (resp.has("run_id") && !resp.isNull("run_id")) resp.optLong("run_id") else null
                        val transferId = resp.optString("transfer_id").takeIf { it.isNotBlank() && !resp.isNull("transfer_id") }
                        val colabBatchId = resp.optString("batch_id").takeIf { it.isNotBlank() && !resp.isNull("batch_id") }
                        val colabJobId = resp.optString("colab_job_id").takeIf { it.isNotBlank() && !resp.isNull("colab_job_id") }
                        val queuedEvent = StructuredProgressEvent(
                            jobId = jobId,
                            eventId = "queued_" + jobId,
                            timestamp = java.time.Instant.now().toString(),
                            stage = "initialization",
                            operation = "Colab dispatched GitHub Actions workflow — waiting for runner.",
                            status = "in_progress",
                        )
                        val initialFiles = cleanUrls.mapIndexed { idx, u ->
                            RemoteFileProgress(
                                index = idx,
                                filename = u.substringAfterLast('/').substringBefore('?').ifBlank { "file_${idx + 1}.bin" },
                                relPath = u.substringAfterLast('/').substringBefore('?').ifBlank { "file_${idx + 1}.bin" },
                                url = u,
                            )
                        }
                        val newJob = RemoteDownloadJob(
                            jobId = jobId,
                            owner = owner,
                            repo = repo,
                            defaultBranch = conn.defaultBranch,
                            runId = runId,
                            transferId = transferId,
                            colabBatchId = colabBatchId,
                            colabJobId = colabJobId,
                            urls = cleanUrls,
                            transferMode = resp.optString("transfer_mode", "auto"),
                            workflowState = RemoteWorkflowState.WaitingForRunner,
                            currentOperation = "Colab dispatched GitHub Actions workflow — waiting for runner.",
                            pendingCount = cleanUrls.size,
                            files = initialFiles,
                            timeline = listOf(queuedEvent),
                        )
                        saveJobs(listOf(newJob) + _remoteJobs.value.filterNot { it.jobId == jobId })
                        ensurePollingIfNeeded()
                        SessionRepository.kick()
                        onDispatched?.invoke()
                        return@launch
                    }
                }

                // Fallback path when Colab is offline or running an older backend without /github/dispatch.
                var transferId: String? = null
                var transferToken: String? = null
                var colabBatchId: String? = null
                var colabJobId: String? = null
                if (pair != null && plan.autoProcess) {
                    val req = JSONObject()
                        .put("remote_job_id", jobId)
                        .put("expected_files", cleanUrls.size)
                        .put("source_type", "github_actions")
                        .put("auto_process", plan.toAutoProcessJson(SessionRepository.state.value.setup?.capabilities?.nvenc ?: false))
                    val sess = runCatching { Api.call(pair, "/transfers/sessions", "POST", req) }.getOrNull()
                    if (sess != null) {
                        transferId = sess.optString("id").takeIf { it.isNotBlank() }
                        transferToken = sess.optString("transfer_token").takeIf { it.isNotBlank() }
                        colabBatchId = sess.optString("batch_id").takeIf { it.isNotBlank() }
                        colabJobId = sess.optString("job_id").takeIf { it.isNotBlank() }
                    }
                } else if (pair != null) {
                    val req = JSONObject()
                        .put("remote_job_id", jobId)
                        .put("expected_files", cleanUrls.size)
                        .put("source_type", "github_actions")
                    val sess = runCatching { Api.call(pair, "/transfers/sessions", "POST", req) }.getOrNull()
                    if (sess != null) {
                        transferId = sess.optString("id").takeIf { it.isNotBlank() }
                        transferToken = sess.optString("transfer_token").takeIf { it.isNotBlank() }
                        colabBatchId = sess.optString("batch_id").takeIf { it.isNotBlank() }
                    }
                }
                val runId = withContext(Dispatchers.IO) {
                    client.triggerDownloadWorkflow(
                        pat = pat,
                        owner = owner,
                        repo = repo,
                        defaultBranch = conn.defaultBranch,
                        jobId = jobId,
                        urls = cleanUrls,
                        transferId = transferId,
                        colabUrl = pair?.url,
                        transferToken = transferToken,
                        transferMode = if (pair != null) "auto" else "artifact",
                        connections = connections,
                    )
                }
                val queuedEvent = StructuredProgressEvent(
                    jobId = jobId,
                    eventId = "queued_" + jobId,
                    timestamp = java.time.Instant.now().toString(),
                    stage = "initialization",
                    operation = "Workflow queued — waiting for GitHub runner.",
                    status = "in_progress",
                )
                val initialFiles = cleanUrls.mapIndexed { idx, u ->
                    RemoteFileProgress(
                        index = idx,
                        filename = u.substringAfterLast('/').substringBefore('?').ifBlank { "file_${idx + 1}.bin" },
                        relPath = u.substringAfterLast('/').substringBefore('?').ifBlank { "file_${idx + 1}.bin" },
                        url = u,
                    )
                }
                val newJob = RemoteDownloadJob(
                    jobId = jobId,
                    owner = owner,
                    repo = repo,
                    defaultBranch = conn.defaultBranch,
                    runId = runId,
                    transferId = transferId,
                    colabBatchId = colabBatchId,
                    colabJobId = colabJobId,
                    urls = cleanUrls,
                    transferMode = if (pair != null) "auto" else "artifact",
                    workflowState = RemoteWorkflowState.WaitingForRunner,
                    currentOperation = "Workflow queued — waiting for GitHub runner.",
                    pendingCount = cleanUrls.size,
                    files = initialFiles,
                    timeline = listOf(queuedEvent),
                )
                saveJobs(listOf(newJob) + _remoteJobs.value.filterNot { it.jobId == jobId })
                ensurePollingIfNeeded()
                SessionRepository.kick()
                onDispatched?.invoke()
            } catch (e: Exception) {
                _error.value = Redaction.redactSecrets(e.message ?: "Failed to start GitHub download job", listOf(pat))
            } finally {
                _busy.value = false
            }
        }
    }

    fun refreshNow() {
        scope.launch { pollActiveJobsOnce() }
    }

    fun cancelRemoteJob(jobId: String) {
        val job = _remoteJobs.value.firstOrNull { it.jobId == jobId } ?: return
        val pat = credStore.loadPat()
        scope.launch {
            withContext(Dispatchers.IO) {
                val pair = SessionRepository.state.value.pairing
                val cancelledOnColab = pair != null && runCatching {
                    Api.call(pair, "/github/cancel/$jobId", "POST")
                    true
                }.getOrDefault(false)
                if (!cancelledOnColab) {
                    val rid = job.runId
                    if (pat != null && rid != null) {
                        runCatching { client.cancelWorkflowRun(pat, job.owner, job.repo, rid) }
                    }
                    val tid = job.transferId
                    if (pair != null && tid != null) {
                        runCatching { Api.call(pair, "/transfers/$tid/cancel", "POST") }
                    }
                }
            }
            updateJob(jobId) {
                it.copy(
                    workflowState = RemoteWorkflowState.Cancelled,
                    currentOperation = "Cancelled by user.",
                    updatedAtMs = System.currentTimeMillis(),
                )
            }
        }
    }

    fun retryRemoteJob(jobId: String, plan: ProcessPlan) {
        val job = _remoteJobs.value.firstOrNull { it.jobId == jobId } ?: return
        val remainingUrls = job.files
            .filter { it.transferStatus != "completed" && !it.artifactStaged }
            .map { it.url }
            .ifEmpty { job.urls }
        submitRemoteJob(remainingUrls, plan)
    }

    fun handOffArtifactsToColab(jobId: String, plan: ProcessPlan) {
        val job = _remoteJobs.value.firstOrNull { it.jobId == jobId } ?: return
        val pat = credStore.loadPat()
        val pair = SessionRepository.state.value.pairing
        if (pat.isNullOrBlank() || pair == null) {
            _error.value = if (pair == null) "Connect to Google Colab first to transfer staged artifacts." else "GitHub PAT is missing."
            return
        }
        scope.launch {
            _busy.value = true
            _error.value = null
            try {
                updateJob(jobId) { it.copy(workflowState = RemoteWorkflowState.TransferringToColab, currentOperation = "Resolving temporary artifact transfer link…") }
                val artifacts = withContext(Dispatchers.IO) { client.listArtifacts(pat, job.owner, job.repo, job.runId) }
                    .filter { !it.expired && it.name == "msd-job-${job.jobId}" }
                if (artifacts.isEmpty()) {
                    _error.value = "No temporary artifact found for job ${job.jobId} (it may have expired or already been cleaned up)."
                    return@launch
                }
                val targetArt = artifacts.first()
                // Resolve ONLY the temporary Azure Blob SAS URL using the PAT locally; NEVER send PAT to Colab!
                val sasUrl = withContext(Dispatchers.IO) { client.resolveArtifactDownloadUrl(pat, job.owner, job.repo, targetArt.id) }

                val reqSess = JSONObject()
                    .put("remote_job_id", job.jobId)
                    .put("expected_files", job.urls.size)
                    .put("source_type", "github_actions")
                if (plan.autoProcess) {
                    reqSess.put("auto_process", plan.toAutoProcessJson(SessionRepository.state.value.setup?.capabilities?.nvenc ?: false))
                }
                val sess = Api.call(pair, "/transfers/sessions", "POST", reqSess)
                val tid = sess.getString("id")
                val batchId = sess.optString("batch_id").takeIf { it.isNotBlank() }
                val colabJobId = sess.optString("job_id").takeIf { it.isNotBlank() }

                val expectedArr = JSONArray().apply {
                    job.files.forEach { f ->
                        put(JSONObject().put("filename", f.filename).putOpt("sha256", f.sha256))
                    }
                }
                Api.call(pair, "/transfers/$tid/pull-artifact", "POST", JSONObject().put("url", sasUrl).put("expected_files", expectedArr))
                updateJob(jobId) {
                    it.copy(
                        transferId = tid,
                        colabBatchId = batchId,
                        colabJobId = colabJobId,
                        workflowState = RemoteWorkflowState.TransferringToColab,
                        currentOperation = "Transferring staged artifact to Colab…",
                        artifacts = listOf(RemoteArtifactInfo(targetArt.id, targetArt.name, targetArt.sizeBytes)),
                    )
                }
                SessionRepository.kick()
                ensurePollingIfNeeded()
            } catch (e: Exception) {
                _error.value = Redaction.redactSecrets(e.message ?: "Artifact transfer failed", listOf(pat))
                updateJob(jobId) { it.copy(workflowState = RemoteWorkflowState.Failed, error = _error.value) }
            } finally {
                _busy.value = false
            }
        }
    }

    fun cleanupJobArtifacts(jobId: String) {
        val job = _remoteJobs.value.firstOrNull { it.jobId == jobId } ?: return
        val pat = credStore.loadPat() ?: return
        scope.launch {
            withContext(Dispatchers.IO) {
                val arts = runCatching { client.listArtifacts(pat, job.owner, job.repo, job.runId) }.getOrDefault(emptyList())
                arts.filter { it.name.contains(jobId) }.forEach { a ->
                    runCatching { client.deleteArtifact(pat, job.owner, job.repo, a.id) }
                }
                runCatching { client.deleteStateBranch(pat, job.owner, job.repo, jobId) }
            }
            updateJob(jobId) { it.copy(artifactsCleaned = true) }
        }
    }

    fun syncFromColabTransfers(transfers: List<JSONObject>) {
        if (transfers.isEmpty()) return
        val byTid = transfers.associateBy { it.optString("id") }
        var changed = false
        val updated = _remoteJobs.value.map { job ->
            val t = job.transferId?.let { byTid[it] } ?: return@map job
            val state = t.optString("state")
            val wf = t.optString("workflow_state")
            val mappedState = when {
                state == "completed" || wf == "transfer_completed" -> RemoteWorkflowState.TransferCompleted
                state == "cancelled" || wf == "cancelled" -> RemoteWorkflowState.Cancelled
                state == "failed" || wf == "failed" -> RemoteWorkflowState.Failed
                wf.isNotBlank() -> RemoteWorkflowState.parse(wf)
                else -> job.workflowState
            }
            val next = if (wf.isNotBlank() && t.optJSONArray("files")?.length() ?: 0 > 0) {
                job.mergeRunnerState(t).copy(
                    workflowState = mappedState,
                    colabJobId = t.optString("job_id").takeIf { it.isNotBlank() } ?: job.colabJobId,
                    colabBatchId = t.optString("batch_id").takeIf { it.isNotBlank() } ?: job.colabBatchId,
                )
            } else {
                job.copy(
                    workflowState = mappedState,
                    currentOperation = t.optString("current_operation").ifBlank { job.currentOperation },
                    overallPct = t.optDouble("overall_pct", job.overallPct),
                    transferSpeedBps = if (t.has("transfer_speed_bps") && !t.isNull("transfer_speed_bps")) t.optDouble("transfer_speed_bps") else job.transferSpeedBps,
                    transferredBytes = t.optLong("transferred_bytes", job.transferredBytes),
                    colabJobId = t.optString("job_id").takeIf { it.isNotBlank() } ?: job.colabJobId,
                    colabBatchId = t.optString("batch_id").takeIf { it.isNotBlank() } ?: job.colabBatchId,
                    error = t.optString("error").takeIf { it.isNotBlank() && !t.isNull("error") } ?: job.error,
                )
            }
            if (next != job) changed = true
            next
        }
        if (changed) {
            saveJobs(updated)
            // Automatically clean up ephemeral GitHub artifacts once Colab verifies completion
            val pat = credStore.loadPat()
            if (pat != null) {
                updated.filter { it.workflowState == RemoteWorkflowState.TransferCompleted && !it.artifactsCleaned && it.artifacts.isNotEmpty() }
                    .forEach { cleanupJobArtifacts(it.jobId) }
            }
        }
    }

    private fun ensurePollingIfNeeded() {
        if (pollJob?.isActive == true) return
        if (_remoteJobs.value.none { it.active }) return
        pollJob = scope.launch {
            while (isActive) {
                if (_remoteJobs.value.none { it.active }) break
                pollActiveJobsOnce()
                delay(4000)
            }
        }
    }

    private suspend fun pollActiveJobsOnce() {
        val pat = credStore.loadPat() ?: return
        val activeJobs = _remoteJobs.value.filter { it.active }
        for (job in activeJobs) {
            try {
                val res = withContext(Dispatchers.IO) {
                    client.pollJobProgress(pat, job.owner, job.repo, job.jobId, job.runId, job.lastEtag)
                }
                when (res) {
                    is GitHubPollResult.NotModified -> Unit
                    is GitHubPollResult.StateUpdated -> {
                        var merged = job.mergeRunnerState(res.state, res.etag)
                        if (merged.workflowState == RemoteWorkflowState.DownloadCompleted && !merged.artifactsCleaned) {
                            val arts = withContext(Dispatchers.IO) {
                                runCatching { client.listArtifacts(pat, job.owner, job.repo, job.runId) }.getOrDefault(emptyList())
                            }.filter { it.name.contains(job.jobId) }
                            if (arts.isNotEmpty()) {
                                merged = merged.copy(artifacts = arts.map { a ->
                                    RemoteArtifactInfo(a.id, a.name, a.sizeBytes)
                                })
                            }
                        }
                        updateJob(job.jobId) { merged }
                    }
                    is GitHubPollResult.RunnerStatusOnly -> {
                        updateJob(job.jobId) {
                            it.copy(
                                workflowState = res.workflowState,
                                currentOperation = res.operation,
                                error = res.error ?: it.error,
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        }
                    }
                }
            } catch (e: GitHubApiException) {
                if (e.isAuthError) {
                    updateJob(job.jobId) {
                        it.copy(workflowState = RemoteWorkflowState.Failed, error = "GitHub PAT was rejected while polling job.")
                    }
                }
            } catch (_: Exception) {
            }
        }
    }
}
