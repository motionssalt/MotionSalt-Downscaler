package com.motionsalt.downscaler.data

import android.app.Application
import com.motionsalt.core.ProcessPlan
import com.motionsalt.core.ActivityEntry
import com.motionsalt.core.Alert
import com.motionsalt.core.AlertInput
import com.motionsalt.core.AlertPlanner
import com.motionsalt.core.ConnectionHealthMonitor
import com.motionsalt.core.DiagnosticsReport
import com.motionsalt.core.DownloadSnapshot
import com.motionsalt.core.InputBatch
import com.motionsalt.core.TorrentItem
import com.motionsalt.core.Health
import com.motionsalt.core.OutputFileEntry
import com.motionsalt.core.Job
import com.motionsalt.core.JobConfigRequest
import com.motionsalt.core.LinkState
import com.motionsalt.core.LossVerdict
import com.motionsalt.core.LossVerdicts
import com.motionsalt.core.NotifyLedger
import com.motionsalt.core.Pairing
import com.motionsalt.core.PersistedSessionState
import com.motionsalt.core.Protocol
import com.motionsalt.core.ReconnectPolicy
import com.motionsalt.core.RuntimeDiagnostics
import com.motionsalt.core.RvAnswer
import com.motionsalt.core.SessionSnapshot
import com.motionsalt.core.SessionStateStore
import com.motionsalt.core.SetupStatus
import com.motionsalt.core.Step
import com.motionsalt.core.Verdict
import com.motionsalt.core.VerdictText
import com.motionsalt.core.VitalsStore
import com.motionsalt.core.classify
import com.motionsalt.downscaler.Api
import com.motionsalt.downscaler.ApiFailure
import com.motionsalt.downscaler.BuildConfig
import com.motionsalt.downscaler.SessionLogs
import com.motionsalt.downscaler.SessionService
import com.motionsalt.downscaler.collectSession
import com.motionsalt.downscaler.colab.ColabHostManager
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job as CoJob
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

enum class Phase { None, Connecting, Connected, Disconnected, Ended }

enum class ConnectIssue { BadCode, Unreachable, Unauthorized, Incompatible, Other }

data class SessionState(
    val phase: Phase = Phase.None,
    val pairing: Pairing? = null,
    val health: Health? = null,
    val setup: SetupStatus? = null,
    val runtimeDiagnostics: List<Pair<String, String>>? = null,
    val jobs: List<Job>? = null,
    val torrents: List<TorrentItem> = emptyList(),
    val batches: List<InputBatch> = emptyList(),
    val selectedBatchId: String? = null,
    val inputBusy: Boolean = false,
    val inputError: String? = null,
    val activityEntries: List<ActivityEntry> = emptyList(),
    val activityRev: Long = 0L,
    val latestLine: String? = null,
    val reachable: Boolean = true,
    val failures: Int = 0,
    val linkState: LinkState = LinkState.Live,
    val lastOkMs: Long = 0L,
    val lastRttMs: Long? = null,
    val reconnecting: Boolean = false,
    val reconnectFailed: Boolean = false,
    val issue: ConnectIssue? = null,
    val issueDetail: String? = null,
    val fromDeepLink: Boolean = false,
    val finishedJobId: String? = null,
    val verdict: Verdict? = null,
    val loss: LossVerdict? = null,
    val lastSignalMs: Long? = null,
    val lastState: String? = null,
    val diagnostics: String? = null,
    val stopConfirmVisible: Boolean = false,
    val stopInProgress: Boolean = false,
    val packaging: com.motionsalt.core.PackTask? = null,
    val outputFilesByJob: Map<String, List<OutputFileEntry>> = emptyMap(),
) {
    val activeJob: Job? get() = jobs?.firstOrNull { it.active }

    fun snapshot(nowMs: Long = System.currentTimeMillis()) = SessionSnapshot(
        reachable = reachable,
        failures = failures,
        health = health,
        setup = setup,
        job = activeJob ?: packaging?.asJob(),
        latestLine = latestLine,
        secondsSinceUpdate = if (lastOkMs == 0L) 0L else ((nowMs - lastOkMs) / 1000L).coerceAtLeast(0L),
        finishedJobId = finishedJobId,
        activeDownload = DownloadSnapshot(torrents, batches).activeNotification(),
    )
}

