package com.motionsalt.downscaler.colab

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import com.motionsalt.colabhost.BlockedNavEvent
import com.motionsalt.colabhost.ColabAccount
import com.motionsalt.colabhost.ColabAccountStore
import com.motionsalt.colabhost.ColabHostController
import com.motionsalt.colabhost.ColabHostWebView
import com.motionsalt.colabhost.PendingNavChoice
import com.motionsalt.core.COLAB_NOTEBOOK
import com.motionsalt.core.ColabCardAndStatusDetector
import com.motionsalt.core.ColabPageSignal
import com.motionsalt.core.Protocol
import com.motionsalt.downscaler.SessionService
import com.motionsalt.downscaler.data.Phase
import com.motionsalt.downscaler.data.SessionRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ColabHostMode { Idle, SignIn, Colab }

data class ColabHostState(
    val accounts: List<ColabAccount> = emptyList(),
    val selectedAccountId: String? = null,
    val activeAccount: ColabAccount? = null,
    val mode: ColabHostMode = ColabHostMode.Idle,
    val isBrowserVisible: Boolean = false,
    val isSessionActive: Boolean = false,
    val hasWebView: Boolean = false,
    val currentUrl: String = "",
    val pageTitle: String = "",
    val progress: Int = 0,
    val isLoading: Boolean = false,
    val multiProfileSupported: Boolean = true,
    val hasPopup: Boolean = false,
    val showAccountsSheet: Boolean = false,
    val pendingSignInDraft: Boolean = false,
    val blockedHostNotice: String? = null,
    val pendingNavChoice: PendingNavChoice? = null,
    val externalOpenFailed: Boolean = false,
    val gpuUnavailableReason: String? = null,
    val runtimeDisconnectedReason: String? = null,
    val autoPairedSessionId: String? = null,
    val lastDetectedCode: String? = null,
    val privacyNoticeAccepted: Boolean = false,
)

object ColabHostManager {
    private lateinit var app: Application
    private lateinit var store: ColabAccountStore
    private lateinit var controller: ColabHostController
    private var initialized = false
    private var pendingDraftAccount: ColabAccount? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var snapshotJob: Job? = null
    private val _state = MutableStateFlow(ColabHostState())
    val state: StateFlow<ColabHostState> = _state.asStateFlow()

    val webView: ColabHostWebView?
        get() = if (initialized) controller.webView else null
    val popupWebView: WebView?
        get() = if (initialized) controller.activePopupWebView else null

    @Synchronized
    fun init(application: Application) {
        if (initialized) return
        app = application
        store = ColabAccountStore(application)
        controller = ColabHostController(
            context = application,
            callbacks = ColabHostController.Callbacks(
                onPairingDetected = { raw -> handlePairingDetected(raw) },
                onSignals = { signals -> handleSignals(signals) },
                onExternalLink = { uri, _ -> openExternalInSystemBrowser(uri) },
                onBlockedNavigation = { ev: BlockedNavEvent ->
                    _state.update { it.copy(blockedHostNotice = ev.host) }
                },
                onExternalChoiceRequested = { choice ->
                    _state.update { it.copy(pendingNavChoice = choice) }
                },
                onSignInCompleted = { _ -> finishSignIn() },
                onKeepAliveChanged = { active ->
                    _state.update { it.copy(isSessionActive = active) }
                },
            ),
        )
        initialized = true
        observeController()
        val accounts = store.listAccounts()
        val selected = SessionRepository.prefs.selectedColabAccountId?.takeIf { id -> accounts.any { it.id == id } } ?: accounts.firstOrNull()?.id
        _state.update {
            it.copy(
                accounts = accounts,
                selectedAccountId = selected,
                multiProfileSupported = controller.snapshot.value.multiProfileSupported,
                privacyNoticeAccepted = SessionRepository.prefs.colabPrivacyAccepted,
            )
        }
    }

    fun startAddAccountSignIn(nickname: String) {
        if (!initialized) return
        val draft = store.createDraft(nickname.ifBlank { "Google Account" })
        pendingDraftAccount = draft
        controller.createOrRestoreProfile(draft)
        controller.openSignIn(draft)
        syncSnapshot(draft, ColabHostMode.SignIn, browserVisible = true, sessionActive = false, closeSheet = true)
        _state.update { it.copy(pendingSignInDraft = true) }
    }

    fun finishSignIn() {
        if (!initialized) return
        val draft = pendingDraftAccount ?: return
        val committed = store.commitDraft(draft)
        pendingDraftAccount = null
        controller.stopSession()
        _state.update {
            it.copy(
                accounts = store.listAccounts(),
                selectedAccountId = committed.id,
                activeAccount = null,
                mode = ColabHostMode.Idle,
                isBrowserVisible = false,
                isSessionActive = false,
                hasWebView = false,
                pendingSignInDraft = false,
            )
        }
    }

