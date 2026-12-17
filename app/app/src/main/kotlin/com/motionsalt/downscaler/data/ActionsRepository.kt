package com.motionsalt.downscaler.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.motionsalt.core.ActionsConnection
import com.motionsalt.core.ActionsDefaults
import com.motionsalt.core.ActionsFormat
import com.motionsalt.core.DownloadItem
import com.motionsalt.core.DownloadItemState
import com.motionsalt.core.GitHubApiException
import com.motionsalt.core.GitHubClient
import com.motionsalt.core.JobConfig
import com.motionsalt.core.JobRecord
import com.motionsalt.core.LocalLogEntry
import com.motionsalt.core.BulkDeleteReport
import com.motionsalt.core.ParsedTorrent
import com.motionsalt.core.ProjectDeleteOutcome
import com.motionsalt.core.Redaction
import com.motionsalt.core.JobResultSelectionState
import com.motionsalt.core.ReleaseAsset
import com.motionsalt.core.ResultTarget
import com.motionsalt.core.SelectableResult
import com.motionsalt.core.SplitManifest
import com.motionsalt.core.SplitPackage
import com.motionsalt.core.SplitStorage
import com.motionsalt.core.StagedTorrentSource
import com.motionsalt.core.StoreSecretState
import com.motionsalt.core.TorrentParser
import com.motionsalt.core.dl.DownloadControlHandle
import com.motionsalt.core.dl.DownloadMetadata
import com.motionsalt.core.dl.LinkUpdate
import com.motionsalt.core.dl.DownloadMetadataStore
import com.motionsalt.core.dl.DownloadOutcome
import com.motionsalt.core.dl.DownloadStatus
import com.motionsalt.core.dl.DownloadSourceKind
import com.motionsalt.core.dl.HttpClientFactory
import com.motionsalt.core.dl.IntegrityVerifier
import com.motionsalt.core.dl.LinkChangedException
import com.motionsalt.core.dl.LinkExpiredException
import com.motionsalt.core.dl.LinkProber
import com.motionsalt.core.dl.SegmentedDownloader
import com.motionsalt.downscaler.MainActivity
import com.motionsalt.downscaler.R
import com.motionsalt.downscaler.dl.Destinations
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import com.motionsalt.downscaler.dl.DownloadHost
import com.motionsalt.downscaler.dl.DownloadNotifications
import com.motionsalt.downscaler.dl.SavedFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ActionsUiState(
    val initialized: Boolean = false,
    val hasPat: Boolean = false,
    val connection: ActionsConnection? = null,
    val connecting: Boolean = false,
    val connectionError: String? = null,
    val jobs: List<JobRecord> = emptyList(),
    val selectedJobId: String? = null,
    val downloads: List<DownloadItem> = emptyList(),
    val logs: List<LocalLogEntry> = emptyList(),
    val offline: Boolean = false,
    val syncing: Boolean = false,
    val submitting: Boolean = false,
    val notice: String? = null,
    val jobConfig: JobConfig = JobConfig(),
    val autoDownloadFinished: Boolean = false,
    val downloadConnections: Int = DownloadMetadata.DEFAULT_CONNECTIONS,
    val storageWarnGb: Int = ActionsDefaults.DEFAULT_STORAGE_WARN_GB,
    val activeInspectJobId: String? = null,
    val bulkDeleting: Boolean = false,
    val bulkDeleteReport: BulkDeleteReport? = null,
) {
    val isConnected: Boolean get() = hasPat && connection != null
    val selectedJob: JobRecord? get() = selectedJobId?.let { id -> jobs.firstOrNull { it.jobId == id } }
    val activeJobsCount: Int get() = jobs.count { it.isActive && !it.isInspect }
    val activeDownloadsCount: Int get() = downloads.count { it.state == DownloadItemState.Downloading || it.state == DownloadItemState.Queued || it.state == DownloadItemState.WaitingForNetwork }
    val activeInspectJob: JobRecord? get() = activeInspectJobId?.let { id -> jobs.firstOrNull { it.jobId == id } }
}

private data class PendingSubmission(val jobId: String, val manifestHash: String)

private data class PendingLinkUpdate(
    val itemId: String,
    val newUrl: String? = null,
    val newJob: JobRecord? = null,
    val newAsset: ReleaseAsset? = null,
    val reason: String,
)

object ActionsRepository {
    const val CHANNEL_ALERTS = "msd_alerts"
    const val EXTRA_OPEN_DOWNLOADS = "open_downloads"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var appContext: Context? = null
    lateinit var prefs: AppPrefs
        private set
    private lateinit var creds: SecureCredentialStore
    private var client: GitHubClient = GitHubClient()
    private val dlApiClient by lazy { HttpClientFactory.createApiClient() }
    private val dlTransferClient by lazy { HttpClientFactory.createTransferClient(maxConnections = DownloadMetadata.MAX_CONNECTIONS) }
    private lateinit var metadataStore: DownloadMetadataStore
    private val activeControlHandles = ConcurrentHashMap<String, DownloadControlHandle>()
    private val pendingLinkUpdates = ConcurrentHashMap<String, PendingLinkUpdate>()
    private var networkCallbackRegistered = false
    private var pollJob: Job? = null
    private val queueLock = Any()
    private val nextQueueSeq = AtomicLong(0L)
    private val activeDownloadJobs = ConcurrentHashMap<String, Pair<Job, AtomicBoolean>>()
    private val autoQueuedAssets = ConcurrentHashMap.newKeySet<String>()
    private var pendingSubmission: PendingSubmission? = null

    private val _state = MutableStateFlow(ActionsUiState())
    val state: StateFlow<ActionsUiState> = _state.asStateFlow()

    @Synchronized
    fun init(
        context: Context,
        customClient: GitHubClient? = null,
        keyProvider: KeyProvider? = null,
    ) {
        val ctx = context.applicationContext
        if (appContext != null && customClient == null && keyProvider == null) return
        appContext = ctx
        if (customClient != null) client = customClient
        prefs = AppPrefs(ctx)
        metadataStore = DownloadMetadataStore(File(ctx.filesDir, "dl_store"))
        creds = if (keyProvider != null) {
            SecureCredentialStore(ctx.getSharedPreferences("msd_secure_creds", Context.MODE_PRIVATE), keyProvider)
        } else {
            SecureCredentialStore(ctx)
        }
        ensureNotificationChannel(ctx)
        startNotificationSupervisor()

        val hasPat = creds.hasPat()
        val conn = if (hasPat) prefs.connection else null
        val cachedJobs = if (conn != null) prefs.loadJobsCache().sortedByDescending { it.createdAtMs } else emptyList()
        val allMeta = metadataStore.loadAll()
        val metaById = allMeta.associateBy { it.id }
        val seenIds = HashSet<String>()
        val reconciled = prefs.loadDownloadsCache().map { item ->
            seenIds += item.id
            val meta = metaById[item.id]
            val base = if (item.state == DownloadItemState.Downloading) {
                item.copy(state = DownloadItemState.Paused, speedBps = 0L, activeConnections = 0)
            } else item
            if (meta != null) {
                val restoredState = when (meta.status) {
                    DownloadStatus.Downloading, DownloadStatus.Paused -> DownloadItemState.Paused
                    DownloadStatus.WaitingForNetwork -> DownloadItemState.WaitingForNetwork
                    DownloadStatus.LinkExpired -> DownloadItemState.LinkExpired
                    DownloadStatus.Queued -> DownloadItemState.Queued
                    DownloadStatus.Done -> DownloadItemState.Done
                    DownloadStatus.Failed -> DownloadItemState.Failed
                    DownloadStatus.Cancelled -> DownloadItemState.Cancelled
                }
                base.copy(
                    state = restoredState,
                    downloadedBytes = meta.bytesDownloaded.coerceAtLeast(base.downloadedBytes),
                    sizeBytes = if (meta.totalBytes > 0L) meta.totalBytes else base.sizeBytes,
                    segments = meta.segments,
                    supportsRanges = meta.supportsRanges,
                    maxConnections = meta.connections,
                    needsUserLinkUpdate = meta.needsUserLinkUpdate,
                    queueOrder = if (meta.queueOrder > 0L) meta.queueOrder else base.queueOrder,
                    isSubtitle = meta.isSubtitle || base.isSubtitle,
                    parentVideoId = meta.parentVideoId ?: base.parentVideoId,
                    relPath = meta.relPath.ifBlank { base.relPath },
                    sourceUrl = meta.sourceUrl ?: base.sourceUrl,
                    error = meta.expiryReason ?: meta.errorMessage ?: base.error,
                    speedBps = 0L,
                    activeConnections = 0,
                )
            } else base
        }.toMutableList()
        for (meta in allMeta) {
            if (meta.id in seenIds) continue
            if (meta.id.contains("_part_")) continue // internal split-part metadata
            val restoredState = when (meta.status) {
                DownloadStatus.Downloading, DownloadStatus.Paused -> DownloadItemState.Paused
                DownloadStatus.WaitingForNetwork -> DownloadItemState.WaitingForNetwork
                DownloadStatus.LinkExpired -> DownloadItemState.LinkExpired
                DownloadStatus.Queued -> DownloadItemState.Queued
                DownloadStatus.Done -> DownloadItemState.Done
                DownloadStatus.Failed -> DownloadItemState.Failed
                DownloadStatus.Cancelled -> DownloadItemState.Cancelled
            }
            reconciled += DownloadItem(
                id = meta.id,
                jobId = meta.jobId,
                assetId = meta.assetId,
                assetName = meta.assetName,
                saveName = meta.saveName,
                relPath = meta.relPath.ifBlank { meta.saveName },
                sizeBytes = meta.totalBytes,
                digest = meta.expectedSha256,
                state = restoredState,
                downloadedBytes = meta.bytesDownloaded,
                maxConnections = meta.connections,
                supportsRanges = meta.supportsRanges,
                segments = meta.segments,
                needsUserLinkUpdate = meta.needsUserLinkUpdate,
                queueOrder = meta.queueOrder,
                isSubtitle = meta.isSubtitle,
                parentVideoId = meta.parentVideoId,
                savedUri = meta.savedUri,
                savedDisplayPath = meta.savedDisplayPath,
                error = meta.expiryReason ?: meta.errorMessage,
                sourceUrl = meta.sourceUrl,
                updatedAtMs = meta.updatedAtMs,
            )
        }
        val cachedDownloads = sortDownloadsForQueue(reconciled)
        nextQueueSeq.set(cachedDownloads.maxOfOrNull { it.queueOrder } ?: 0L)
        registerNetworkCallback(ctx)
        DownloadNotifications.ensureChannels(ctx)
        _state.value = ActionsUiState(
            initialized = true,
            hasPat = hasPat,
            connection = conn,
            jobs = cachedJobs,
            downloads = cachedDownloads,
            jobConfig = prefs.jobConfig,
            autoDownloadFinished = prefs.autoDownloadFinished,
            downloadConnections = prefs.downloadConnections,
            storageWarnGb = prefs.storageWarnGb,
        )
        if (conn != null) {
            log("INFO", "Restored GitHub Actions connection for @${conn.username}.")
            startPolling()
            scope.launch { syncHistory(showSpinner = false) }
        }
        synchronized(queueLock) {
            pumpQueueLocked()
        }
    }

    @androidx.annotation.VisibleForTesting
    fun simulateProcessKillForTest() {
        pollJob?.cancel()
        pollJob = null
        notifJob?.cancel()
        notifJob = null
        synchronized(queueLock) {
            activeDownloadJobs.values.forEach { (j, flag) ->
                flag.set(true)
                j.cancel()
            }
            activeDownloadJobs.clear()
            activeControlHandles.clear()
        }
        pendingLinkUpdates.clear()
        autoQueuedAssets.clear()
        appContext = null
        networkCallbackRegistered = false
        _state.value = ActionsUiState()
    }

    private var notifJob: Job? = null
    private var lastDownloadStates: Map<String, DownloadItemState> = emptyMap()

    private fun startNotificationSupervisor() {
        if (notifJob?.isActive == true) return
        lastDownloadStates = _state.value.downloads.associate { it.id to it.state }
        notifJob = scope.launch {
            _state.map { it.downloads }.conflate().collect { items ->
                runCatching { handleDownloadNotifications(items) }
                delay(600)
            }
        }
    }

    /** Re-evaluates the persistent notification right now (used after notification button taps). */
    fun refreshDownloadNotification() {
        runCatching { handleDownloadNotifications(_state.value.downloads) }
    }

    private fun handleDownloadNotifications(items: List<DownloadItem>) {
        val ctx = appContext ?: return
        val previous = lastDownloadStates
        items.forEach { it0 ->
            val before = previous[it0.id]
            if (before != null && before != it0.state) {
                if (it0.state == DownloadItemState.Done) DownloadNotifications.notifyDone(ctx, it0)
                if (it0.state == DownloadItemState.Failed) DownloadNotifications.notifyFailed(ctx, it0)
            }
        }
        lastDownloadStates = items.associate { it.id to it.state }
        val n = DownloadNotifications.buildProgress(ctx, items)
        if (n == null) {
            DownloadNotifications.clearProgress(ctx)
            return
        }
        if (DownloadNotifications.needsHost(items)) DownloadHost.ensureRunning(ctx)
        DownloadNotifications.postProgress(ctx, n)
    }