object SessionRepository {
    private lateinit var app: Application
    lateinit var prefs: AppPrefs; private set
    lateinit var logs: SessionLogs; private set
    lateinit var vitals: VitalsStore; private set
    lateinit var stateStore: SessionStateStore; private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _state = MutableStateFlow(SessionState())
    val state: StateFlow<SessionState> = _state
    private val _logTick = MutableStateFlow(0L)
    val logTick: StateFlow<Long> = _logTick

    private var loop: CoJob? = null
    private var logJob: CoJob? = null
    private var alertPlanner: AlertPlanner? = null
    private val linkMonitor = ConnectionHealthMonitor()
    private val kicks = Channel<Unit>(Channel.CONFLATED)

    @Volatile var startService = true
    @Volatile var pollMs = 2200L
    @Volatile var rendezvousEveryMs = 10_000L

    fun init(application: Application) {
        if (::app.isInitialized) return
        app = application
        prefs = AppPrefs(application)
        logs = SessionLogs(application)
        vitals = VitalsStore(File(application.filesDir, "vitals"))
        stateStore = SessionStateStore(File(application.filesDir, "session_state.json"))
        val ledger = NotifyLedger(prefs.notifyLedger) { serialized -> prefs.notifyLedger = serialized }
        alertPlanner = AlertPlanner(ledger)
        GitHubDownloadManager.init(application, prefs)
    }

    fun restoreOnStartup() {
        if (!::stateStore.isInitialized) return
        val saved = stateStore.load()
        if (saved.jobs.isNotEmpty()) {
            _state.update { it.copy(jobs = saved.jobs) }
        }
        val code = saved.pairingCode ?: prefs.lastCode
        if (saved.sessionActive && !code.isNullOrBlank()) {
            connect(code, deepLink = false)
        }
    }

    val hasSaved get() = prefs.lastCode != null
    fun kick() { kicks.trySend(Unit) }
    fun clearIssue() { if (_state.value.phase == Phase.None && _state.value.issue != null) _state.value = SessionState() }

    fun snapshot() = _state.value.snapshot()

    fun pendingAlerts(): List<Alert> {
        val planner = alertPlanner ?: return emptyList()
        val st = _state.value
        val sid = st.pairing?.id ?: return emptyList()
        return planner.plan(
            AlertInput(
                sessionId = sid,
                connected = st.phase == Phase.Connected,
                ended = st.phase == Phase.Ended,
                endedText = st.loss?.text,
                reachable = st.reachable,
                failures = st.failures,
                setupState = st.health?.setupState,
                jobs = st.jobs,
                nowMs = System.currentTimeMillis(),
                torrents = st.torrents,
                batches = st.batches,
                diskFreeGb = st.health?.diskFreeGb,
            ),
        )
    }