    fun cancelSignIn() {
        if (!initialized) return
        val draft = pendingDraftAccount
        pendingDraftAccount = null
        controller.stopSession()
        if (draft != null) store.discardDraft(draft)
        _state.update {
            it.copy(
                accounts = store.listAccounts(),
                activeAccount = null,
                mode = ColabHostMode.Idle,
                isBrowserVisible = false,
                hasWebView = false,
                pendingSignInDraft = false,
            )
        }
    }

    fun selectAccount(accountId: String) {
        if (!initialized) return
        SessionRepository.prefs.selectedColabAccountId = accountId
        _state.update { it.copy(selectedAccountId = accountId) }
    }

    fun renameAccount(accountId: String, newName: String) {
        if (!initialized) return
        store.renameAccount(accountId, newName)
        _state.update { it.copy(accounts = store.listAccounts()) }
    }

    fun openColabForSelected(notebookUrl: String = COLAB_NOTEBOOK) {
        if (!initialized) return
        val accounts = store.listAccounts()
        val chosen = accounts.firstOrNull { it.id == _state.value.selectedAccountId } ?: accounts.firstOrNull()
        if (chosen == null) {
            _state.update { it.copy(showAccountsSheet = true) }
            return
        }
        openColabForAccount(chosen, notebookUrl)
    }

    fun openColabForAccount(account: ColabAccount, notebookUrl: String = COLAB_NOTEBOOK) {
        if (!initialized) return
        SessionRepository.prefs.selectedColabAccountId = account.id
        store.markUsed(account.id)
        controller.createOrRestoreProfile(account)
        controller.openColab(account, notebookUrl)
        SessionService.start(app)
        syncSnapshot(account, ColabHostMode.Colab, browserVisible = true, sessionActive = true, closeSheet = true, clearAlerts = true)
    }

    fun showBrowser() {
        if (!initialized) return
        if (controller.webView == null) {
            openColabForSelected()
            return
        }
        _state.update { it.copy(isBrowserVisible = true) }
    }

    fun minimizeBrowser() {
        if (!initialized) return
        controller.setKeepAlive(true)
        _state.update { it.copy(isBrowserVisible = false) }
    }

    fun reload() {
        if (initialized) controller.reload()
    }

    fun closePopup() {
        if (initialized) {
            controller.closePopup()
            syncFromController()
        }
    }

    fun openAccountsSheet() = _state.update { it.copy(showAccountsSheet = true) }
    fun closeAccountsSheet() = _state.update { it.copy(showAccountsSheet = false) }
    fun acceptPrivacyNotice() {
        if (!initialized) return
        SessionRepository.prefs.colabPrivacyAccepted = true
        _state.update { it.copy(privacyNoticeAccepted = true) }
    }

    fun openPendingHostInBrowser() {
        if (!initialized) return
        val choice = _state.value.pendingNavChoice ?: return
        _state.update { it.copy(pendingNavChoice = null, blockedHostNotice = null) }
        openExternalInSystemBrowser(choice.uri)
    }

    fun dismissBlockedNotice() {
        _state.update { it.copy(blockedHostNotice = null, pendingNavChoice = null, externalOpenFailed = false) }
    }

    fun dismissGpuBanner() = _state.update { it.copy(gpuUnavailableReason = null) }
    fun dismissDisconnectBanner() = _state.update { it.copy(runtimeDisconnectedReason = null) }

    fun stopColabSession() {
        if (!initialized) return
        val draft = pendingDraftAccount
        pendingDraftAccount = null
        controller.stopSession()
        if (draft != null) store.discardDraft(draft)
        _state.update {
            it.copy(
                accounts = store.listAccounts(),
                activeAccount = null,
                mode = ColabHostMode.Idle,
                isBrowserVisible = false,
                isSessionActive = false,
                hasWebView = false,
                currentUrl = "",
                pageTitle = "",
                progress = 0,
                isLoading = false,
                hasPopup = false,
                pendingSignInDraft = false,
                pendingNavChoice = null,
                blockedHostNotice = null,
                gpuUnavailableReason = null,
                runtimeDisconnectedReason = null,
                autoPairedSessionId = null,
                lastDetectedCode = null,
            )
        }
        val repoPhase = SessionRepository.state.value.phase
        if (!SessionRepository.prefs.sessionActive && (repoPhase == Phase.None || repoPhase == Phase.Disconnected || repoPhase == Phase.Ended)) {
            SessionService.stop(app)
        }
    }