    @androidx.annotation.VisibleForTesting
    fun seedDownloadsForTest(items: List<DownloadItem>) {
        items.forEach { upsertDownload(it, persist = false) }
    }

    private fun ensureNotificationChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ALERTS,
            ctx.getString(R.string.chan_alert),
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        nm.createNotificationChannel(channel)
    }

    private fun currentPat(): String {
        return creds.loadPat()?.takeIf { it.isNotBlank() }
            ?: throw GitHubApiException(401, isAuthError = true, message = "GitHub PAT is not saved. Please connect again.")
    }

    private fun safeErr(t: Throwable): String {
        val pat = runCatching { creds.loadPat() }.getOrNull()
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return Redaction.redactSecrets(raw, listOfNotNull(pat))
    }

    private fun log(level: String, message: String) {
        val clean = Redaction.redactSecrets(message, listOfNotNull(runCatching { creds.loadPat() }.getOrNull()))
        _state.update { s ->
            s.copy(logs = (s.logs + LocalLogEntry(level = level, message = clean)).takeLast(300))
        }
    }

    fun clearNotice() {
        _state.update { it.copy(notice = null) }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    fun selectJob(jobId: String?) {
        _state.update { it.copy(selectedJobId = jobId) }
        if (jobId != null) {
            scope.launch { refreshSingleJob(jobId) }
        }
    }

    fun updateJobConfig(config: JobConfig) {
        val norm = config.normalized()
        prefs.jobConfig = norm
        _state.update { it.copy(jobConfig = norm) }
    }

    fun setStorageWarnGb(gb: Int) {
        val clamped = gb.coerceIn(1, 5000)
        prefs.storageWarnGb = clamped
        _state.update { it.copy(storageWarnGb = clamped) }
    }

    fun setDownloadConnections(connections: Int) {
        val clamped = connections.coerceIn(1, DownloadMetadata.MAX_CONNECTIONS)
        prefs.downloadConnections = clamped
        _state.update { it.copy(downloadConnections = clamped) }
    }

    fun setAutoDownloadFinished(enabled: Boolean) {
        prefs.autoDownloadFinished = enabled
        _state.update { it.copy(autoDownloadFinished = enabled) }
    }

    fun connect(
        pat: String,
        processorOwner: String = "",
        processorRepo: String = prefs.processorRepo,
        storageOwner: String = "",
        storageRepo: String = prefs.storageRepo,
    ) {
        val trimmed = pat.trim()
        if (trimmed.isBlank()) {
            _state.update { it.copy(connectionError = "Paste your GitHub Personal Access Token.") }
            return
        }
        scope.launch {
            _state.update { it.copy(connecting = true, connectionError = null, notice = null) }
            try {
                val conn = client.verifyAndSetup(
                    pat = trimmed,
                    processorOwner = processorOwner.trim(),
                    processorRepo = processorRepo.trim(),
                    storageOwner = storageOwner.trim(),
                    storageRepo = storageRepo.trim(),
                    createStorageIfMissing = true,
                )
                creds.savePat(trimmed)
                prefs.processorOwner = conn.processorOwner
                prefs.processorRepo = conn.processorRepo
                prefs.storageOwner = conn.storageOwner
                prefs.storageRepo = conn.storageRepo
                prefs.connection = conn
                _state.update {
                    it.copy(
                        hasPat = true,
                        connection = conn,
                        connecting = false,
                        connectionError = null,
                        offline = false,
                        notice = buildString {
                            append("Connected as @${conn.username}.")
                            if (conn.storageCreated) append(" Created private storage repo ${conn.storageFullName}.")
                            if (conn.storeSecretState == StoreSecretState.Missing) {
                                append(" Note: MSD_STORE_TOKEN is missing on ${conn.processorFullName}.")
                            }
                        },
                    )
                }
                log("INFO", "Verified PAT for @${conn.username} (processor=${conn.processorFullName}, storage=${conn.storageFullName}, secret=${conn.storeSecretState.label}).")
                startPolling()
                syncHistory(showSpinner = true)
            } catch (t: Throwable) {
                val msg = Redaction.redactSecrets(t.message ?: "Verification failed.", listOf(trimmed))
                log("ERROR", "Connection verification failed: $msg")
                _state.update { it.copy(connecting = false, connectionError = msg) }
            }
        }
    }

    fun replaceToken(newPat: String, onResult: (Boolean, String) -> Unit) {
        val conn = _state.value.connection ?: return onResult(false, "Not connected.")
        val trimmed = newPat.trim()
        if (trimmed.isBlank()) return onResult(false, "Enter a new PAT.")
        scope.launch {
            try {
                val verified = client.verifyAndSetup(
                    pat = trimmed,
                    processorOwner = conn.processorOwner,
                    processorRepo = conn.processorRepo,
                    storageOwner = conn.storageOwner,
                    storageRepo = conn.storageRepo,
                    createStorageIfMissing = false,
                )
                creds.savePat(trimmed)
                prefs.connection = verified
                _state.update { it.copy(hasPat = true, connection = verified, offline = false, notice = "Token replaced for @${verified.username}.") }
                log("INFO", "Replaced GitHub PAT for @${verified.username}.")
                withContext(Dispatchers.Main) { onResult(true, "Token replaced and verified.") }
            } catch (t: Throwable) {
                val msg = Redaction.redactSecrets(t.message ?: "Token verification failed.", listOf(trimmed))
                log("ERROR", "Replace token failed: $msg")
                withContext(Dispatchers.Main) { onResult(false, msg) }
            }
        }
    }

    fun reverifySetup(onResult: ((Boolean, String) -> Unit)? = null) {
        val conn = _state.value.connection ?: return
        scope.launch {
            _state.update { it.copy(syncing = true) }
            try {
                val verified = client.verifyAndSetup(
                    pat = currentPat(),
                    processorOwner = conn.processorOwner,
                    processorRepo = conn.processorRepo,
                    storageOwner = conn.storageOwner,
                    storageRepo = conn.storageRepo,
                    createStorageIfMissing = true,
                )
                prefs.connection = verified
                val msg = buildString {
                    append("Verified: workflow active, private storage ready")
                    if (verified.storeSecretState == StoreSecretState.Configured) append(", storage secret configured.")
                    else if (verified.storeSecretState == StoreSecretState.Missing) append(", MSD_STORE_TOKEN missing.")
                    else append(".")
                }
                _state.update { it.copy(connection = verified, syncing = false, offline = false, notice = msg) }
                log("INFO", msg)
                withContext(Dispatchers.Main) { onResult?.invoke(true, msg) }
            } catch (t: Throwable) {
                val msg = safeErr(t)
                _state.update { it.copy(syncing = false, notice = msg) }
                log("ERROR", "Setup check failed: $msg")
                withContext(Dispatchers.Main) { onResult?.invoke(false, msg) }
            }
        }
    }

    fun disconnect() {
        pollJob?.cancel()
        pollJob = null
        activeDownloadJobs.values.forEach { (j, flag) ->
            flag.set(true)
            j.cancel()
        }
        activeDownloadJobs.clear()
        creds.clearPat()
        prefs.connection = null
        prefs.saveJobsCache(emptyList())
        pendingSubmission = null
        _state.update {
            it.copy(
                hasPat = false,
                connection = null,
                jobs = emptyList(),
                selectedJobId = null,
                offline = false,
                syncing = false,
                activeInspectJobId = null,
                notice = "Disconnected. Local PAT wiped; remote jobs remain in your private repo.",
            )
        }
        log("INFO", "Disconnected and wiped encrypted PAT from Android Keystore.")
    }

    fun dismissInspect() {
        _state.update { it.copy(activeInspectJobId = null) }
    }

    fun fetchTorrentUrl(url: String, onResult: (Result<Pair<ParsedTorrent, ByteArray>>) -> Unit) {
        scope.launch {
            val res = runCatching {
                val bytes = client.fetchPublicBytes(url.trim())
                TorrentParser.parse(bytes) to bytes
            }
            withContext(Dispatchers.Main) { onResult(res) }
        }
    }

    fun inspectMagnet(magnetUrl: String, onResult: (Result<String>) -> Unit) {
        val conn = _state.value.connection ?: return onResult(Result.failure(IllegalStateException("Not connected")))
        val clean = magnetUrl.trim()
        if (!ActionsFormat.isMagnetUri(clean)) return onResult(Result.failure(IllegalArgumentException("Enter a valid magnet:? link.")))
        scope.launch {
            _state.update { it.copy(submitting = true, notice = null) }
            try {
                val pat = currentPat()
                val jobId = ActionsFormat.generateJobId("insp")
                val manifest = JSONObject()
                    .put("action", "inspect")
                    .put("sources", JSONArray().put(JSONObject().put("url", clean)))
                client.stageProcessingJob(pat, conn.storageOwner, conn.storageRepo, jobId, manifest)
                val runId = client.dispatchProcessingJob(pat, conn.processorOwner, conn.processorRepo, jobId)
                val rec = JobRecord(
                    jobId = jobId,
                    title = "Inspecting magnet metadata",
                    action = "inspect",
                    runId = runId,
                    runStatus = "queued",
                )
                upsertJob(rec)
                _state.update { it.copy(submitting = false, activeInspectJobId = jobId, notice = "Inspecting magnet files on GitHub Actions…") }
                log("INFO", "Dispatched magnet inspect job $jobId.")
                withContext(Dispatchers.Main) { onResult(Result.success(jobId)) }
            } catch (t: Throwable) {
                val msg = safeErr(t)
                _state.update { it.copy(submitting = false, notice = msg) }
                log("ERROR", "Magnet inspect failed: $msg")
                withContext(Dispatchers.Main) { onResult(Result.failure(t)) }
            }
        }
    }

    fun submitJob(
        title: String,
        links: List<String>,
        linkSelectFilesSpec: String?,
        torrents: List<StagedTorrentSource>,
        config: JobConfig,
        allowDuplicate: Boolean = false,
        onResult: (Result<String>) -> Unit,
    ) {
        val conn = _state.value.connection ?: return onResult(Result.failure(IllegalStateException("Not connected")))
        if (_state.value.submitting) return
        val cleanLinks = links.map(String::trim).filter(String::isNotBlank).distinct()
        val totalSources = cleanLinks.size + torrents.size
        if (totalSources == 0 || totalSources > ActionsDefaults.MAX_SOURCES) {
            return onResult(Result.failure(IllegalArgumentException("Add between 1 and ${ActionsDefaults.MAX_SOURCES} sources.")))
        }
        val badLink = cleanLinks.firstOrNull { !ActionsFormat.isValidSource(it) }
        if (badLink != null) {
            return onResult(Result.failure(IllegalArgumentException("One or more links are not valid HTTP(S), Drive, or magnet URLs.")))
        }
        val parsedManualSelect = try {
            TorrentParser.parseSelectFilesSpec(linkSelectFilesSpec.orEmpty())
        } catch (e: IllegalArgumentException) {
            return onResult(Result.failure(IllegalArgumentException("File selection error: ${e.message}")))
        }
        if (torrents.any { it.selectedIndices.isEmpty() }) {
            return onResult(Result.failure(IllegalArgumentException("Select at least one file in each attached torrent.")))
        }

        // Compute stable manifest hash (before inserting job-specific paths) to catch duplicates.
        val normConfig = config.normalized()
        updateJobConfig(normConfig)
        val fingerprint = JSONObject()
        normConfig.applyToManifest(fingerprint)
        val fpSources = JSONArray()
        cleanLinks.forEach { l ->
            val o = JSONObject().put("url", l)
            if (parsedManualSelect.isNotEmpty() && (ActionsFormat.isMagnetUri(l) || ActionsFormat.isTorrentUrl(l))) {
                o.put("select", parsedManualSelect.joinToString(","))
            }
            fpSources.put(o)
        }
        torrents.forEach { t ->
            fpSources.put(
                JSONObject()
                    .put("name", t.displayName)
                    .put("sha", t.bytes?.let(ActionsFormat::sha256Hex) ?: "${t.releaseTag}:${t.releaseAsset}")
                    .put("select", t.selectedIndices.sorted().joinToString(",")),
            )
        }
        fingerprint.put("sources", fpSources)
        val manifestHash = ActionsFormat.computeManifestHash(fingerprint)

        if (!allowDuplicate) {
            val dup = _state.value.jobs.firstOrNull { it.isActive && !it.isInspect && it.manifestHash == manifestHash }
            if (dup != null) {
                return onResult(Result.failure(DuplicateJobException(dup.jobId, "An identical job (${dup.displayTitle}) is already running.")))
            }
        }

        val pending = pendingSubmission
        val jobId = if (pending != null && pending.manifestHash == manifestHash) pending.jobId else ActionsFormat.generateJobId("job")
        pendingSubmission = PendingSubmission(jobId, manifestHash)

        scope.launch {
            _state.update { it.copy(submitting = true, notice = null) }
            try {
                val pat = currentPat()
                val sourcesArr = JSONArray()
                cleanLinks.forEach { l ->
                    val o = JSONObject().put("url", l)
                    if (parsedManualSelect.isNotEmpty() && (ActionsFormat.isMagnetUri(l) || ActionsFormat.isTorrentUrl(l))) {
                        o.put("select_files", JSONArray(parsedManualSelect))
                    }
                    sourcesArr.put(o)
                }
                torrents.forEachIndexed { idx, t ->
                    val o = JSONObject().put("name", t.displayName)
                    val torrentBytes = t.bytes
                    if (torrentBytes != null) {
                        val relPath = client.stageTorrentFile(pat, conn.storageOwner, conn.storageRepo, jobId, idx, torrentBytes)
                        o.put("torrent_path", relPath)
                    } else if (!t.releaseTag.isNullOrBlank() && !t.releaseAsset.isNullOrBlank()) {
                        o.put("torrent_release_tag", t.releaseTag).put("torrent_asset", t.releaseAsset)
                    }
                    if (t.selectedIndices.isNotEmpty() && (t.files.isEmpty() || t.selectedIndices.size < t.files.size)) {
                        o.put("select_files", JSONArray(t.selectedIndices.sorted()))
                    }
                    sourcesArr.put(o)
                }
                val cleanTitle = title.trim().takeIf { it.isNotBlank() }
                    ?: torrents.firstOrNull()?.displayName?.substringBeforeLast('.')
                    ?: if (cleanLinks.size == 1 && !ActionsFormat.isMagnetUri(cleanLinks[0]) && !ActionsFormat.isDriveUrl(cleanLinks[0])) {
                        ActionsFormat.sanitizeFileName(cleanLinks[0].substringBefore('?').substringAfterLast('/')).substringBeforeLast('.')
                    } else {
                        null
                    }
                val manifest = JSONObject().put("sources", sourcesArr)
                if (!cleanTitle.isNullOrBlank()) manifest.put("title", cleanTitle)
                normConfig.applyToManifest(manifest)

                client.stageProcessingJob(pat, conn.storageOwner, conn.storageRepo, jobId, manifest)
                val runId = client.dispatchProcessingJob(pat, conn.processorOwner, conn.processorRepo, jobId)
                pendingSubmission = null

                val rec = JobRecord(
                    jobId = jobId,
                    title = cleanTitle,
                    action = "process",
                    manifestHash = manifestHash,
                    runId = runId,
                    runStatus = "queued",
                )
                upsertJob(rec)
                _state.update { it.copy(submitting = false, selectedJobId = jobId, notice = "Job queued on GitHub Actions.") }
                log("INFO", "Staged private job $jobId and dispatched workflow run${runId?.let { " #$it" } ?: ""}.")
                withContext(Dispatchers.Main) { onResult(Result.success(jobId)) }
            } catch (t: Throwable) {
                val msg = safeErr(t)
                _state.update { it.copy(submitting = false, notice = msg) }
                log("ERROR", "Job submit failed: $msg")
                withContext(Dispatchers.Main) { onResult(Result.failure(t)) }
            }
        }
    }

    fun cancelJob(jobId: String) {
        val conn = _state.value.connection ?: return
        val job = _state.value.jobs.firstOrNull { it.jobId == jobId } ?: return
        scope.launch {
            try {
                val pat = currentPat()
                val rid = job.runId ?: client.findProcessingRun(pat, conn.processorOwner, conn.processorRepo, jobId)
                if (rid == null) {
                    _state.update { it.copy(notice = "Workflow run ID not available yet; try again in a few seconds.") }
                    return@launch
                }
                val ok = client.cancelWorkflowRun(pat, conn.processorOwner, conn.processorRepo, rid)
                if (ok) {
                    upsertJob(job.copy(runId = rid, runStatus = "completed", runConclusion = "cancelled"))
                    _state.update { it.copy(notice = "Cancellation requested.") }
                    log("INFO", "Cancelled run #$rid for job $jobId.")
                } else {
                    _state.update { it.copy(notice = "GitHub did not accept the cancellation.") }
                }
            } catch (t: Throwable) {
                val msg = safeErr(t)
                _state.update { it.copy(notice = msg) }
                log("ERROR", "Cancel failed: $msg")
            }
        }
    }

    /** Dispatch a fresh run for the same job_id; pipeline automatically skips completed verified files. */
    fun retryOrResumeJob(jobId: String) {
        val conn = _state.value.connection ?: return
        val job = _state.value.jobs.firstOrNull { it.jobId == jobId } ?: return
        scope.launch {
            try {
                val pat = currentPat()
                val gen = job.effectiveGeneration.takeIf { it > 0 }
                val newRunId = client.dispatchProcessingJob(pat, conn.processorOwner, conn.processorRepo, jobId, generation = gen)
                upsertJob(
                    job.copy(
                        runId = newRunId ?: job.runId,
                        runStatus = "queued",
                        runConclusion = null,
                        jobStage = "running",
                        stateStatus = "running",
                        needsAttentionReason = null,
                        lastUpdatedMs = System.currentTimeMillis(),
                    ),
                )
                _state.update { it.copy(notice = "Resume/retry dispatched. Already finished files will be skipped.") }
                log("INFO", "Resumed job $jobId (new run${newRunId?.let { " #$it" } ?: ""}).")
            } catch (t: Throwable) {
                val msg = safeErr(t)
                _state.update { it.copy(notice = msg) }
                log("ERROR", "Resume failed: $msg")
            }
        }
    }

    fun clearBulkDeleteReport() {
        _state.update { it.copy(bulkDeleteReport = null) }
    }

    private fun cancelActiveDownloadsAndNotifsForJob(jobId: String) {
        val ctx = appContext
        val jobItems = _state.value.downloads.filter { it.jobId == jobId }
        val nonDoneIds = jobItems.filter { it.state != DownloadItemState.Done }.map { it.id }
        nonDoneIds.forEach { id -> removeDownload(id) }
        if (::metadataStore.isInitialized) {
            metadataStore.loadAll()
                .filter { it.jobId == jobId }
                .forEach { meta ->
                    runCatching { File(meta.partialFilePath).delete() }
                    metadataStore.delete(meta.id)
                }
        }
        if (ctx != null) {
            DownloadNotifications.clearForDownloadIds(ctx, jobItems.map { it.id })
        }
        refreshDownloadNotification()
        synchronized(queueLock) { pumpQueueLocked() }
    }

    private fun deleteSavedPhoneVideosForJob(jobId: String) {
        val ctx = appContext
        val doneItems = _state.value.downloads.filter { it.jobId == jobId && it.state == DownloadItemState.Done }
        if (doneItems.isEmpty()) return
        if (ctx != null) {
            doneItems.forEach { item ->
                item.savedUri?.let { uriStr -> Destinations.delete(ctx, Uri.parse(uriStr)) }
            }
            DownloadNotifications.clearForDownloadIds(ctx, doneItems.map { it.id })
        }
        val doneIds = doneItems.mapTo(HashSet()) { it.id }
        _state.update { s ->
            val next = s.downloads.filterNot { it.id in doneIds }
            prefs.saveDownloadsCache(next)
            s.copy(downloads = next)
        }
        refreshDownloadNotification()
    }

    private fun performRemoteProjectDelete(
        conn: ActionsConnection,
        pat: String,
        job: JobRecord,
        knownIds: Set<String>,
        deletePhoneVideos: Boolean,
    ): ProjectDeleteOutcome {
        return try {
            cancelActiveDownloadsAndNotifsForJob(job.jobId)
            if (job.isActive) {
                val rid = job.runId ?: runCatching {
                    client.findProcessingRun(pat, conn.processorOwner, conn.processorRepo, job.jobId)
                }.getOrNull()
                if (rid != null) {
                    runCatching { client.cancelWorkflowRun(pat, conn.processorOwner, conn.processorRepo, rid) }
                }
            }
            val isUuid = ActionsDefaults.UUID_TAG_REGEX.matches("job-${job.jobId}")
            val res = client.deleteProcessingReleaseChecked(
                pat = pat,
                storageOwner = conn.storageOwner,
                storageRepo = conn.storageRepo,
                jobId = job.jobId,
                expectedReleaseId = job.releaseId,
                knownJobIds = knownIds,
                requireUuidTag = isUuid,
            )
            if (!res.deleted) {
                val err = res.error ?: "Remote cleanup did not complete."
                upsertJob(job.copy(deleteError = err))
                log("ERROR", "Delete check failed for ${job.jobId}: $err")
                return ProjectDeleteOutcome(job.jobId, job.displayTitle, succeeded = false, error = err)
            }
            if (deletePhoneVideos) {
                deleteSavedPhoneVideosForJob(job.jobId)
            }
            _state.update { s ->
                val next = s.jobs.filterNot { it.jobId == job.jobId }
                prefs.saveJobsCache(next)
                s.copy(
                    jobs = next,
                    selectedJobId = if (s.selectedJobId == job.jobId) null else s.selectedJobId,
                )
            }
            log("INFO", "Confirmed deletion of release, tag, and state files for job ${job.jobId}.")
            ProjectDeleteOutcome(job.jobId, job.displayTitle, succeeded = true)
        } catch (t: Throwable) {
            val msg = safeErr(t)
            upsertJob(job.copy(deleteError = msg))
            log("ERROR", "Could not delete remote release for ${job.jobId}: $msg")
            ProjectDeleteOutcome(job.jobId, job.displayTitle, succeeded = false, error = msg)
        }
    }

    fun deleteRemoteJob(jobId: String, deletePhoneVideos: Boolean = false) {
        val conn = _state.value.connection ?: return
        val job = _state.value.jobs.firstOrNull { it.jobId == jobId } ?: return
        val knownIds = _state.value.jobs.mapTo(HashSet()) { it.jobId }
        scope.launch {
            val pat = runCatching { currentPat() }.getOrElse { t ->
                val msg = safeErr(t)
                upsertJob(job.copy(deleteError = msg))
                _state.update { it.copy(notice = "Delete failed: $msg") }
                return@launch
            }
            val outcome = performRemoteProjectDelete(conn, pat, job, knownIds, deletePhoneVideos)
            _state.update {
                it.copy(
                    notice = if (outcome.succeeded) {
                        "Confirmed: private release, tag, and job files deleted from GitHub."
                    } else {
                        "Delete failed: ${outcome.error ?: "Remote cleanup did not complete."}"
                    },
                )
            }
        }
    }

    /**
     * R8: Delete several projects at once. Cancels active downloads, partial files, and notifications
     * for those projects, deletes remote GitHub releases/tags/state files, optionally deletes
     * already-downloaded videos from phone only when [deletePhoneVideos] is true, and continues past
     * partial failures so remaining projects still delete and failed ones can be retried.
     */
    fun deleteProjects(
        jobIds: Collection<String>,
        deletePhoneVideos: Boolean = false,
        onComplete: (BulkDeleteReport) -> Unit = {},
    ) {
        val uniqueIds = jobIds.distinct()
        if (uniqueIds.isEmpty()) return
        val conn = _state.value.connection
        val jobsSnapshot = _state.value.jobs
        val targets = uniqueIds.mapNotNull { id -> jobsSnapshot.firstOrNull { it.jobId == id } }
        if (targets.isEmpty()) return
        val knownIds = jobsSnapshot.mapTo(HashSet()) { it.jobId }

        _state.update { it.copy(bulkDeleting = true, bulkDeleteReport = null) }
        scope.launch {
            val pat = runCatching { currentPat() }.getOrElse { t ->
                val msg = safeErr(t)
                val failures = targets.map { job ->
                    upsertJob(job.copy(deleteError = msg))
                    ProjectDeleteOutcome(job.jobId, job.displayTitle, succeeded = false, error = msg)
                }
                val report = BulkDeleteReport(
                    attemptedIds = targets.map { it.jobId },
                    succeededIds = emptyList(),
                    failures = failures,
                    deletePhoneVideos = deletePhoneVideos,
                )
                _state.update { it.copy(bulkDeleting = false, bulkDeleteReport = report, notice = "Delete failed: $msg") }
                withContext(Dispatchers.Main) { onComplete(report) }
                return@launch
            }
            if (conn == null) {
                val msg = "Not connected to GitHub."
                val failures = targets.map { ProjectDeleteOutcome(it.jobId, it.displayTitle, succeeded = false, error = msg) }
                val report = BulkDeleteReport(targets.map { it.jobId }, emptyList(), failures, deletePhoneVideos)
                _state.update { it.copy(bulkDeleting = false, bulkDeleteReport = report, notice = msg) }
                withContext(Dispatchers.Main) { onComplete(report) }
                return@launch
            }

            // Cancel active downloads & running workflows up-front so no 404 races happen mid-delete
            targets.forEach { cancelActiveDownloadsAndNotifsForJob(it.jobId) }

            val outcomes = targets.map { job ->
                performRemoteProjectDelete(conn, pat, job, knownIds, deletePhoneVideos)
            }
            val succeededIds = outcomes.filter { it.succeeded }.map { it.jobId }
            val failures = outcomes.filterNot { it.succeeded }
            val report = BulkDeleteReport(
                attemptedIds = targets.map { it.jobId },
                succeededIds = succeededIds,
                failures = failures,
                deletePhoneVideos = deletePhoneVideos,
            )
            val summaryNotice = if (failures.isEmpty()) {
                "Deleted ${succeededIds.size} project${if (succeededIds.size == 1) "" else "s"}."
            } else {
                "Deleted ${succeededIds.size}; ${failures.size} failed (tap Retry)."
            }
            _state.update { s ->
                s.copy(
                    bulkDeleting = false,
                    bulkDeleteReport = if (failures.isNotEmpty()) report else null,
                    notice = summaryNotice,
                )
            }
            withContext(Dispatchers.Main) { onComplete(report) }
        }
    }

    fun syncHistory(showSpinner: Boolean = true) {
        val conn = _state.value.connection ?: return
        scope.launch {
            if (showSpinner) _state.update { it.copy(syncing = true) }
            try {
                val pat = currentPat()
                val releases = client.listProcessingReleases(pat, conn.storageOwner, conn.storageRepo, perPage = 40)
                val runs = client.listProcessingRuns(pat, conn.processorOwner, conn.processorRepo, perPage = 40)
                val latestRunByJob = HashMap<String, JSONObject>()
                for (r in runs) {
                    val title = r.optString("display_title")
                    if (!title.startsWith("msd-")) continue
                    val jid = title.removePrefix("msd-")
                    val prev = latestRunByJob[jid]
                    if (prev == null || r.optLong("id") > prev.optLong("id")) {
                        latestRunByJob[jid] = r
                    }
                }
                val merged = LinkedHashMap<String, JobRecord>()
                _state.value.jobs.forEach { merged[it.jobId] = it }

                for (rel in releases) {
                    val tag = rel.optString("tag_name")
                    val jid = tag.removePrefix("job-")
                    if (jid.isBlank()) continue
                    val createdMs = GitHubClient.parseIsoInstantMs(rel.optString("created_at")) ?: System.currentTimeMillis()
                    val base = merged[jid] ?: JobRecord(jobId = jid, createdAtMs = createdMs)
                    val withRel = base.withRelease(rel)
                    val stJson = if (withRel.isActive || withRel.isContinuing || withRel.isNeedsAttention) {
                        runCatching { client.readProcessingState(pat, conn.storageOwner, conn.storageRepo, jid) }.getOrNull()
                    } else null
                    merged[jid] = withRel.withState(stJson)
                }
                for ((jid, r) in latestRunByJob) {
                    val createdMs = GitHubClient.parseIsoInstantMs(r.optString("created_at")) ?: System.currentTimeMillis()
                    val base = merged[jid] ?: JobRecord(jobId = jid, createdAtMs = createdMs)
                    val rid = r.optLong("id", 0L).takeIf { it > 0L }
                    val rStatus = r.optString("status").takeIf { it.isNotBlank() && !r.isNull("status") }
                    val rConcl = r.optString("conclusion").takeIf { it.isNotBlank() && !r.isNull("conclusion") }
                    merged[jid] = base.copy(
                        runId = if (rid != null) maxOf(rid, base.runId ?: 0L) else base.runId,
                        runStatus = rStatus ?: base.runStatus,
                        runConclusion = rConcl,
                    )
                }
                val sorted = merged.values.sortedByDescending { it.createdAtMs }
                prefs.saveJobsCache(sorted)
                _state.update { it.copy(jobs = sorted, syncing = false, offline = false) }
                checkAutoDownloads(sorted)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                _state.update { it.copy(syncing = false, offline = true) }
                if (showSpinner) {
                    _state.update { it.copy(notice = "Offline — will reconnect automatically.") }
                }
            }
        }
    }

    private suspend fun refreshSingleJob(jobId: String) {
        val conn = _state.value.connection ?: return
        val existing = _state.value.jobs.firstOrNull { it.jobId == jobId } ?: return
        val pat = runCatching { currentPat() }.getOrNull() ?: return
        val rel = client.readProcessingRelease(pat, conn.storageOwner, conn.storageRepo, jobId)
        val stJson = runCatching { client.readProcessingState(pat, conn.storageOwner, conn.storageRepo, jobId) }.getOrNull()
        val afterRel = existing.withRelease(rel).withState(stJson)
        val rid = afterRel.runId ?: client.findProcessingRun(pat, conn.processorOwner, conn.processorRepo, jobId)
        val updated = if (rid != null) {
            val run = client.getProcessingRun(pat, conn.processorOwner, conn.processorRepo, rid)
            // Always check for a newer run across handovers or sweeper restarts.
            val newestRid = if (afterRel.isContinuing || afterRel.handoverGeneration > existing.handoverGeneration || run.optString("status") == "completed") {
                maxOf(rid, client.findProcessingRun(pat, conn.processorOwner, conn.processorRepo, jobId) ?: rid)
            } else {
                rid
            }
            val effectiveRun = if (newestRid != rid) client.getProcessingRun(pat, conn.processorOwner, conn.processorRepo, newestRid) else run
            afterRel.copy(
                runId = newestRid,
                runStatus = effectiveRun.optString("status").takeIf { it.isNotBlank() && !effectiveRun.isNull("status") },
                runConclusion = effectiveRun.optString("conclusion").takeIf { it.isNotBlank() && !effectiveRun.isNull("conclusion") },
            )
        } else {
            afterRel
        }
        val wasActive = existing.isActive && !existing.isInspect
        upsertJob(updated)
        if (wasActive && updated.isComplete) {
            notifyUser("Job finished: ${updated.displayTitle}", "${updated.outputAssets.size} file(s) ready to download.")
        } else if (wasActive && updated.isFailed) {
            notifyUser("Job failed: ${updated.displayTitle}", "Tap to inspect or retry.")
        }
        checkAutoDownloads(listOf(updated))
    }

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var backoffMs = 5_000L
            while (isActive) {
                val s = _state.value
                val idsToPoll = LinkedHashSet<String>()
                s.jobs.filter { it.isActive }.forEach { idsToPoll += it.jobId }
                s.activeInspectJobId?.let { idsToPoll += it }
                if (idsToPoll.isNotEmpty() && s.isConnected) {
                    try {
                        for (jid in idsToPoll) {
                            refreshSingleJob(jid)
                        }
                        if (_state.value.offline) _state.update { it.copy(offline = false) }
                        backoffMs = 5_000L
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        _state.update { it.copy(offline = true) }
                        backoffMs = (backoffMs * 2L).coerceAtMost(30_000L)
                    }
                    delay(backoffMs)
                } else {
                    delay(15_000L)
                }
            }
        }
    }

    private fun upsertJob(rec: JobRecord) {
        _state.update { s ->
            val list = s.jobs.toMutableList()
            val idx = list.indexOfFirst { it.jobId == rec.jobId }
            if (idx >= 0) list[idx] = rec else list.add(0, rec)
            val sorted = list.sortedByDescending { it.createdAtMs }
            prefs.saveJobsCache(sorted)
            s.copy(jobs = sorted)
        }
    }

    private fun checkAutoDownloads(jobs: List<JobRecord>) {
        if (!_state.value.autoDownloadFinished) return
        val toQueue = ArrayList<Pair<JobRecord, SelectableResult>>()
        for (j in jobs) {
            if (j.isInspect) continue
            val results = JobResultSelectionState.buildSelectableResults(j)
            for (res in results) {
                if (!res.isReady) continue
                val key = "${j.jobId}:${res.key}"
                if (autoQueuedAssets.add(key)) {
                    val primaryId = when (val t = res.target) {
                        is ResultTarget.SingleAsset -> "${j.jobId}:${t.asset.id}"
                        is ResultTarget.SplitVideo -> "${j.jobId}:split:${t.pkg.baseName}"
                    }
                    val already = _state.value.downloads.any {
                        it.id == primaryId && it.state in setOf(
                            DownloadItemState.Done,
                            DownloadItemState.Downloading,
                            DownloadItemState.Queued,
                            DownloadItemState.Paused,
                            DownloadItemState.WaitingForNetwork,
                            DownloadItemState.LinkExpired,
                        )
                    }
                    if (!already) toQueue += j to res
                }
            }
        }
        if (toQueue.isNotEmpty()) {
            synchronized(queueLock) {
                toQueue.forEach { (j, res) -> enqueueResultLocked(j, res) }
                pumpQueueLocked()
            }
        }
    }

    /** Direct Download-only mode: download HTTP(S) URLs one by one in list order without GitHub Release storage. */
    fun submitDirectDownloadOnly(links: List<String>, onResult: (Result<Int>) -> Unit) {
        val ctx = appContext ?: return onResult(Result.failure(IllegalStateException("App not initialized")))
        val clean = links.map(String::trim).filter(String::isNotBlank).distinct()
        val httpLinks = clean.filter { !ActionsFormat.isMagnetUri(it) && !ActionsFormat.isTorrentUrl(it) }
        if (httpLinks.isEmpty()) {
            return onResult(Result.failure(IllegalArgumentException("Direct download-only mode supports HTTP(S) links; torrents require Actions processing.")))
        }
        synchronized(queueLock) {
            httpLinks.forEach { url ->
                val saveName = ActionsFormat.sanitizeFileName(url.substringBefore('?').substringAfterLast('/'))
                val dlId = "direct:${ActionsFormat.sha256Hex(url.toByteArray()).take(16)}"
                enqueueDirectLocked(ctx, dlId, url, saveName)
            }
            pumpQueueLocked()
        }
        _state.update { it.copy(notice = "Queued ${httpLinks.size} direct download(s) without GitHub storage.") }
        onResult(Result.success(httpLinks.size))
    }

    private fun makeProber(): LinkProber = LinkProber(
        apiClient = dlApiClient,
        transferClient = dlTransferClient,
        baseUrl = client.apiBaseUrl,
        allowLocalhostForTests = client.apiBaseUrl.contains("127.0.0.1") || client.apiBaseUrl.contains("localhost"),
    )

    private fun makeDownloader(patProvider: (() -> String)? = null, connOwner: String = "", connRepo: String = ""): SegmentedDownloader {
        val prober = makeProber()
        val refresher: (suspend (DownloadMetadata) -> String)? = if (patProvider != null) {
            { meta ->
                if (meta.sourceKind == DownloadSourceKind.GitHubReleaseAsset && meta.assetId > 0L) {
                    val pat = patProvider()
                    val owner = meta.owner.ifBlank { connOwner }
                    val repo = meta.repo.ifBlank { connRepo }
                    try {
                        prober.resolveGitHubAssetUrl(
                            pat = pat,
                            owner = owner,
                            repo = repo,
                            assetId = meta.assetId,
                        )
                    } catch (e: LinkExpiredException) {
                        val rel = runCatching { client.readProcessingRelease(pat, owner, repo, meta.jobId) }.getOrNull()
                        val freshAsset = rel?.let { JobRecord(jobId = meta.jobId).withRelease(it).assets }
                            ?.firstOrNull { it.state == "uploaded" && it.name == meta.assetName && it.id != meta.assetId }
                            ?: throw e
                        prober.resolveGitHubAssetUrl(pat = pat, owner = owner, repo = repo, assetId = freshAsset.id)
                    }
                } else {
                    meta.sourceUrl ?: throw IllegalStateException("No source URL")
                }
            }
        } else null
        return SegmentedDownloader(
            transferClient = dlTransferClient,
            prober = prober,
            store = metadataStore,
            linkRefresher = refresher,
        )
    }

    private fun enqueueDirectLocked(ctx: Context, dlId: String, url: String, saveName: String) {
        val existing = _state.value.downloads.firstOrNull { it.id == dlId }
        if (existing?.state == DownloadItemState.Downloading || existing?.state == DownloadItemState.Queued) return
        val order = if (existing != null && existing.queueOrder > 0L && existing.state != DownloadItemState.Done && existing.state != DownloadItemState.Cancelled) {
            existing.queueOrder
        } else {
            nextQueueSeq.incrementAndGet()
        }
        val partDir = File(ctx.filesDir, "dl_store/partial").apply { mkdirs() }
        val tempFile = File(partDir, "${dlId.replace(':', '_')}.part")
        val existingMeta = metadataStore.load(dlId)
        val meta = (existingMeta?.copy(
            sourceUrl = url,
            status = DownloadStatus.Queued,
            queueOrder = order,
            connections = prefs.downloadConnections,
            errorMessage = null,
            updatedAtMs = System.currentTimeMillis(),
        ) ?: DownloadMetadata(
            id = dlId,
            jobId = "direct",
            sourceKind = DownloadSourceKind.DirectUrl,
            saveName = saveName,
            relPath = saveName,
            sourceUrl = url,
            partialFilePath = tempFile.absolutePath,
            connections = prefs.downloadConnections,
            status = DownloadStatus.Queued,
            queueOrder = order,
        ))
        metadataStore.save(meta)
        val item = (existing ?: DownloadItem(
            id = dlId,
            jobId = "direct",
            assetId = 0L,
            assetName = saveName,
            saveName = saveName,
            relPath = saveName,
            sizeBytes = meta.totalBytes,
        )).copy(
            sourceUrl = url,
            state = DownloadItemState.Queued,
            queueOrder = order,
            downloadedBytes = meta.bytesDownloaded,
            sizeBytes = if (meta.totalBytes > 0L) meta.totalBytes else (existing?.sizeBytes ?: 0L),
            segments = meta.segments,
            supportsRanges = meta.supportsRanges,
            maxConnections = meta.connections,
            speedBps = 0L,
            activeConnections = 0,
            error = null,
            needsUserLinkUpdate = false,
            updatedAtMs = System.currentTimeMillis(),
        )
        upsertDownload(item)
    }

    private fun enqueueSingleAssetLocked(
        ctx: Context,
        job: JobRecord,
        asset: ReleaseAsset,
        isSubtitle: Boolean,
        parentVideoId: String?,
        overrideId: String? = null,
    ) {
        val id = overrideId ?: "${job.jobId}:${asset.id}"
        val existing = _state.value.downloads.firstOrNull { it.id == id }
        if (existing?.state == DownloadItemState.Downloading || existing?.state == DownloadItemState.Queued) return
        val conn = _state.value.connection
        val saveName = job.savePathForAsset(asset.name)
        if (conn == null) {
            upsertDownload(
                (existing ?: DownloadItem(
                    id = id,
                    jobId = job.jobId,
                    assetId = asset.id,
                    assetName = asset.name,
                    saveName = saveName,
                    relPath = saveName,
                    sizeBytes = asset.sizeBytes,
                    digest = asset.digest,
                    isSubtitle = isSubtitle,
                    parentVideoId = parentVideoId,
                )).copy(
                    state = DownloadItemState.Failed,
                    speedBps = 0L,
                    activeConnections = 0,
                    error = "Not connected to GitHub.",
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
            return
        }
        val order = if (existing != null && existing.queueOrder > 0L && existing.state != DownloadItemState.Done && existing.state != DownloadItemState.Cancelled) {
            existing.queueOrder
        } else {
            nextQueueSeq.incrementAndGet()
        }
        val partDir = File(ctx.filesDir, "dl_store/partial").apply { mkdirs() }
        val tempFile = File(partDir, "${job.jobId}_${asset.id}.part")
        val existingMeta = metadataStore.load(id)
        val meta = (existingMeta?.copy(
            assetId = asset.id,
            assetName = asset.name,
            saveName = saveName,
            relPath = saveName,
            owner = conn.storageOwner,
            repo = conn.storageRepo,
            totalBytes = if (asset.sizeBytes > 0L) asset.sizeBytes else existingMeta.totalBytes,
            expectedSha256 = asset.digest ?: existingMeta.expectedSha256,
            connections = prefs.downloadConnections,
            status = DownloadStatus.Queued,
            queueOrder = order,
            isSubtitle = isSubtitle,
            parentVideoId = parentVideoId,
            errorMessage = null,
            updatedAtMs = System.currentTimeMillis(),
        ) ?: DownloadMetadata(
            id = id,
            jobId = job.jobId,
            sourceKind = DownloadSourceKind.GitHubReleaseAsset,
            assetId = asset.id,
            assetName = asset.name,
            saveName = saveName,
            relPath = saveName,
            owner = conn.storageOwner,
            repo = conn.storageRepo,
            totalBytes = asset.sizeBytes,
            expectedSha256 = asset.digest,
            partialFilePath = tempFile.absolutePath,
            connections = prefs.downloadConnections,
            status = DownloadStatus.Queued,
            queueOrder = order,
            isSubtitle = isSubtitle,
            parentVideoId = parentVideoId,
        ))
        metadataStore.save(meta)
        val item = (existing ?: DownloadItem(
            id = id,
            jobId = job.jobId,
            assetId = asset.id,
            assetName = asset.name,
            saveName = saveName,
            relPath = saveName,
            sizeBytes = asset.sizeBytes,
            digest = asset.digest,
        )).copy(
            assetId = asset.id,
            assetName = asset.name,
            saveName = saveName,
            relPath = saveName,
            sizeBytes = if (asset.sizeBytes > 0L) asset.sizeBytes else meta.totalBytes,
            digest = asset.digest ?: existing?.digest,
            state = DownloadItemState.Queued,
            downloadedBytes = meta.bytesDownloaded,
            segments = meta.segments,
            supportsRanges = meta.supportsRanges,
            maxConnections = meta.connections,
            queueOrder = order,
            isSubtitle = isSubtitle,
            parentVideoId = parentVideoId,
            speedBps = 0L,
            activeConnections = 0,
            error = null,
            needsUserLinkUpdate = false,
            updatedAtMs = System.currentTimeMillis(),
        )
        upsertDownload(item)
    }

    private fun enqueueSplitLocked(ctx: Context, job: JobRecord, pkg: SplitPackage) {
        val id = "${job.jobId}:split:${pkg.baseName}"
        val existing = _state.value.downloads.firstOrNull { it.id == id }
        if (existing?.state == DownloadItemState.Downloading || existing?.state == DownloadItemState.Queued) return
        val manAsset = pkg.manifestAsset
        if (manAsset == null) {
            upsertDownload(
                DownloadItem(
                    id = id,
                    jobId = job.jobId,
                    assetId = 0L,
                    assetName = "${pkg.baseName}.manifest.json",
                    saveName = pkg.savePath,
                    relPath = pkg.savePath,
                    sizeBytes = pkg.totalBytes,
                    state = DownloadItemState.Failed,
                    error = "Missing manifest asset (${pkg.baseName}.manifest.json). Upload may still be in progress.",
                ),
            )
            return
        }
        val conn = _state.value.connection ?: return
        val order = if (existing != null && existing.queueOrder > 0L && existing.state != DownloadItemState.Done && existing.state != DownloadItemState.Cancelled) {
            existing.queueOrder
        } else {
            nextQueueSeq.incrementAndGet()
        }
        val splitDir = File(ctx.cacheDir, "msd_split/${job.jobId}/${ActionsFormat.sanitizeFileName(pkg.baseName)}")
        val existingMeta = metadataStore.load(id)
        val meta = (existingMeta?.copy(
            assetId = manAsset.id,
            assetName = manAsset.name,
            saveName = pkg.savePath,
            relPath = pkg.savePath,
            owner = conn.storageOwner,
            repo = conn.storageRepo,
            totalBytes = pkg.totalBytes,
            expectedSha256 = manAsset.digest ?: existingMeta.expectedSha256,
            connections = prefs.downloadConnections,
            status = DownloadStatus.Queued,
            queueOrder = order,
            errorMessage = null,
            updatedAtMs = System.currentTimeMillis(),
        ) ?: DownloadMetadata(
            id = id,
            jobId = job.jobId,
            sourceKind = DownloadSourceKind.GitHubReleaseAsset,
            assetId = manAsset.id,
            assetName = manAsset.name,
            saveName = pkg.savePath,
            relPath = pkg.savePath,
            owner = conn.storageOwner,
            repo = conn.storageRepo,
            totalBytes = pkg.totalBytes,
            expectedSha256 = manAsset.digest,
            partialFilePath = File(splitDir, manAsset.name).absolutePath,
            connections = prefs.downloadConnections,
            status = DownloadStatus.Queued,
            queueOrder = order,
        ))
        metadataStore.save(meta)
        val item = (existing ?: DownloadItem(
            id = id,
            jobId = job.jobId,
            assetId = manAsset.id,
            assetName = manAsset.name,
            saveName = pkg.savePath,
            relPath = pkg.savePath,
            sizeBytes = pkg.totalBytes,
            digest = manAsset.digest,
        )).copy(
            state = DownloadItemState.Queued,
            queueOrder = order,
            speedBps = 0L,
            activeConnections = 0,
            error = null,
            needsUserLinkUpdate = false,
            updatedAtMs = System.currentTimeMillis(),
        )
        upsertDownload(item)
    }

    private fun enqueueResultLocked(job: JobRecord, res: SelectableResult) {
        val ctx = appContext ?: return
        val primaryId = when (val t = res.target) {
            is ResultTarget.SingleAsset -> {
                enqueueSingleAssetLocked(ctx, job, t.asset, isSubtitle = false, parentVideoId = null)
                "${job.jobId}:${t.asset.id}"
            }
            is ResultTarget.SplitVideo -> {
                enqueueSplitLocked(ctx, job, t.pkg)
                "${job.jobId}:split:${t.pkg.baseName}"
            }
        }
        val sub = res.subtitleAsset
        if (sub != null) {
            enqueueSingleAssetLocked(ctx, job, sub, isSubtitle = true, parentVideoId = primaryId)
        }
    }

    /** R6: Enqueues selected results (videos + companion subtitles) in list order for serial execution. */
    fun enqueueSelectedResults(job: JobRecord, results: List<SelectableResult>) {
        if (results.isEmpty()) return
        synchronized(queueLock) {
            results.filter { it.isReady }.forEach { enqueueResultLocked(job, it) }
            pumpQueueLocked()
        }
    }

    fun downloadAssets(job: JobRecord, assets: List<ReleaseAsset>) {
        val ctx = appContext ?: return
        if (assets.isEmpty()) return
        synchronized(queueLock) {
            val includedIds = assets.mapTo(HashSet()) { it.id }
            assets.forEach { asset ->
                val isSub = asset.name.lowercase().substringAfterLast('.', "") in setOf("srt", "vtt", "ass", "ssa")
                enqueueSingleAssetLocked(ctx, job, asset, isSubtitle = isSub, parentVideoId = null)
                if (!isSub) {
                    val sub = job.subtitleAssetFor(asset.name)
                    if (sub != null && sub.id !in includedIds) {
                        enqueueSingleAssetLocked(
                            ctx,
                            job,
                            sub,
                            isSubtitle = true,
                            parentVideoId = "${job.jobId}:${asset.id}",
                        )
                    }
                }
            }
            pumpQueueLocked()
        }
    }

    fun downloadAsset(job: JobRecord, asset: ReleaseAsset, overrideId: String? = null) {
        val ctx = appContext ?: return
        synchronized(queueLock) {
            val isSub = asset.name.lowercase().substringAfterLast('.', "") in setOf("srt", "vtt", "ass", "ssa")
            enqueueSingleAssetLocked(ctx, job, asset, isSubtitle = isSub, parentVideoId = null, overrideId = overrideId)
            pumpQueueLocked()
        }
    }

    fun downloadSplitPackage(job: JobRecord, pkg: SplitPackage) {
        val ctx = appContext ?: return
        synchronized(queueLock) {
            enqueueSplitLocked(ctx, job, pkg)
            pumpQueueLocked()
        }
    }

    private fun pumpQueueLocked() {
        if (activeDownloadJobs.isNotEmpty()) return
        val ctx = appContext ?: return
        val next = _state.value.downloads
            .filter { it.state == DownloadItemState.Queued }
            .minByOrNull { it.queueOrder }
            ?: return
        launchQueuedItemLocked(ctx, next)
    }

    private fun launchQueuedItemLocked(ctx: Context, item: DownloadItem) {
        val initial = item.copy(
            state = DownloadItemState.Downloading,
            error = null,
            speedBps = 0L,
            updatedAtMs = System.currentTimeMillis(),
        )
        upsertDownload(initial)
        val cancelFlag = AtomicBoolean(false)
        val control = DownloadControlHandle()
        activeControlHandles[item.id] = control

        val dlJob = scope.launch {
            try {
                when {
                    item.id.startsWith("direct:") -> runDirectDownload(ctx, initial, control, cancelFlag)
                    item.id.contains(":split:") -> runSplitDownload(ctx, initial, control, cancelFlag)
                    else -> runAssetDownload(ctx, initial, control, cancelFlag)
                }
            } finally {
                synchronized(queueLock) {
                    activeControlHandles.remove(item.id)
                    activeDownloadJobs.remove(item.id)
                    pumpQueueLocked()
                }
            }
        }
        activeDownloadJobs[item.id] = dlJob to cancelFlag
    }

    private suspend fun runDirectDownload(
        ctx: Context,
        initial: DownloadItem,
        control: DownloadControlHandle,
        cancelFlag: AtomicBoolean,
    ) {
        val dlId = initial.id
        val url = initial.sourceUrl ?: metadataStore.load(dlId)?.sourceUrl
        if (url.isNullOrBlank()) {
            upsertDownload(initial.copy(state = DownloadItemState.Failed, speedBps = 0L, activeConnections = 0, error = "Download URL missing.", updatedAtMs = System.currentTimeMillis()))
            return
        }
        val partDir = File(ctx.filesDir, "dl_store/partial").apply { mkdirs() }
        val existingMeta = metadataStore.load(dlId)
        val tempFile = existingMeta?.partialFilePath?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(partDir, "${dlId.replace(':', '_')}.part")
        try {
            val meta = existingMeta?.copy(
                sourceUrl = url,
                connections = prefs.downloadConnections,
                queueOrder = initial.queueOrder,
            ) ?: DownloadMetadata(
                id = dlId,
                jobId = "direct",
                sourceKind = DownloadSourceKind.DirectUrl,
                saveName = initial.saveName,
                relPath = initial.relPath,
                sourceUrl = url,
                partialFilePath = tempFile.absolutePath,
                connections = prefs.downloadConnections,
                queueOrder = initial.queueOrder,
            )
            val outcome = makeDownloader().download(meta, control) { snap ->
                upsertDownload(
                    initial.copy(
                        state = DownloadItemState.Downloading,
                        downloadedBytes = snap.downloadedBytes,
                        sizeBytes = if (snap.totalBytes > 0L) snap.totalBytes else initial.sizeBytes,
                        speedBps = snap.speedBps,
                        etaSeconds = snap.etaSeconds,
                        activeConnections = snap.activeConnections,
                        segments = snap.segments,
                        maxConnections = meta.connections,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                    persist = false,
                )
            }
            applySegmentedOutcome(ctx, initial, meta, tempFile, outcome)
        } catch (t: Throwable) {
            val cancelled = cancelFlag.get() || control.cancelled.get() || t is CancellationException
            if (cancelled && _state.value.downloads.none { it.id == initial.id }) return
            upsertDownload(
                initial.copy(
                    state = if (cancelled) DownloadItemState.Cancelled else DownloadItemState.Failed,
                    speedBps = 0L,
                    activeConnections = 0,
                    error = if (cancelled) null else safeErr(t),
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
        }
    }

    private suspend fun runAssetDownload(
        ctx: Context,
        initial: DownloadItem,
        control: DownloadControlHandle,
        cancelFlag: AtomicBoolean,
    ) {
        val conn = _state.value.connection
        if (conn == null) {
            upsertDownload(initial.copy(state = DownloadItemState.Failed, speedBps = 0L, activeConnections = 0, error = "Not connected to GitHub.", updatedAtMs = System.currentTimeMillis()))
            return
        }
        val partDir = File(ctx.filesDir, "dl_store/partial").apply { mkdirs() }
        val existingMeta = metadataStore.load(initial.id)
        val tempFile = existingMeta?.partialFilePath?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(partDir, "${initial.jobId}_${initial.assetId}.part")
        try {
            val meta = existingMeta?.copy(
                expectedSha256 = initial.digest ?: existingMeta.expectedSha256,
                connections = prefs.downloadConnections,
                queueOrder = initial.queueOrder,
                relPath = initial.relPath,
                saveName = initial.saveName,
                isSubtitle = initial.isSubtitle,
                parentVideoId = initial.parentVideoId,
            ) ?: DownloadMetadata(
                id = initial.id,
                jobId = initial.jobId,
                sourceKind = DownloadSourceKind.GitHubReleaseAsset,
                assetId = initial.assetId,
                assetName = initial.assetName,
                saveName = initial.saveName,
                relPath = initial.relPath,
                owner = conn.storageOwner,
                repo = conn.storageRepo,
                totalBytes = initial.sizeBytes,
                expectedSha256 = initial.digest,
                partialFilePath = tempFile.absolutePath,
                connections = prefs.downloadConnections,
                queueOrder = initial.queueOrder,
                isSubtitle = initial.isSubtitle,
                parentVideoId = initial.parentVideoId,
            )
            val downloader = makeDownloader(patProvider = { currentPat() }, connOwner = conn.storageOwner, connRepo = conn.storageRepo)
            val outcome = downloader.download(meta, control) { snap ->
                upsertDownload(
                    initial.copy(
                        state = DownloadItemState.Downloading,
                        downloadedBytes = snap.downloadedBytes,
                        sizeBytes = if (snap.totalBytes > 0L) snap.totalBytes else initial.sizeBytes,
                        speedBps = snap.speedBps,
                        etaSeconds = snap.etaSeconds,
                        activeConnections = snap.activeConnections,
                        segments = snap.segments,
                        maxConnections = meta.connections,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                    persist = false,
                )
            }
            applySegmentedOutcome(ctx, initial, meta, tempFile, outcome)
        } catch (t: Throwable) {
            val cancelled = cancelFlag.get() || control.cancelled.get() || t is CancellationException
            if (cancelled && _state.value.downloads.none { it.id == initial.id }) return
            upsertDownload(
                initial.copy(
                    state = if (cancelled) DownloadItemState.Cancelled else DownloadItemState.Failed,
                    speedBps = 0L,
                    activeConnections = 0,
                    error = if (cancelled) null else safeErr(t),
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
            if (!cancelled) log("ERROR", "Download failed for ${initial.saveName}: ${safeErr(t)}")
        }
    }

    private fun applySegmentedOutcome(
        ctx: Context,
        initial: DownloadItem,
        meta: DownloadMetadata,
        tempFile: File,
        outcome: DownloadOutcome,
    ) {
        val currentState = synchronized(queueLock) {
            _state.value.downloads.firstOrNull { it.id == initial.id }?.state
        }
        if (currentState == null || (currentState == DownloadItemState.Cancelled && outcome !is DownloadOutcome.Completed)) {
            if (currentState == null) {
                runCatching { tempFile.delete() }
                metadataStore.delete(initial.id)
            }
            return
        }
        when (outcome) {
            is DownloadOutcome.Completed -> {
                val saveTarget = initial.relPath.ifBlank { initial.saveName }
                val mime = ActionsFormat.mimeForFileName(saveTarget)
                val (savedUri, displayPath) = saveVerifiedFile(ctx, tempFile, saveTarget, mime)
                tempFile.delete()
                metadataStore.delete(initial.id)
                val finalTotal = if (outcome.metadata.totalBytes > 0L) outcome.metadata.totalBytes else initial.sizeBytes
                upsertDownload(
                    initial.copy(
                        state = DownloadItemState.Done,
                        sizeBytes = finalTotal,
                        downloadedBytes = finalTotal,
                        speedBps = 0L,
                        activeConnections = 0,
                        segments = outcome.metadata.segments,
                        supportsRanges = outcome.metadata.supportsRanges,
                        savedUri = savedUri.toString(),
                        savedDisplayPath = displayPath,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                log("INFO", "Downloaded and verified $saveTarget (${ActionsFormat.formatBytes(finalTotal)}).")
            }
            is DownloadOutcome.Cancelled -> {
                upsertDownload(initial.copy(state = DownloadItemState.Cancelled, speedBps = 0L, activeConnections = 0, updatedAtMs = System.currentTimeMillis()))
            }
            is DownloadOutcome.Paused -> {
                synchronized(queueLock) {
                    val liveState = _state.value.downloads.firstOrNull { it.id == initial.id }?.state
                    val keepQueued = liveState == DownloadItemState.Queued
                    if (keepQueued) {
                        metadataStore.load(initial.id)?.let { m ->
                            metadataStore.save(
                                m.copy(
                                    status = DownloadStatus.Queued,
                                    bytesDownloaded = outcome.metadata.bytesDownloaded,
                                    segments = outcome.metadata.segments,
                                    supportsRanges = outcome.metadata.supportsRanges,
                                    totalBytes = if (outcome.metadata.totalBytes > 0L) outcome.metadata.totalBytes else m.totalBytes,
                                ),
                            )
                        }
                    }
                    upsertDownload(
                        initial.copy(
                            state = if (keepQueued) DownloadItemState.Queued else DownloadItemState.Paused,
                            downloadedBytes = outcome.metadata.bytesDownloaded,
                            sizeBytes = if (outcome.metadata.totalBytes > 0L) outcome.metadata.totalBytes else initial.sizeBytes,
                            segments = outcome.metadata.segments,
                            supportsRanges = outcome.metadata.supportsRanges,
                            maxConnections = outcome.metadata.connections,
                            speedBps = 0L,
                            activeConnections = 0,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }
            is DownloadOutcome.LinkExpired -> {
                upsertDownload(
                    initial.copy(
                        state = DownloadItemState.LinkExpired,
                        downloadedBytes = outcome.metadata.bytesDownloaded,
                        sizeBytes = if (outcome.metadata.totalBytes > 0L) outcome.metadata.totalBytes else initial.sizeBytes,
                        segments = outcome.metadata.segments,
                        supportsRanges = outcome.metadata.supportsRanges,
                        needsUserLinkUpdate = true,
                        speedBps = 0L,
                        activeConnections = 0,
                        error = outcome.reason,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
            }
            is DownloadOutcome.LinkChanged -> {
                upsertDownload(
                    initial.copy(
                        state = DownloadItemState.LinkExpired,
                        downloadedBytes = outcome.metadata.bytesDownloaded,
                        sizeBytes = if (outcome.metadata.totalBytes > 0L) outcome.metadata.totalBytes else initial.sizeBytes,
                        segments = outcome.metadata.segments,
                        supportsRanges = outcome.metadata.supportsRanges,
                        needsUserLinkUpdate = true,
                        speedBps = 0L,
                        activeConnections = 0,
                        error = outcome.reason,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
            }
            is DownloadOutcome.Failed -> {
                upsertDownload(
                    initial.copy(
                        state = if (outcome.isNetworkError) DownloadItemState.WaitingForNetwork else DownloadItemState.Failed,
                        downloadedBytes = outcome.metadata.bytesDownloaded,
                        sizeBytes = if (outcome.metadata.totalBytes > 0L) outcome.metadata.totalBytes else initial.sizeBytes,
                        segments = outcome.metadata.segments,
                        supportsRanges = outcome.metadata.supportsRanges,
                        speedBps = 0L,
                        activeConnections = 0,
                        error = outcome.error,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                if (!outcome.isNetworkError) log("ERROR", "Download failed for ${initial.saveName}: ${outcome.error}")
            }
        }
    }

    /**
     * Download a split output: fetch manifest with auth, verify all parts exist on the release,
     * resume/skip any already hash-verified cached parts, download remaining parts with auth,
     * verify each part's SHA-256, reassemble in order, verify final SHA-256, save, and delete parts.
     */
    private suspend fun runSplitDownload(
        ctx: Context,
        initial: DownloadItem,
        control: DownloadControlHandle,
        cancelFlag: AtomicBoolean,
    ) {
        val conn = _state.value.connection
        if (conn == null) {
            upsertDownload(initial.copy(state = DownloadItemState.Failed, speedBps = 0L, activeConnections = 0, error = "Not connected to GitHub.", updatedAtMs = System.currentTimeMillis()))
            return
        }
        val id = initial.id
        val baseName = id.substringAfter(":split:")
        val job = _state.value.jobs.firstOrNull { it.jobId == initial.jobId } ?: JobRecord(jobId = initial.jobId)
        val splitDir = File(ctx.cacheDir, "msd_split/${initial.jobId}/${ActionsFormat.sanitizeFileName(baseName)}").apply { mkdirs() }
        val manFile = File(splitDir, initial.assetName.ifBlank { "$baseName.manifest.json" })
        val reassembledTemp = File(splitDir, "${ActionsFormat.sanitizeFileName(baseName)}.reassembled")
        try {
            val pat = currentPat()
            if (!manFile.isFile || manFile.length() == 0L) {
                manFile.outputStream().use { out ->
                    client.downloadProcessingAsset(
                        pat = pat,
                        owner = conn.storageOwner,
                        repo = conn.storageRepo,
                        assetId = initial.assetId,
                        size = initial.sizeBytes,
                        digest = initial.digest,
                        target = out,
                        isCancelled = { cancelFlag.get() || control.cancelled.get() || control.paused.get() },
                    )
                }
            }
            val manifest = SplitManifest.fromJson(JSONObject(manFile.readText(Charsets.UTF_8)))
            val latestRel = runCatching { client.readProcessingRelease(pat, conn.storageOwner, conn.storageRepo, initial.jobId) }.getOrNull()
            val liveAssets = (latestRel?.let { job.withRelease(it).assets } ?: job.assets)
                .filter { it.state == "uploaded" }
                .associateBy { it.name }
            val missing = manifest.parts.map { it.name }.filter { it !in liveAssets }
            if (missing.isNotEmpty()) {
                throw IOException("Missing split part(s) on GitHub Release: ${missing.joinToString(", ")}")
            }
            var completedBytes = 0L
            val totalBytes = manifest.originalSize
            for (part in manifest.parts) {
                if (cancelFlag.get() || control.cancelled.get()) throw CancellationException("Download cancelled")
                if (control.paused.get()) throw PauseSignalException()
                val partFile = File(splitDir, part.name)
                if (SplitStorage.isPartAlreadyVerified(partFile, part.size, part.sha256)) {
                    completedBytes += part.size
                    upsertDownload(
                        initial.copy(
                            state = DownloadItemState.Downloading,
                            sizeBytes = totalBytes,
                            downloadedBytes = completedBytes,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                        persist = false,
                    )
                    continue
                }
                val asset = liveAssets.getValue(part.name)
                val partMetaId = "${id}_part_${part.name}"
                val existingPartMeta = metadataStore.load(partMetaId)
                if (existingPartMeta == null) {
                    partFile.delete()
                }
                val partControl = DownloadControlHandle()
                activeControlHandles[id] = partControl
                if (control.paused.get()) partControl.pause()
                if (control.cancelled.get()) partControl.cancel()
                val partMeta = existingPartMeta?.copy(
                    expectedSha256 = "sha256:${part.sha256}",
                    connections = prefs.downloadConnections,
                ) ?: DownloadMetadata(
                    id = partMetaId,
                    jobId = initial.jobId,
                    sourceKind = DownloadSourceKind.GitHubReleaseAsset,
                    assetId = asset.id,
                    assetName = asset.name,
                    saveName = part.name,
                    relPath = part.name,
                    owner = conn.storageOwner,
                    repo = conn.storageRepo,
                    totalBytes = part.size,
                    expectedSha256 = "sha256:${part.sha256}",
                    partialFilePath = partFile.absolutePath,
                    connections = prefs.downloadConnections,
                )
                val dl = makeDownloader(patProvider = { currentPat() }, connOwner = conn.storageOwner, connRepo = conn.storageRepo)
                val partOutcome = dl.download(partMeta, partControl) { snap ->
                    upsertDownload(
                        initial.copy(
                            state = DownloadItemState.Downloading,
                            sizeBytes = totalBytes,
                            downloadedBytes = completedBytes + snap.downloadedBytes,
                            speedBps = snap.speedBps,
                            etaSeconds = snap.etaSeconds,
                            activeConnections = snap.activeConnections,
                            segments = snap.segments,
                            maxConnections = partMeta.connections,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                        persist = false,
                    )
                }
                when (partOutcome) {
                    is DownloadOutcome.Completed -> metadataStore.delete(partMetaId)
                    is DownloadOutcome.Cancelled -> throw CancellationException("Download cancelled")
                    is DownloadOutcome.Paused -> throw PauseSignalException()
                    is DownloadOutcome.LinkExpired -> throw LinkExpiredException(null, partOutcome.reason)
                    is DownloadOutcome.LinkChanged -> throw LinkChangedException(partOutcome.reason)
                    is DownloadOutcome.Failed -> throw IOException(partOutcome.error)
                }
                if (!SplitStorage.isPartAlreadyVerified(partFile, part.size, part.sha256)) {
                    partFile.delete()
                    throw IOException("Downloaded split part ${part.name} failed SHA-256 verification.")
                }
                completedBytes += part.size
            }
            SplitStorage.reassembleParts(manifest, splitDir, reassembledTemp, removeParts = true)
            manFile.delete()
            val saveTarget = initial.relPath.ifBlank { initial.saveName }
            val mime = ActionsFormat.mimeForFileName(saveTarget)
            val (savedUri, displayPath) = saveVerifiedFile(ctx, reassembledTemp, saveTarget, mime)
            reassembledTemp.delete()
            splitDir.deleteRecursively()
            metadataStore.delete(id)
            upsertDownload(
                initial.copy(
                    state = DownloadItemState.Done,
                    sizeBytes = totalBytes,
                    downloadedBytes = totalBytes,
                    speedBps = 0L,
                    activeConnections = 0,
                    savedUri = savedUri.toString(),
                    savedDisplayPath = displayPath,
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
            log("INFO", "Downloaded, verified, and reassembled $saveTarget (${manifest.parts.size} parts).")
        } catch (t: Throwable) {
            val paused = t is PauseSignalException || control.paused.get() || activeControlHandles[id]?.paused?.get() == true
            val cancelled = !paused && (cancelFlag.get() || control.cancelled.get() || t is CancellationException)
            val expired = !paused && !cancelled && (t is LinkExpiredException || t is LinkChangedException)
            reassembledTemp.delete()
            if (expired) {
                metadataStore.load(id)?.let { meta ->
                    metadataStore.save(meta.copy(status = DownloadStatus.LinkExpired, needsUserLinkUpdate = true, expiryReason = t.message, updatedAtMs = System.currentTimeMillis()))
                }
            } else if (paused) {
                metadataStore.load(id)?.let { meta ->
                    metadataStore.save(meta.copy(status = DownloadStatus.Paused, updatedAtMs = System.currentTimeMillis()))
                }
            }
            upsertDownload(
                initial.copy(
                    state = when {
                        paused -> DownloadItemState.Paused
                        cancelled -> DownloadItemState.Cancelled
                        expired -> DownloadItemState.LinkExpired
                        else -> DownloadItemState.Failed
                    },
                    needsUserLinkUpdate = expired,
                    speedBps = 0L,
                    activeConnections = 0,
                    error = if (paused || cancelled) null else safeErr(t),
                    updatedAtMs = System.currentTimeMillis(),
                ),
            )
            if (!paused && !cancelled) log("ERROR", "Split download failed for ${initial.saveName}: ${safeErr(t)}")
        }
    }

    private fun saveVerifiedFile(ctx: Context, tempFile: File, saveName: String, mime: String): Pair<Uri, String> {
        val tree = Destinations.tree(ctx)
        if (tree != null) {
            val dest = Destinations.createInTree(ctx, tree, saveName, mime)
            try {
                tempFile.inputStream().use { input ->
                    ctx.contentResolver.openOutputStream(dest, "w")?.use { input.copyTo(it, bufferSize = 512 * 1024) }
                        ?: throw IOException("Cannot write to chosen folder")
                }
                return dest to Destinations.label(ctx)
            } catch (e: Exception) {
                Destinations.delete(ctx, dest)
                throw e
            }
        }
        return runCatching {
            val uri = SavedFolder.save(ctx, tempFile, saveName, mime)
            val folder = if (mime.startsWith("video/")) "Movies/MotionSalt Downscaler" else "Download/MotionSalt Downscaler"
            uri to folder
        }.getOrElse {
            val fallback = Destinations.createFallbackAppFile(ctx, saveName)
            File(fallback.path!!).outputStream().use { out -> tempFile.inputStream().use { it.copyTo(out, bufferSize = 512 * 1024) } }
            fallback to "App Downloads"
        }
    }

    fun updateDownloadLinkWithUrl(
        id: String,
        rawUrl: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val ctx = appContext ?: return onResult(false, "App not initialized")
        val normalized = LinkUpdate.normalizeUserLink(rawUrl)
            ?: return onResult(false, "Enter a valid HTTP(S) download link.")
        val item = _state.value.downloads.firstOrNull { it.id == id }
            ?: return onResult(false, "Download item not found.")
        scope.launch {
            try {
                val prober = makeProber()
                val probe = prober.probe(normalized)
                val meta = metadataStore.load(id)
                val partialFile = meta?.let { File(it.partialFilePath) }
                if (meta != null && partialFile != null && partialFile.isFile && meta.segments.any { it.downloadedBytes > 0L }) {
                    IntegrityVerifier.verifyLinkMatchesPartialFile(
                        transferClient = dlTransferClient,
                        newProbe = probe,
                        partialFile = partialFile,
                        oldMetadata = meta,
                    )
                    metadataStore.save(
                        LinkUpdate.applyUserLink(meta, normalized, System.currentTimeMillis()).copy(
                            resolvedUrl = probe.resolvedUrl,
                            etag = probe.etag ?: meta.etag,
                            lastModified = probe.lastModified ?: meta.lastModified,
                        ),
                    )
                }
                pendingLinkUpdates.remove(id)
                upsertDownload(
                    item.copy(
                        sourceUrl = normalized,
                        state = DownloadItemState.Paused,
                        needsUserLinkUpdate = false,
                        linkMismatchMessage = null,
                        error = null,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                withContext(Dispatchers.Main) { onResult(true, "Verified partial file matches. Resuming.") }
                resumeDownload(id)
            } catch (e: LinkChangedException) {
                val reason = e.message ?: "New link does not match existing partial download."
                pendingLinkUpdates[id] = PendingLinkUpdate(itemId = id, newUrl = normalized, reason = reason)
                upsertDownload(
                    item.copy(
                        state = DownloadItemState.LinkExpired,
                        needsUserLinkUpdate = true,
                        linkMismatchMessage = reason,
                        error = reason,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                withContext(Dispatchers.Main) { onResult(false, reason) }
            } catch (t: Throwable) {
                val msg = safeErr(t)
                withContext(Dispatchers.Main) { onResult(false, msg) }
            }
        }
    }

    fun updateDownloadLinkWithAsset(
        id: String,
        job: JobRecord,
        asset: ReleaseAsset,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val conn = _state.value.connection ?: return onResult(false, "Not connected to GitHub.")
        val item = _state.value.downloads.firstOrNull { it.id == id }
            ?: return onResult(false, "Download item not found.")
        scope.launch {
            try {
                val pat = currentPat()
                val prober = makeProber()
                val resolved = prober.resolveGitHubAssetUrl(pat, conn.storageOwner, conn.storageRepo, asset.id)
                val probe = prober.probe(resolved)
                val meta = metadataStore.load(id)
                val partialFile = meta?.let { File(it.partialFilePath) }
                if (meta != null && partialFile != null && partialFile.isFile && meta.segments.any { it.downloadedBytes > 0L }) {
                    IntegrityVerifier.verifyLinkMatchesPartialFile(
                        transferClient = dlTransferClient,
                        newProbe = probe,
                        partialFile = partialFile,
                        oldMetadata = meta,
                        newExpectedSha256 = asset.digest,
                    )
                    metadataStore.save(
                        LinkUpdate.applyFreshAsset(meta, asset.id, asset.name, System.currentTimeMillis()).copy(
                            jobId = job.jobId,
                            sourceKind = DownloadSourceKind.GitHubReleaseAsset,
                            owner = conn.storageOwner,
                            repo = conn.storageRepo,
                            expectedSha256 = asset.digest ?: meta.expectedSha256,
                            resolvedUrl = probe.resolvedUrl,
                            resolvedUrlFetchedAtMs = System.currentTimeMillis(),
                            etag = probe.etag ?: meta.etag,
                        ),
                    )
                }
                pendingLinkUpdates.remove(id)
                upsertDownload(
                    item.copy(
                        jobId = job.jobId,
                        assetId = asset.id,
                        assetName = asset.name,
                        sizeBytes = asset.sizeBytes,
                        digest = asset.digest,
                        state = DownloadItemState.Paused,
                        needsUserLinkUpdate = false,
                        linkMismatchMessage = null,
                        error = null,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                withContext(Dispatchers.Main) { onResult(true, "Matched existing partial file. Resuming.") }
                resumeDownload(id)
            } catch (e: LinkChangedException) {
                val reason = e.message ?: "Selected file does not match existing partial download."
                pendingLinkUpdates[id] = PendingLinkUpdate(itemId = id, newJob = job, newAsset = asset, reason = reason)
                upsertDownload(
                    item.copy(
                        state = DownloadItemState.LinkExpired,
                        needsUserLinkUpdate = true,
                        linkMismatchMessage = reason,
                        error = reason,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                withContext(Dispatchers.Main) { onResult(false, reason) }
            } catch (t: Throwable) {
                val msg = safeErr(t)
                withContext(Dispatchers.Main) { onResult(false, msg) }
            }
        }
    }

    fun dismissLinkMismatch(id: String) {
        pendingLinkUpdates.remove(id)
        _state.value.downloads.firstOrNull { it.id == id }?.let { item ->
            upsertDownload(item.copy(linkMismatchMessage = null))
        }
    }

    fun confirmRestartWithPendingLink(id: String) {
        val ctx = appContext ?: return
        val pending = pendingLinkUpdates.remove(id) ?: return restartDownloadConfirmed(id)
        val item = _state.value.downloads.firstOrNull { it.id == id } ?: return
        metadataStore.load(id)?.let { meta ->
            runCatching { File(meta.partialFilePath).delete() }
        }
        metadataStore.delete(id)
        val resetItem = item.copy(
            downloadedBytes = 0L,
            segments = emptyList(),
            needsUserLinkUpdate = false,
            linkMismatchMessage = null,
            error = null,
            state = DownloadItemState.Paused,
            updatedAtMs = System.currentTimeMillis(),
        )
        upsertDownload(resetItem)
        synchronized(queueLock) {
            if (!pending.newUrl.isNullOrBlank()) {
                enqueueDirectLocked(ctx, id, pending.newUrl, item.saveName)
            } else if (pending.newJob != null && pending.newAsset != null) {
                enqueueSingleAssetLocked(ctx, pending.newJob, pending.newAsset, item.isSubtitle, item.parentVideoId, overrideId = id)
            }
            pumpQueueLocked()
        }
    }

    fun retryDownload(item: DownloadItem) {
        val ctx = appContext ?: return
        synchronized(queueLock) {
            val cur = _state.value.downloads.firstOrNull { it.id == item.id } ?: item
            if (cur.state == DownloadItemState.Downloading || cur.state == DownloadItemState.Done) return
            val existingMeta = metadataStore.load(cur.id)
            if (existingMeta != null) {
                val order = if (cur.queueOrder > 0L) cur.queueOrder else nextQueueSeq.incrementAndGet()
                metadataStore.save(
                    existingMeta.copy(
                        status = DownloadStatus.Queued,
                        queueOrder = order,
                        errorMessage = null,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                upsertDownload(
                    cur.copy(
                        state = DownloadItemState.Queued,
                        queueOrder = order,
                        error = null,
                        speedBps = 0L,
                        activeConnections = 0,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
                pumpQueueLocked()
                return
            }
            if (cur.id.startsWith("direct:") && !cur.sourceUrl.isNullOrBlank()) {
                enqueueDirectLocked(ctx, cur.id, cur.sourceUrl!!, cur.saveName)
                pumpQueueLocked()
                return
            }
            val job = _state.value.jobs.firstOrNull { it.jobId == cur.jobId } ?: JobRecord(jobId = cur.jobId)
            if (cur.id.contains(":split:")) {
                val base = cur.id.substringAfter(":split:")
                val pkg = job.splitPackages.firstOrNull { it.baseName == base }
                    ?: SplitPackage(
                        baseName = base,
                        displayName = cur.saveName,
                        manifestAsset = if (cur.assetId > 0L) ReleaseAsset(cur.assetId, cur.assetName, cur.sizeBytes, "uploaded", cur.digest) else null,
                        partAssets = emptyList(),
                        missingParts = emptyList(),
                        totalBytes = cur.sizeBytes,
                        savePath = cur.relPath.ifBlank { cur.saveName },
                    )
                enqueueSplitLocked(ctx, job, pkg)
                pumpQueueLocked()
                return
            }
            val asset = ReleaseAsset(cur.assetId, cur.assetName, cur.sizeBytes, "uploaded", cur.digest)
            enqueueSingleAssetLocked(ctx, job, asset, cur.isSubtitle, cur.parentVideoId, overrideId = cur.id)
            pumpQueueLocked()
        }
    }

    /** R3: paste a new link for an expired download; the same partial file is verified and continued. */
    fun updateDownloadLink(id: String, rawUrl: String): Result<Unit> {
        val url = LinkUpdate.normalizeUserLink(rawUrl)
            ?: return Result.failure(IllegalArgumentException("That is not a valid http(s) link."))
        val meta = metadataStore.load(id)
            ?: return Result.failure(IllegalStateException("No saved partial download for this item."))
        metadataStore.save(LinkUpdate.applyUserLink(meta, url, System.currentTimeMillis()))
        log("INFO", "Link updated for ${meta.saveName}; verifying and continuing.")
        resumeDownload(id)
        return Result.success(Unit)
    }

    /** R3: continue an expired download from a freshly produced file already known to the app. */
    fun updateDownloadWithAsset(id: String, asset: ReleaseAsset): Result<Unit> {
        val meta = metadataStore.load(id)
            ?: return Result.failure(IllegalStateException("No saved partial download for this item."))
        metadataStore.save(LinkUpdate.applyFreshAsset(meta, asset.id, asset.name, System.currentTimeMillis()))
        _state.value.downloads.firstOrNull { it.id == id }?.let { upsertDownload(it.copy(assetId = asset.id, assetName = asset.name)) }
        resumeDownload(id)
        return Result.success(Unit)
    }

    /** Fresh assets of the same job that could replace an expired item (R3 "pick the freshly produced file"). */
    fun candidateAssetsFor(item: DownloadItem): List<ReleaseAsset> {
        val job = _state.value.jobs.firstOrNull { it.jobId == item.jobId } ?: return emptyList()
        return job.assets.filter { it.name.isNotBlank() && it.id != item.assetId }
    }

    /** R3: only call after the user confirmed in a dialog; this is the only path that drops a partial file. */
    fun restartDownloadConfirmed(id: String) {
        val meta = metadataStore.load(id)
        if (meta != null) {
            runCatching { File(meta.partialFilePath).delete() }
            metadataStore.save(LinkUpdate.resetForConfirmedRestart(meta, System.currentTimeMillis()))
        }
        _state.value.downloads.firstOrNull { it.id == id }?.let {
            upsertDownload(it.copy(state = DownloadItemState.Queued, downloadedBytes = 0L, segments = emptyList(), needsUserLinkUpdate = false, error = null))
            retryDownload(it)
        }
    }

    private fun registerNetworkCallback(ctx: Context) {
        if (networkCallbackRegistered) return
        val cm = runCatching { ctx.getSystemService(ConnectivityManager::class.java) }.getOrNull() ?: return
        runCatching {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(
                req,
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        resumeWaitingForNetwork()
                    }
                },
            )
            networkCallbackRegistered = true
        }
    }

    fun handleBootCompleted(@Suppress("UNUSED_PARAMETER") ctx: Context) {
        resumeWaitingForNetwork()
        synchronized(queueLock) {
            pumpQueueLocked()
        }
    }

    fun resumeWaitingForNetwork() {
        synchronized(queueLock) {
            val waiting = _state.value.downloads
                .filter { it.state == DownloadItemState.WaitingForNetwork }
                .sortedBy { it.queueOrder }
            waiting.forEach { item ->
                val order = if (item.queueOrder > 0L) item.queueOrder else nextQueueSeq.incrementAndGet()
                metadataStore.load(item.id)?.let { meta ->
                    metadataStore.save(meta.copy(status = DownloadStatus.Queued, queueOrder = order, errorMessage = null, updatedAtMs = System.currentTimeMillis()))
                }
                upsertDownload(item.copy(state = DownloadItemState.Queued, queueOrder = order, error = null, speedBps = 0L, activeConnections = 0, updatedAtMs = System.currentTimeMillis()))
            }
            pumpQueueLocked()
        }
    }

    fun pauseDownload(id: String) {
        synchronized(queueLock) {
            activeControlHandles[id]?.pause()
            _state.value.downloads.firstOrNull { it.id == id }?.let { cur ->
                if (cur.state == DownloadItemState.Downloading || cur.state == DownloadItemState.Queued || cur.state == DownloadItemState.WaitingForNetwork) {
                    metadataStore.load(id)?.let { meta ->
                        if (meta.status != DownloadStatus.Paused) {
                            metadataStore.save(meta.copy(status = DownloadStatus.Paused, updatedAtMs = System.currentTimeMillis()))
                        }
                    }
                    upsertDownload(cur.copy(state = DownloadItemState.Paused, speedBps = 0L, activeConnections = 0, updatedAtMs = System.currentTimeMillis()))
                }
            }
        }
    }

    fun resumeDownload(id: String) {
        val item = _state.value.downloads.firstOrNull { it.id == id } ?: return
        if (item.state == DownloadItemState.Downloading || item.state == DownloadItemState.Done || item.state == DownloadItemState.Queued) return
        retryDownload(item)
    }

    fun pauseAllDownloads() {
        synchronized(queueLock) {
            val nonActive = _state.value.downloads.filter {
                it.state == DownloadItemState.Queued || it.state == DownloadItemState.WaitingForNetwork
            }
            nonActive.forEach { cur ->
                metadataStore.load(cur.id)?.let { meta ->
                    metadataStore.save(meta.copy(status = DownloadStatus.Paused, updatedAtMs = System.currentTimeMillis()))
                }
                upsertDownload(cur.copy(state = DownloadItemState.Paused, speedBps = 0L, activeConnections = 0, updatedAtMs = System.currentTimeMillis()))
            }
            val active = _state.value.downloads.filter { it.state == DownloadItemState.Downloading }
            active.forEach { cur ->
                activeControlHandles[cur.id]?.pause()
                upsertDownload(cur.copy(state = DownloadItemState.Paused, speedBps = 0L, activeConnections = 0, updatedAtMs = System.currentTimeMillis()))
            }
        }
    }

    fun resumeAllDownloads() {
        synchronized(queueLock) {
            val toResume = _state.value.downloads
                .filter { it.state == DownloadItemState.Paused || it.state == DownloadItemState.WaitingForNetwork }
                .sortedBy { it.queueOrder }
            toResume.forEach { item ->
                val order = if (item.queueOrder > 0L) item.queueOrder else nextQueueSeq.incrementAndGet()
                metadataStore.load(item.id)?.let { meta ->
                    metadataStore.save(meta.copy(status = DownloadStatus.Queued, queueOrder = order, errorMessage = null, updatedAtMs = System.currentTimeMillis()))
                }
                upsertDownload(item.copy(state = DownloadItemState.Queued, queueOrder = order, error = null, speedBps = 0L, activeConnections = 0, updatedAtMs = System.currentTimeMillis()))
            }
            pumpQueueLocked()
        }
    }

    fun cancelDownload(id: String) {
        synchronized(queueLock) {
            activeControlHandles[id]?.cancel()
            activeDownloadJobs[id]?.let { (j, flag) ->
                flag.set(true)
                j.cancel()
            }
            metadataStore.load(id)?.let { meta ->
                runCatching { File(meta.partialFilePath).delete() }
            }
            metadataStore.delete(id)
            _state.value.downloads.firstOrNull { it.id == id }?.let { cur ->
                upsertDownload(cur.copy(state = DownloadItemState.Cancelled, speedBps = 0L, activeConnections = 0, updatedAtMs = System.currentTimeMillis()))
            }
        }
    }

    fun removeDownload(id: String) {
        cancelDownload(id)
        _state.update { s ->
            val next = s.downloads.filterNot { it.id == id }
            prefs.saveDownloadsCache(next)
            s.copy(downloads = next)
        }
    }

    fun clearFinishedDownloads() {
        _state.update { s ->
            val next = s.downloads.filter { it.isActiveOrPaused }
            prefs.saveDownloadsCache(next)
            s.copy(downloads = next)
        }
    }

    private fun isQueueBucket(item: DownloadItem): Boolean =
        item.state == DownloadItemState.Downloading ||
            item.state == DownloadItemState.Queued ||
            item.state == DownloadItemState.Paused ||
            item.state == DownloadItemState.WaitingForNetwork ||
            item.state == DownloadItemState.LinkExpired

    private fun sortDownloadsForQueue(list: List<DownloadItem>): List<DownloadItem> {
        val activeBucket = list.filter(::isQueueBucket)
            .sortedWith(compareBy<DownloadItem> { it.queueOrder }.thenBy { it.updatedAtMs })
        val doneBucket = list.filterNot(::isQueueBucket)
            .sortedByDescending { it.updatedAtMs }
        return activeBucket + doneBucket
    }

    private fun upsertDownload(item: DownloadItem, persist: Boolean = true) {
        _state.update { s ->
            val list = s.downloads.toMutableList()
            val idx = list.indexOfFirst { it.id == item.id }
            if (idx >= 0) list[idx] = item else list.add(0, item)
            val sorted = sortDownloadsForQueue(list)
            if (persist) prefs.saveDownloadsCache(sorted)
            s.copy(downloads = sorted)
        }
    }

    fun openDownloaded(context: Context, item: DownloadItem): Boolean {
        val uri = item.savedUri?.let(Uri::parse) ?: return false
        return runCatching {
            val shareUri = Destinations.shareable(context, uri)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(shareUri, ActionsFormat.mimeForFileName(item.saveName))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.isSuccess
    }

    fun shareDownloaded(context: Context, item: DownloadItem): Boolean {
        val uri = item.savedUri?.let(Uri::parse) ?: return false
        return runCatching {
            val shareUri = Destinations.shareable(context, uri)
            val intent = Intent(Intent.ACTION_SEND)
                .setType(ActionsFormat.mimeForFileName(item.saveName))
                .putExtra(Intent.EXTRA_STREAM, shareUri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(Intent.createChooser(intent, "Share ${item.saveName}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
    }

    private fun notifyUser(title: String, body: String, openDownloads: Boolean = false) {
        val ctx = appContext ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_DOWNLOADS, openDownloads)
        }
        val pi = PendingIntent.getActivity(
            ctx,
            if (openDownloads) 2 else 1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_brand)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify((title.hashCode() and 0x7fffffff), notif)
    }
}

class DuplicateJobException(val existingJobId: String, message: String) : Exception(message)

private class PauseSignalException : Exception("Download paused")
