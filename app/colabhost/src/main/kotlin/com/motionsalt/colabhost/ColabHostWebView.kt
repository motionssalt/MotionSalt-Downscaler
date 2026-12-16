package com.motionsalt.colabhost

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature

/**
 * Restricted WebView extracted from EverBrowse BrowserTab.kt for Google Colab and Sign-In.
 * Preserves hardware rendering, white opaque background, third-party cookies (for Colab iframes),
 * and non-inverted dark strategy, while keeping the genuine System WebView User-Agent (no spoofing)
 * and disabling file/download access.
 */
@SuppressLint("SetJavaScriptEnabled", "ViewConstructor")
class ColabHostWebView(
    context: Context,
) : WebView(context) {

    @Volatile
    var keepAliveActive: Boolean = false
        set(value) {
            field = value
            if (value) {
                runCatching {
                    onResume()
                    resumeTimers()
                }
            }
        }

    init {
        // Solid opaque background: DO NOT set Color.TRANSPARENT as it breaks hardware-accelerated
        // Canvas/WebGL/Monaco editor rendering in Colab on Android (from EverBrowse BrowserTab.kt).
        setBackgroundColor(Color.WHITE)
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        setInitialScale(0)

        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            loadsImagesAutomatically = true
            javaScriptCanOpenWindowsAutomatically = true
            mediaPlaybackRequiresUserGesture = false
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            useWideViewPort = true
            loadWithOverviewMode = true
            // Restricted browser: disallow local file/content URI access and downloads.
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            offscreenPreRaster = true
            textZoom = 100
            // Genuine WebView User-Agent preserved (no "; wv" stripping or browser imitation).
        }

        runCatching {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(this, true)
        }

        setDownloadListener { _, _, _, _, _ ->
            // Downloads disabled in Colab Host per restricted browser rules.
        }

        applyThemeDarkeningStrategy(isDark = false)
    }

    fun applyThemeDarkeningStrategy(isDark: Boolean) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                settings.isAlgorithmicDarkeningAllowed = false
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK_STRATEGY)) {
                @Suppress("DEPRECATION")
                WebSettingsCompat.setForceDarkStrategy(
                    settings,
                    WebSettingsCompat.DARK_STRATEGY_WEB_THEME_DARKENING_ONLY,
                )
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
                @Suppress("DEPRECATION")
                WebSettingsCompat.setForceDark(
                    settings,
                    if (isDark) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF,
                )
            }
        }
    }

    internal var lastEffectiveWindowVisibility: Int = View.VISIBLE
        private set

    internal fun dispatchWindowVisibilityForTest(visibility: Int) {
        onWindowVisibilityChanged(visibility)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        // Prevent Chromium WebContents from entering WasHidden / intensive JS timer throttling
        // while minimized or while the screen is off during an active Colab Host keep-alive session.
        val effective = if (keepAliveActive) View.VISIBLE else visibility
        lastEffectiveWindowVisibility = effective
        super.onWindowVisibilityChanged(effective)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        val effective = if (keepAliveActive) View.VISIBLE else visibility
        super.onVisibilityChanged(changedView, effective)
    }
}
