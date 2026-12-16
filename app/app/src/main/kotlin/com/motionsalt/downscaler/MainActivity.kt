package com.motionsalt.downscaler

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.ui.AppRoot
import com.motionsalt.downscaler.ui.ActionsScreen
import com.motionsalt.downscaler.ui.theme.MsTheme

class MainActivity : ComponentActivity() {
    private var showDownloads by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        // Restart an interrupted queue now that the app is in the foreground.
        if (!BuildConfig.DEBUG && com.motionsalt.downscaler.dl.Downloads.store(this).next() != null) {
            com.motionsalt.downscaler.dl.DownloadService.send(this, com.motionsalt.downscaler.dl.DownloadService.ACTION_RUN)
        }
        setContent {
            var theme by remember { mutableStateOf(SessionRepository.prefs.theme) }
            var navStyle by remember { mutableStateOf(SessionRepository.prefs.navStyle) }
            MsTheme(choice = theme, dynamic = SessionRepository.prefs.dynamicColor) {
                if (BuildConfig.DEBUG) ActionsScreen() else AppRoot(
                    themeChoice = theme,
                    onThemeChange = { theme = it; SessionRepository.prefs.theme = it },
                    showDownloads = showDownloads,
                    navStyle = navStyle,
                    onNavStyleChange = { navStyle = it; SessionRepository.prefs.navStyle = it },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (BuildConfig.DEBUG) return
        if (intent?.getBooleanExtra(com.motionsalt.downscaler.dl.DownloadService.EXTRA_SHOW_DOWNLOADS, false) == true) showDownloads++
        val data = intent?.data ?: return
        if (data.scheme == "motionsalt-downscaler" && data.host == "connect") {
            val code = data.getQueryParameter("code") ?: data.toString()
            SessionRepository.connect(code, deepLink = true)
        }
    }
}