    fun removeAccount(accountId: String) {
        if (!initialized) return
        if (_state.value.activeAccount?.id == accountId) stopColabSession()
        store.removeAccount(accountId)
        val remaining = store.listAccounts()
        _state.update {
            it.copy(
                accounts = remaining,
                selectedAccountId = it.selectedAccountId?.takeIf { sid -> remaining.any { a -> a.id == sid } } ?: remaining.firstOrNull()?.id,
            )
        }
    }

    fun removeAllAccounts() {
        if (!initialized) return
        val cur = store.listAccounts()
        stopColabSession()
        controller.clearAllProfiles(cur)
        store.removeAllAccounts()
        _state.update { it.copy(accounts = emptyList(), activeAccount = null, selectedAccountId = null) }
    }

    private fun handlePairingDetected(rawCodeOrUri: String) {
        val pairing = ColabCardAndStatusDetector.extractPairingCode(rawCodeOrUri) ?: return
        val encoded = Protocol.encode(pairing)
        val cur = _state.value
        if (cur.autoPairedSessionId == pairing.id && cur.lastDetectedCode == encoded) return
        _state.update {
            it.copy(
                autoPairedSessionId = pairing.id,
                lastDetectedCode = encoded,
                isBrowserVisible = false,
                runtimeDisconnectedReason = null,
            )
        }
        SessionRepository.connect(encoded, deepLink = false)
    }

    private fun handleSignals(signals: List<ColabPageSignal>) {
        for (signal in signals) {
            when (signal) {
                is ColabPageSignal.PairingDetected -> handlePairingDetected(signal.code)
                is ColabPageSignal.GpuUnavailable -> _state.update { it.copy(gpuUnavailableReason = signal.snippet) }
                is ColabPageSignal.RuntimeDisconnected -> {
                    val already = _state.value.runtimeDisconnectedReason != null
                    _state.update { it.copy(runtimeDisconnectedReason = signal.snippet) }
                    if (!already) SessionService.postColabDisconnectAlert(app, signal.snippet, _state.value.activeAccount?.nickname)
                }
                ColabPageSignal.CardStopped -> {
                    val reason = "The Colab notebook cell stopped."
                    val already = _state.value.runtimeDisconnectedReason != null
                    _state.update { it.copy(runtimeDisconnectedReason = reason) }
                    if (!already) SessionService.postColabDisconnectAlert(app, reason, _state.value.activeAccount?.nickname)
                }
            }
        }
    }

    private fun openExternalInSystemBrowser(uri: String) {
        val ok = runCatching {
            app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (!ok) _state.update { it.copy(externalOpenFailed = true) }
    }

    private fun syncSnapshot(
        account: ColabAccount,
        mode: ColabHostMode,
        browserVisible: Boolean,
        sessionActive: Boolean,
        closeSheet: Boolean,
        clearAlerts: Boolean = false,
    ) {
        val snap = controller.snapshot.value
        _state.update { s ->
            s.copy(
                accounts = store.listAccounts(),
                activeAccount = account,
                mode = mode,
                isBrowserVisible = browserVisible,
                isSessionActive = sessionActive,
                hasWebView = controller.webView != null,
                currentUrl = snap.currentUrl,
                pageTitle = snap.pageTitle,
                progress = snap.progress,
                isLoading = snap.isLoading,
                hasPopup = snap.hasPopup,
                multiProfileSupported = snap.multiProfileSupported,
                showAccountsSheet = if (closeSheet) false else s.showAccountsSheet,
                gpuUnavailableReason = if (clearAlerts) null else s.gpuUnavailableReason,
                runtimeDisconnectedReason = if (clearAlerts) null else s.runtimeDisconnectedReason,
                autoPairedSessionId = if (clearAlerts) null else s.autoPairedSessionId,
            )
        }
    }

    /** Mirrors every page-load change (progress, loading, title, URL) into the UI state for as long as the app runs. */
    private fun observeController() {
        snapshotJob?.cancel()
        snapshotJob = scope.launch {
            controller.snapshot.collect { snap ->
                _state.update { s ->
                    s.copy(
                        hasWebView = controller.webView != null,
                        currentUrl = snap.currentUrl,
                        pageTitle = snap.pageTitle,
                        progress = snap.progress,
                        isLoading = snap.isLoading,
                        hasPopup = snap.hasPopup,
                    )
                }
            }
        }
    }

    private fun syncFromController() {
        val snap = controller.snapshot.value
        _state.update { s ->
            s.copy(
                hasWebView = controller.webView != null,
                currentUrl = snap.currentUrl,
                pageTitle = snap.pageTitle,
                progress = snap.progress,
                isLoading = snap.isLoading,
                hasPopup = snap.hasPopup,
                isSessionActive = snap.keepAliveActive,
            )
        }
    }
}