    fun connect(rawCode: String, deepLink: Boolean = false) {
        val parsed = runCatching { Protocol.parse(rawCode) }.getOrElse {
            _state.value = SessionState(phase = Phase.None, issue = ConnectIssue.BadCode, issueDetail = it.message, fromDeepLink = deepLink)
            return
        }
        val normalized = Protocol.encode(parsed)
        prefs.lastCode = normalized
        prefs.sessionActive = true
        linkMonitor.reset()
        loop?.cancel()
        logJob?.cancel()
        _state.update {
            val sameSession = it.pairing?.id == parsed.id
            it.copy(
                phase = Phase.Connecting,
                pairing = parsed,
                health = if (sameSession) it.health else null,
                setup = if (sameSession) it.setup else null,
                runtimeDiagnostics = if (sameSession) it.runtimeDiagnostics else null,
                issue = null,
                issueDetail = null,
                fromDeepLink = deepLink,
                reconnecting = false,
                reconnectFailed = false,
            )
        }
        persistCurrentState(normalized, true)
        if (startService && ::app.isInitialized) SessionService.start(app)

        loop = scope.launch {
            try {
                var activePair = parsed
                val h = handshake(activePair)
                vitals.open(activePair.id)
                _state.update {
                    it.copy(
                        phase = Phase.Connected,
                        pairing = activePair,
                        health = h,
                        reachable = true,
                        failures = 0,
                        lastOkMs = System.currentTimeMillis(),
                    )
                }
                GitHubDownloadManager.syncConfigToColab(activePair)
                startLogCollector(activePair)
                pollLoop(activePair)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiFailure) {
                val issue = when {
                    e.offline -> ConnectIssue.Unreachable
                    e.http == 401 || e.http == 403 -> ConnectIssue.Unauthorized
                    else -> ConnectIssue.Other
                }
                _state.update {
                    it.copy(
                        phase = Phase.None,
                        issue = issue,
                        issueDetail = e.message,
                    )
                }
            }
        }
    }

    private suspend fun handshake(pair: Pairing): Health {
        val raw = Api.call(pair, "/health")
        val apiVer = raw.optString("api_version", "1.0.0")
        val minApp = raw.optString("min_app_version", "1.0.0")
        val compatErr = Protocol.compatibility(apiVer, minApp, BuildConfig.VERSION_NAME)
        if (compatErr != null) throw ApiFailure(426, "incompatible", compatErr)
        return Health.parse(raw)
    }

    private fun startLogCollector(pair: Pairing) {
        logJob?.cancel()
        logJob = scope.launch {
            collectSession(
                pair = pair,
                store = logs,
                onVitals = { v -> vitals.append(v) },
                onRx = { _state.update { it.copy(lastOkMs = System.currentTimeMillis()) } },
                update = { evs ->
                    _logTick.value = evs.maxOfOrNull { it.seq } ?: _logTick.value
                    val latest = evs.lastOrNull { it.kind != "heartbeat" }?.message
                    if (!latest.isNullOrBlank()) _state.update { it.copy(latestLine = latest) }
                },
            )
        }
    }

    private suspend fun pollLoop(initialPair: Pairing) {
        var currentPair = initialPair
        var failures = 0
        var lostSinceMs = 0L
        var lastRvMs = 0L
        var knownRv: RvAnswer? = null
        var knownRvAt = 0L

        while (coroutineContext.isActive) {
            val t0 = System.currentTimeMillis()
            try {
                val h = Health.parse(Api.call(currentPair, "/health"))
                val rtt = System.currentTimeMillis() - t0
                failures = 0
                lostSinceMs = 0L

                val setupRaw = runCatching { Api.call(currentPair, "/setup/status") }.getOrNull()
                val setup = setupRaw?.let { SetupStatus.parse(it) }

                val actRaw = runCatching { Api.call(currentPair, "/activity?after_rev=${_state.value.activityRev}") }.getOrNull()
                val newEntries = actRaw?.optJSONArray("entries")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> ActivityEntry.parse(o) } }
                } ?: emptyList()
                val clearedRev = actRaw?.optLong("cleared_rev", 0L) ?: 0L
                val actRev = actRaw?.optLong("rev", _state.value.activityRev) ?: _state.value.activityRev
                val actLatest = actRaw?.optString("latest_line")?.takeIf { it.isNotBlank() }

                val dlRaw = runCatching { Api.call(currentPair, "/inputs/downloads") }.getOrNull()
                val dlSnap = dlRaw?.let { DownloadSnapshot.parse(it) }

