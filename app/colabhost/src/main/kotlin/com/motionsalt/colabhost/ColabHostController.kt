package com.motionsalt.colabhost

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.ValueCallback
import android.graphics.Bitmap
import android.os.Message
import android.util.Log
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.motionsalt.core.COLAB_NOTEBOOK
import com.motionsalt.core.ColabAllowMode
import com.motionsalt.core.ColabHostAllowList
import com.motionsalt.core.ColabPageSignal
import com.motionsalt.core.ColabSignInCompletionDetector
import com.motionsalt.core.NavDecision
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class BlockedNavEvent(
    val host: String,
    val reason: String,
    val timestampMs: Long,
    val uri: String = "",
)

data class PendingNavChoice(
    val uri: String,
    val host: String,
    val reason: String,
)

data class ColabHostUiSnapshot(
    val activeAccount: ColabAccount? = null,
    val currentUrl: String = "",
    val pageTitle: String = "",
    val progress: Int = 0,
    val isLoading: Boolean = false,
    val keepAliveActive: Boolean = false,
    val multiProfileSupported: Boolean = true,
    val hasPopup: Boolean = false,
    val blockedEvents: List<BlockedNavEvent> = emptyList(),
)

/**
 * Clean facade for the :colabhost module:
 * - Create/restore/clear isolated per-account WebView profiles
 * - Load Colab / Google Sign-In URLs under a mode-aware navigation allow-list
 * - Detect Sign-In completion automatically so the account is saved and the view closes
 * - Observe connection card and Colab GPU/disconnect status (never scraping auth pages)
 * - Control background keep-alive (wake lock, Wi-Fi lock, WebView visibility guard)
 */
