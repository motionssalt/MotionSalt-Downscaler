package com.motionsalt.downscaler

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.ui.AppRoot
import com.motionsalt.downscaler.ui.theme.MsTheme

class MainActivity : ComponentActivity() {
    private var openDownloadsSignal by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIntent(intent)
        setContent {
            var theme by remember { mutableStateOf(ActionsRepository.prefs.theme) }
            var dynamicColor by remember { mutableStateOf(ActionsRepository.prefs.dynamicColor) }
            MsTheme(choice = theme, dynamic = dynamicColor) {
                AppRoot(
                    themeChoice = theme,
                    onThemeChange = {
                        theme = it
                        ActionsRepository.prefs.theme = it
                    },
                    dynamicColor = dynamicColor,
                    onDynamicColorChange = {
                        dynamicColor = it
                        ActionsRepository.prefs.dynamicColor = it
                    },
                    openDownloadsSignal = openDownloadsSignal,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(ActionsRepository.EXTRA_OPEN_DOWNLOADS, false) == true) {
            openDownloadsSignal++
        }
    }
}