                val xferRaw = runCatching { Api.call(currentPair, "/transfers") }.getOrNull()
                val xferList = xferRaw?.optJSONArray("transfers")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                } ?: emptyList()
                if (xferList.isNotEmpty()) GitHubDownloadManager.syncFromColabTransfers(xferList)
                val jobsRaw = runCatching { Api.call(currentPair, "/jobs") }.getOrNull()
                val jobs = jobsRaw?.optJSONArray("jobs")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> Job.parse(o) } }
                }

                val now = System.currentTimeMillis()
                val link = linkMonitor.evaluate(now, now, rtt, 0, true)
                _state.update { s ->
                    val mergedActivity = mergeActivity(s.activityEntries, newEntries, clearedRev, s.activityRev)
                    s.copy(
                        health = h,
                        setup = setup ?: s.setup,
                        jobs = jobs ?: s.jobs,
                        torrents = dlSnap?.torrents ?: s.torrents,
                        batches = dlSnap?.batches ?: s.batches,
                        selectedBatchId = s.selectedBatchId ?: dlSnap?.batches?.firstOrNull { it.state == "ready" }?.id,
                        activityEntries = mergedActivity,
                        activityRev = actRev,
                        latestLine = actLatest ?: s.latestLine,
                        reachable = true,
                        failures = 0,
                        linkState = link,
                        lastOkMs = now,
                        lastRttMs = rtt,
                    )
                }
                persistCurrentState(Protocol.encode(currentPair), true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: ApiFailure) {
                failures++
                val now = System.currentTimeMillis()
                if (lostSinceMs == 0L) lostSinceMs = now
                val link = linkMonitor.evaluate(_state.value.lastOkMs, now, null, failures, true)
                _state.update { it.copy(reachable = false, failures = failures, linkState = link) }

                if (failures >= 3 && now - lastRvMs >= rendezvousEveryMs) {
                    lastRvMs = now
                    val rv = Api.rendezvous(currentPair)
                    if (rv != null) {
                        knownRv = rv
                        knownRvAt = now
                    }
                    when (val step = ReconnectPolicy.decide(currentPair.url, rv, (now - lostSinceMs) / 1000L)) {
                        is Step.Switch -> {
                            currentPair = currentPair.copy(url = step.url)
                            val updatedCode = Protocol.encode(currentPair)
                            prefs.lastCode = updatedCode
                            _state.update { it.copy(pairing = currentPair, failures = 0, reachable = true) }
                            persistCurrentState(updatedCode, true)
                            startLogCollector(currentPair)
                        }
                        Step.End -> {
                            endSession(knownRv, knownRvAt)
                            return
                        }
                        Step.Retry -> Unit
                    }
                }
            }
            withTimeoutOrNull(pollMs) { kicks.receive() }
        }
    }

    private fun mergeActivity(
        existing: List<ActivityEntry>,
        incoming: List<ActivityEntry>,
        clearedRev: Long,
        prevRev: Long,
    ): List<ActivityEntry> {
        val base = if (clearedRev > prevRev) emptyList() else existing
        if (incoming.isEmpty()) return base
        val map = LinkedHashMap<Long, ActivityEntry>(base.size + incoming.size)
        base.forEach { map[it.id] = it }
        incoming.forEach { map[it.id] = it }
        return map.values.toList().takeLast(2000)
    }

    private fun endSession(known: RvAnswer?, knownAt: Long) {
        logJob?.cancel()
        prefs.sessionActive = false
        val now = System.currentTimeMillis()
        val silent = known?.let { it.silentS + (now - knownAt) / 1000L }
        val cur = _state.value
        val samples = if (::vitals.isInitialized) vitals.samples() else emptyList()
        val workerVerdict = known?.let { k -> classify(k.diag, silent ?: 0L) }
        val loss = LossVerdicts.decide(
            samples,
            workerVerdict,
            known?.diag?.optBoolean("final") == true,
            fallbackSignalMs = silent?.let { s -> now - s * 1000L } ?: cur.lastOkMs.takeIf { it > 0L },
        )
        val secrets = listOfNotNull(cur.pairing?.token, prefs.lastCode)
        _state.update {
            it.copy(
                phase = Phase.Ended,
                reachable = false,
                reconnecting = false,
                verdict = workerVerdict,
                loss = loss,
                lastSignalMs = loss.lastSignalMs ?: it.lastOkMs.takeIf { t -> t > 0L },
                lastState = VerdictText.lastState(known?.diag),
                diagnostics = DiagnosticsReport.build(
                    BuildConfig.VERSION_NAME,
                    "Android ${android.os.Build.VERSION.RELEASE}, API ${android.os.Build.VERSION.SDK_INT}",
                    loss,
                    samples,
                    now,
                    known?.diag,
                    secrets,
                ),
            )
        }
        persistCurrentState(prefs.lastCode, false)
        loop?.cancel()
    }

    fun startSetup(retry: Boolean = false, step: String? = null) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            runCatching {
                val path = if (retry) "/setup/retry" else "/setup/start"
                val body = JSONObject().put("install_optional", true).apply {
                    if (step != null) put("step", step)
                }
                val res = Api.call(pair, path, "POST", body)
                _state.update { it.copy(setup = SetupStatus.parse(res)) }
                kick()
            }
        }
    }

    fun loadDiagnostics() {
        val pair = _state.value.pairing ?: return
        scope.launch {
            val rows = runCatching { RuntimeDiagnostics.rows(Api.call(pair, "/setup/diagnostics"), true) }
                .getOrElse { listOf("Connection" to "Diagnostics request failed: ${it.message}") }
            _state.update { it.copy(runtimeDiagnostics = rows) }
        }
    }

    fun setPackaging(task: com.motionsalt.core.PackTask?) = _state.update { it.copy(packaging = task) }

    /** Pause or resume the running torrent from the notification. */
    fun toggleTorrent() {
        val t = _state.value.torrents.firstOrNull { it.active } ?: return
        if (t.status == "paused") resumeTorrent(t.id) else pauseTorrent(t.id)
    }

    fun cancelActiveJob() {
        if (_state.value.activeJob == null && _state.value.packaging == null) {
            _state.value.torrents.firstOrNull { it.active }?.let { cancelTorrent(it.id); return }
            _state.value.batches.firstOrNull { it.active }?.let { cancelBatch(it.id); return }
        }
        if (_state.value.activeJob == null && _state.value.packaging != null) {
            com.motionsalt.downscaler.dl.Packaging.cancel()
            return
        }
        val pair = _state.value.pairing ?: return
        val active = _state.value.activeJob ?: return
        scope.launch {
            runCatching { Api.call(pair, "/jobs/${active.id}/cancel", "POST") }
            kick()
        }
    }

    fun tryReconnect() {
        val pair = _state.value.pairing ?: prefs.lastCode?.let { runCatching { Protocol.parse(it) }.getOrNull() } ?: return
        _state.update { it.copy(reconnecting = true, reconnectFailed = false) }
        scope.launch {
            repeat(3) { attempt ->
                try {
                    val rv = Api.rendezvous(pair)
                    val target = if (rv != null && rv.url != pair.url) pair.copy(url = rv.url) else pair
                    handshake(target)
                    connect(Protocol.encode(target))
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (_: ApiFailure) {
                    if (attempt < 2) delay(1200)
                }
            }
            _state.update { it.copy(reconnecting = false, reconnectFailed = true) }
        }
    }

    fun requestStopConfirmation() = _state.update { it.copy(stopConfirmVisible = true, stopInProgress = false) }
    fun dismissStopConfirmation() = _state.update { if (it.stopInProgress) it else it.copy(stopConfirmVisible = false) }

    fun leaveSessionRunning() {
        loop?.cancel()
        logJob?.cancel()
        prefs.sessionActive = false
        persistCurrentState(prefs.lastCode, false)
        _state.value = SessionState(phase = Phase.Disconnected)
        if (startService && ::app.isInitialized) SessionService.stop(app)
    }

    fun stopEverything() {
        if (_state.value.stopInProgress) return
        val pair = _state.value.pairing
        _state.update { it.copy(stopInProgress = true) }
        loop?.cancel()
        logJob?.cancel()
        prefs.lastCode = null
        prefs.sessionActive = false
        if (::stateStore.isInitialized) stateStore.clear()
        scope.launch {
            if (pair != null) {
                withTimeoutOrNull(6_000L) {
                    runCatching { Api.call(pair, "/shutdown", "POST", JSONObject().put("release_runtime", true)) }
                }
            }
            ColabHostManager.stopColabSession()
            if (::app.isInitialized) SessionService.stopAndClearAll(app)
            _state.value = SessionState(phase = Phase.Disconnected)
        }
    }

    private fun persistCurrentState(code: String?, active: Boolean) {
        if (!::stateStore.isInitialized) return
        val cur = _state.value
        stateStore.save(
            PersistedSessionState(
                pairingCode = code,
                sessionActive = active,
                selectedJobId = cur.activeJob?.id,
                jobs = cur.jobs ?: emptyList(),
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    fun clearInputError() {
        _state.update { it.copy(inputError = null) }
    }

    fun selectActiveBatch(batchId: String?) {
        _state.update { it.copy(selectedBatchId = batchId) }
    }

    fun submitLinks(urls: List<String>, connections: Int = prefs.downloadConnections, plan: ProcessPlan? = null) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            _state.update { it.copy(inputBusy = true, inputError = null) }
            try {
                val arr = JSONArray()
                urls.forEach { arr.put(it) }
                val body = JSONObject().put("urls", arr).put("connections", connections)
                if (plan != null) {
                    val nvenc = _state.value.setup?.capabilities?.nvenc == true
                    body.put("auto_process", plan.toAutoProcessJson(nvenc)).put("parallel", plan.parallelDownloads.coerceIn(1, 4))
                }
                val res = Api.call(pair, "/inputs/links", "POST", body)
                val b = InputBatch.parse(res)
                _state.update { it.copy(inputBusy = false, selectedBatchId = b.id) }
                kick()
            } catch (e: Exception) {
                _state.update { it.copy(inputBusy = false, inputError = e.message ?: "Failed to queue links") }
            }
        }
    }

    fun submitMagnet(uri: String, metadataTimeoutS: Double = 60.0) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            _state.update { it.copy(inputBusy = true, inputError = null) }
            try {
                Api.call(
                    pair,
                    "/inputs/torrent/magnet",
                    "POST",
                    JSONObject()
                        .put("uri", uri)
                        .put("torrent_ack", prefs.torrentRiskAccepted)
                        .put("metadata_timeout_s", metadataTimeoutS),
                )
                _state.update { it.copy(inputBusy = false) }
                kick()
            } catch (e: Exception) {
                _state.update { it.copy(inputBusy = false, inputError = e.message ?: "Failed to add magnet") }
            }
        }
    }

    fun uploadTorrent(filename: String, bytes: ByteArray, metadataTimeoutS: Double = 60.0) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            _state.update { it.copy(inputBusy = true, inputError = null) }
            try {
                Api.uploadMultipart(
                    pair = pair,
                    path = "/inputs/torrent/upload",
                    fileField = "file",
                    filename = filename,
                    bytes = bytes,
                    fields = mapOf(
                        "torrent_ack" to prefs.torrentRiskAccepted.toString(),
                        "metadata_timeout_s" to metadataTimeoutS.toString(),
                    ),
                )
                _state.update { it.copy(inputBusy = false) }
                kick()
            } catch (e: Exception) {
                _state.update { it.copy(inputBusy = false, inputError = e.message ?: "Failed to upload torrent") }
            }
        }
    }

    fun retryTorrentMetadata(tid: String) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            runCatching { Api.call(pair, "/inputs/torrent/$tid/retry_metadata", "POST") }
                .onFailure { e -> _state.update { it.copy(inputError = e.message) } }
            kick()
        }
    }

    fun selectTorrentFiles(tid: String, fileIndices: List<Int>, plan: ProcessPlan? = null) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            _state.update { it.copy(inputBusy = true, inputError = null) }
            try {
                val arr = JSONArray()
                fileIndices.forEach { arr.put(it) }
                val body = JSONObject().put("file_indices", arr)
                if (plan != null) body.put("auto_process", plan.toAutoProcessJson(_state.value.setup?.capabilities?.nvenc == true))
                Api.call(pair, "/inputs/torrent/$tid/select", "POST", body)
                _state.update { it.copy(inputBusy = false) }
                kick()
            } catch (e: Exception) {
                _state.update { it.copy(inputBusy = false, inputError = e.message ?: "Failed to start torrent download") }
            }
        }
    }

    fun pauseTorrent(tid: String) {
        val pair = _state.value.pairing ?: return
        scope.launch { runCatching { Api.call(pair, "/inputs/torrent/$tid/pause", "POST") }; kick() }
    }

    fun resumeTorrent(tid: String) {
        val pair = _state.value.pairing ?: return
        scope.launch { runCatching { Api.call(pair, "/inputs/torrent/$tid/resume", "POST") }; kick() }
    }

    fun cancelTorrent(tid: String) {
        val pair = _state.value.pairing ?: return
        scope.launch { runCatching { Api.call(pair, "/inputs/torrent/$tid/cancel", "POST") }; kick() }
    }

    fun importTorrentToBatch(tid: String, onReady: ((String) -> Unit)? = null) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            _state.update { it.copy(inputBusy = true, inputError = null) }
            try {
                val b = InputBatch.parse(Api.call(pair, "/inputs/torrent/$tid/import", "POST"))
                _state.update { it.copy(inputBusy = false, selectedBatchId = b.id) }
                kick()
                onReady?.invoke(b.id)
            } catch (e: Exception) {
                _state.update { it.copy(inputBusy = false, inputError = e.message ?: "Import failed") }
            }
        }
    }

    fun cancelBatch(bid: String) {
        val pair = _state.value.pairing ?: return
        scope.launch { runCatching { Api.call(pair, "/inputs/batches/$bid/cancel", "POST") }; kick() }
    }

    fun selectBatchItems(bid: String, selectedIds: List<String>? = null, selectAll: Boolean? = null) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            try {
                val body = JSONObject()
                if (selectAll != null) {
                    body.put("select_all", selectAll)
                } else if (selectedIds != null) {
                    val arr = JSONArray()
                    selectedIds.forEach { arr.put(it) }
                    body.put("selected_ids", arr)
                }
                val updated = InputBatch.parse(Api.call(pair, "/inputs/batches/$bid/select", "POST", body))
                _state.update { s ->
                    s.copy(batches = s.batches.map { if (it.id == bid) updated else it })
                }
            } catch (e: Exception) {
                _state.update { it.copy(inputError = e.message ?: "Selection update failed") }
            }
        }
    }

    fun startJob(config: JobConfigRequest, onStarted: (() -> Unit)? = null) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            _state.update { it.copy(inputBusy = true, inputError = null) }
            try {
                val created = Job.parse(Api.call(pair, "/jobs", "POST", config.toJson()))
                _state.update { s ->
                    s.copy(
                        inputBusy = false,
                        jobs = listOf(created) + (s.jobs ?: emptyList()).filterNot { it.id == created.id },
                    )
                }
                kick()
                onStarted?.invoke()
            } catch (e: Exception) {
                _state.update { it.copy(inputBusy = false, inputError = e.message ?: "Failed to start processing job") }
            }
        }
    }

    fun loadOutputFiles(jid: String, onError: ((String) -> Unit)? = null) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            try {
                val arr = Api.call(pair, "/files/$jid").optJSONArray("files") ?: JSONArray()
                val parsed = (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { OutputFileEntry.parse(it) }
                }
                _state.update { s -> s.copy(outputFilesByJob = s.outputFilesByJob + (jid to parsed)) }
            } catch (e: Exception) {
                onError?.invoke(e.message ?: "Could not load output files")
            }
        }
    }

    fun cancelJob(jid: String) {
        val pair = _state.value.pairing ?: return
        scope.launch {
            runCatching { Api.call(pair, "/jobs/$jid/cancel", "POST") }
            kick()
        }
    }
}