class ColabHostController(
    context: Context,
    private val profileEngine: ColabProfileEngine = ColabProfileEngine(context.applicationContext),
    private val locks: ColabKeepAliveLocks = ColabKeepAliveLocks(context.applicationContext),
    extraAllowedOrigins: Set<String> = emptySet(),
    private val callbacks: Callbacks = Callbacks(),
) {
    data class Callbacks(
        val onPairingDetected: (rawCodeOrUri: String) -> Unit = {},
        val onSignals: (List<ColabPageSignal>) -> Unit = {},
        val onExternalLink: (uri: String, host: String) -> Unit = { _, _ -> },
        val onBlockedNavigation: (BlockedNavEvent) -> Unit = {},
        val onExternalChoiceRequested: (PendingNavChoice) -> Unit = {},
        val onSignInCompleted: (finalUrl: String) -> Unit = {},
        val onKeepAliveChanged: (active: Boolean) -> Unit = {},
    )

    private val appContext = context.applicationContext
    private val allowList = ColabHostAllowList(extraAllowedOrigins)
    private val extraOrigins = extraAllowedOrigins
    private var mainWebView: ColabHostWebView? = null
    private var popupWebView: ColabHostWebView? = null
    private var allowMode: ColabAllowMode = ColabAllowMode.COLAB
    private val sessionAllowedHosts = linkedSetOf<String>()
    var launchFilePicker: ((Intent, (Array<Uri>?) -> Unit) -> Boolean)? = null
    private var cancelFilePicker: (() -> Unit)? = null
    private var signInCompletionDispatched = false

    private val _snapshot = MutableStateFlow(
        ColabHostUiSnapshot(multiProfileSupported = profileEngine.isMultiProfileSupported()),
    )
    val snapshot: StateFlow<ColabHostUiSnapshot> = _snapshot.asStateFlow()

    val webView: ColabHostWebView?
        get() = mainWebView

    val activePopupWebView: WebView?
        get() = popupWebView

    val isWakeLockHeld: Boolean
        get() = locks.isWakeLockHeld

    val isWifiLockHeld: Boolean
        get() = locks.isWifiLockHeld

    fun createOrRestoreProfile(account: ColabAccount): Boolean {
        return profileEngine.ensureProfile(account.profileName)
    }

    fun openSignIn(account: ColabAccount, startUrl: String = GOOGLE_SIGNIN_URL) {
        allowMode = ColabAllowMode.SIGN_IN
        signInCompletionDispatched = false
        sessionAllowedHosts.clear()
        openUrlForAccount(account, startUrl, keepAlive = false)
    }

    fun openColab(account: ColabAccount, notebookUrl: String = COLAB_NOTEBOOK) {
        allowMode = ColabAllowMode.COLAB
        signInCompletionDispatched = false
        sessionAllowedHosts.clear()
        openUrlForAccount(account, notebookUrl, keepAlive = true)
    }

    fun openUrlForAccount(account: ColabAccount, url: String, keepAlive: Boolean) {
        val currentAcc = _snapshot.value.activeAccount
        if (mainWebView == null || currentAcc?.profileName != account.profileName) {
            rebuildWebViewFor(account)
        }
        setKeepAlive(keepAlive)
        loadUrl(url)
    }

    fun allowHostOnceAndLoad(host: String, url: String) {
        val normalized = host.lowercase().trimEnd('.')
        if (normalized.isNotEmpty()) {
            sessionAllowedHosts += normalized
        }
        loadUrl(url)
    }

    fun loadUrl(url: String) {
        val wv = mainWebView ?: return
        when (
            val decision = allowList.evaluate(
                rawUrl = url,
                isMainFrame = true,
                hasUserGesture = true,
                mode = allowMode,
                sessionAllowedHosts = sessionAllowedHosts,
            )
        ) {
            NavDecision.Allow -> {
                _snapshot.update { it.copy(currentUrl = url, isLoading = true, progress = 10) }
                cancelFilePicker?.invoke()
                wv.loadUrl(url)
            }
            is NavDecision.InterceptPairing -> {
                callbacks.onPairingDetected(decision.rawUri)
            }
            is NavDecision.OpenExternal -> {
                callbacks.onExternalLink(decision.uri, decision.host)
                callbacks.onExternalChoiceRequested(PendingNavChoice(decision.uri, decision.host, "external_link"))
            }
            is NavDecision.Block -> {
                recordBlocked(decision.host, decision.reason, decision.uri, isMainFrame = true)
            }
        }
    }

    fun reload() {
        mainWebView?.let { wv ->
            _snapshot.update { it.copy(isLoading = true, progress = 15) }
            cancelFilePicker?.invoke()
            wv.reload()
        }
    }

    fun goBack(): Boolean {
        val popup = popupWebView
        if (popup != null) {
            if (popup.canGoBack()) {
                popup.goBack()
            } else {
                closePopup()
            }
            return true
        }
        val wv = mainWebView ?: return false
        if (wv.canGoBack()) {
            cancelFilePicker?.invoke()
            wv.goBack()
            return true
        }
        return false
    }

    fun closePopup() {
        popupWebView?.let(::destroyWebView)
        popupWebView = null
        _snapshot.update { it.copy(hasPopup = false) }
    }

    fun setKeepAlive(enabled: Boolean) {
        mainWebView?.keepAliveActive = enabled
        if (enabled) {
            locks.acquire()
            mainWebView?.let {
                runCatching {
                    it.onResume()
                    it.resumeTimers()
                }
            }
        } else {
            locks.release()
        }
        _snapshot.update { it.copy(keepAliveActive = enabled) }
        callbacks.onKeepAliveChanged(enabled)
    }

    fun clearProfile(account: ColabAccount): Boolean {
        if (_snapshot.value.activeAccount?.id == account.id) {
            stopSession()
        }
        return profileEngine.deleteProfile(account.profileName)
    }

    fun clearAllProfiles(accounts: List<ColabAccount>) {
        stopSession()
        profileEngine.deleteAllProfiles(accounts.map { it.profileName })
    }

    fun stopSession() {
        closePopup()
        setKeepAlive(false)
        sessionAllowedHosts.clear()
        signInCompletionDispatched = false
        allowMode = ColabAllowMode.COLAB
        mainWebView?.let(::destroyWebView)
        mainWebView = null
        _snapshot.update {
            ColabHostUiSnapshot(multiProfileSupported = profileEngine.isMultiProfileSupported())
        }
    }

    private fun rebuildWebViewFor(account: ColabAccount) {
        closePopup()
        mainWebView?.let(::destroyWebView)
        val wv = ColabHostWebView(appContext)
        if (!profileEngine.isMultiProfileSupported() &&
            _snapshot.value.activeAccount != null &&
            _snapshot.value.activeAccount?.id != account.id
        ) {
            profileEngine.clearFallbackStorage()
        }
        profileEngine.applyProfile(wv, account.profileName)
        wireMainWebView(wv, account)
        mainWebView = wv
        _snapshot.update {
            it.copy(
                activeAccount = account,
                currentUrl = "",
                pageTitle = "",
                progress = 0,
                isLoading = false,
                multiProfileSupported = profileEngine.isMultiProfileSupported(),
            )
        }
    }

    private fun destroyWebView(wv: ColabHostWebView) {
        if (wv === mainWebView) cancelFilePicker?.invoke()
        runCatching {
            wv.keepAliveActive = false
            wv.stopLoading()
            wv.clearCache(true)
            wv.clearHistory()
            ColabPageObserver.uninstall(wv)
            wv.webChromeClient = null
            (wv.parent as? android.view.ViewGroup)?.removeView(wv)
            wv.destroy()
        }
    }

    private fun wireMainWebView(wv: ColabHostWebView, account: ColabAccount) {
        ColabPageObserver.install(wv, extraOrigins) { signals ->
            dispatchSignals(signals)
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url?.toString().orEmpty()
                return handleNavigationDecision(
                    allowList.evaluate(
                        rawUrl = url,
                        isMainFrame = request.isForMainFrame,
                        hasUserGesture = request.hasGesture(),
                        mode = allowMode,
                        sessionAllowedHosts = sessionAllowedHosts,
                    ),
                    isMainFrame = request.isForMainFrame,
                )
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                cancelFilePicker?.invoke()
                _snapshot.update { it.copy(currentUrl = url, isLoading = true, progress = 15) }
                checkSignInCompletion(url)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank()) {
                    _snapshot.update { it.copy(currentUrl = url) }
                    checkSignInCompletion(url)
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                _snapshot.update {
                    it.copy(
                        currentUrl = url,
                        pageTitle = view.title.orEmpty(),
                        isLoading = false,
                        progress = 100,
                    )
                }
                checkSignInCompletion(url)
                ColabPageObserver.runFallbackScanIfAllowed(view, url, allowList) { signals ->
                    dispatchSignals(signals)
                }
            }
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                _snapshot.update { it.copy(progress = newProgress, isLoading = newProgress < 100) }
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                if (!title.isNullOrBlank()) {
                    _snapshot.update { it.copy(pageTitle = title) }
                }
            }

            override fun onShowFileChooser(
                view: WebView, result: ValueCallback<Array<Uri>>, params: FileChooserParams,
            ): Boolean {
                val page = view.url
                val launcher = launchFilePicker
                if (view !== mainWebView || page == null || !_snapshot.value.keepAliveActive ||
                    allowMode != ColabAllowMode.COLAB || !allowList.isObserverAllowedOrigin(page) ||
                    launcher == null || cancelFilePicker != null ||
                    params.mode !in listOf(FileChooserParams.MODE_OPEN, FileChooserParams.MODE_OPEN_MULTIPLE)
                ) {
                    result.onReceiveValue(null)
                    return true
                }
                var pending = true
                val finish: (Array<Uri>?) -> Unit = { files ->
                    if (pending) {
                        pending = false
                        cancelFilePicker = null
                        result.onReceiveValue(files.takeIf { mainWebView === view && view.url == page })
                    }
                }
                cancelFilePicker = { finish(null) }
                if (!launcher(colabDocumentIntent(params.acceptTypes, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE), finish)) {
                    finish(null)
                }
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                if (resultMsg == null || !isUserGesture) {
                    recordBlocked("popup", "unsolicited_popup_blocked", "", isMainFrame = false)
                    return false
                }
                closePopup()
                val popup = ColabHostWebView(appContext)
                profileEngine.applyProfile(popup, account.profileName)
                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        val url = request.url?.toString().orEmpty()
                        return when (
                            val d = allowList.evaluate(
                                rawUrl = url,
                                isMainFrame = true,
                                hasUserGesture = request.hasGesture(),
                                mode = allowMode,
                                sessionAllowedHosts = sessionAllowedHosts,
                            )
                        ) {
                            NavDecision.Allow -> false
                            is NavDecision.InterceptPairing -> {
                                callbacks.onPairingDetected(d.rawUri)
                                closePopup()
                                true
                            }
                            is NavDecision.OpenExternal -> {
                                callbacks.onExternalLink(d.uri, d.host)
                                callbacks.onExternalChoiceRequested(PendingNavChoice(d.uri, d.host, "external_link"))
                                closePopup()
                                true
                            }
                            is NavDecision.Block -> {
                                recordBlocked(d.host, d.reason, d.uri, isMainFrame = true)
                                closePopup()
                                true
                            }
                        }
                    }

                    override fun onPageFinished(v: WebView, url: String) {
                        checkSignInCompletion(url)
                    }
                }
                popup.webChromeClient = object : WebChromeClient() {
                    override fun onCloseWindow(window: WebView?) {
                        closePopup()
                    }
                }
                popupWebView = popup
                _snapshot.update { it.copy(hasPopup = true) }
                val transport = resultMsg.obj as? WebView.WebViewTransport
                transport?.webView = popup
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                closePopup()
            }
        }
    }

    fun evaluateNavigationForTest(
        url: String,
        isMainFrame: Boolean,
        hasUserGesture: Boolean,
        mode: ColabAllowMode = allowMode,
    ): Boolean {
        return handleNavigationDecision(
            allowList.evaluate(
                rawUrl = url,
                isMainFrame = isMainFrame,
                hasUserGesture = hasUserGesture,
                mode = mode,
                sessionAllowedHosts = sessionAllowedHosts,
            ),
            isMainFrame = isMainFrame,
        )
    }

    fun processUrlChangeForTest(url: String) {
        _snapshot.update { it.copy(currentUrl = url) }
        checkSignInCompletion(url)
    }

    private fun checkSignInCompletion(url: String) {
        if (allowMode != ColabAllowMode.SIGN_IN || signInCompletionDispatched) return
        if (ColabSignInCompletionDetector.isSignInCompleteUrl(url)) {
            signInCompletionDispatched = true
            callbacks.onSignInCompleted(url)
        }
    }

    private fun handleNavigationDecision(decision: NavDecision, isMainFrame: Boolean): Boolean {
        return when (decision) {
            NavDecision.Allow -> false
            is NavDecision.InterceptPairing -> {
                callbacks.onPairingDetected(decision.rawUri)
                true
            }
            is NavDecision.OpenExternal -> {
                callbacks.onExternalLink(decision.uri, decision.host)
                callbacks.onExternalChoiceRequested(PendingNavChoice(decision.uri, decision.host, "external_link"))
                true
            }
            is NavDecision.Block -> {
                recordBlocked(decision.host, decision.reason, decision.uri, isMainFrame)
                true
            }
        }
    }

    private fun dispatchSignals(signals: List<ColabPageSignal>) {
        signals.filterIsInstance<ColabPageSignal.PairingDetected>().forEach { p ->
            callbacks.onPairingDetected(p.code)
        }
        callbacks.onSignals(signals)
    }

    private fun recordBlocked(host: String, reason: String, uri: String, isMainFrame: Boolean) {
        val ev = BlockedNavEvent(
            host = host.ifBlank { "unknown" },
            reason = reason,
            timestampMs = System.currentTimeMillis(),
            uri = uri,
        )
        Log.i(TAG, "Blocked navigation host=${ev.host} reason=${ev.reason}")
        _snapshot.update { state ->
            state.copy(blockedEvents = (state.blockedEvents + ev).takeLast(20))
        }
        callbacks.onBlockedNavigation(ev)
        if (isMainFrame && uri.startsWith("https://", ignoreCase = true) && ev.host != "unknown") {
            callbacks.onExternalChoiceRequested(PendingNavChoice(uri, ev.host, reason))
        }
    }

    companion object {
        private const val TAG = "ColabHost"
        const val GOOGLE_SIGNIN_URL = "https://accounts.google.com/"
    }
}
