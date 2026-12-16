package com.motionsalt.downscaler.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.theme.Ms
import com.motionsalt.downscaler.ui.theme.ThemeChoice

private enum class AppTab(val label: String, val icon: () -> ImageVector) {
    Jobs("Jobs", { MsIcons.Home }),
    NewJob("New job", { MsIcons.AddCircle }),
    Downloads("Downloads", { MsIcons.Download }),
    Settings("Settings", { MsIcons.Settings }),
}

@Composable
fun AppRoot(
    themeChoice: ThemeChoice,
    onThemeChange: (ThemeChoice) -> Unit,
    dynamicColor: Boolean,
    onDynamicColorChange: (Boolean) -> Unit,
    openDownloadsSignal: Int,
) {
    val state by ActionsRepository.state.collectAsState()
    var tab by rememberSaveable { mutableStateOf(AppTab.Jobs) }
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(openDownloadsSignal) {
        if (openDownloadsSignal > 0 && state.isConnected) {
            tab = AppTab.Downloads
        }
    }

    LaunchedEffect(state.notice) {
        val msg = state.notice ?: return@LaunchedEffect
        snackbar.showSnackbar(msg)
        ActionsRepository.clearNotice()
    }

    if (!state.isConnected) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
            color = MaterialTheme.colorScheme.background,
        ) {
            ConnectScreen(state = state)
        }
        return
    }

    NotificationPrompt()

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { t ->
                    val count = when (t) {
                        AppTab.Jobs -> state.activeJobsCount
                        AppTab.Downloads -> state.activeDownloadsCount
                        else -> 0
                    }
                    NavigationBarItem(
                        selected = tab == t,
                        onClick = {
                            if (t == AppTab.Jobs && tab == AppTab.Jobs) {
                                ActionsRepository.selectJob(null)
                            }
                            tab = t
                        },
                        icon = {
                            if (count > 0) {
                                BadgedBox(badge = { Badge { Text("$count") } }) {
                                    Icon(t.icon(), contentDescription = t.label)
                                }
                            } else {
                                Icon(t.icon(), contentDescription = t.label)
                            }
                        },
                        label = { Text(t.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (state.offline) {
                Surface(color = Ms.colors.warningContainer, contentColor = Ms.colors.onWarningContainer) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(MsIcons.CloudOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Offline — reconnecting to GitHub automatically…",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when (tab) {
                    AppTab.Jobs -> HomeScreen(
                        state = state,
                        onOpenNewJob = { tab = AppTab.NewJob },
                        onOpenDownloads = { tab = AppTab.Downloads },
                    )
                    AppTab.NewJob -> NewJobScreen(
                        state = state,
                        onJobSubmitted = { tab = AppTab.Jobs },
                    )
                    AppTab.Downloads -> DownloadsScreen(state = state)
                    AppTab.Settings -> SettingsScreen(
                        state = state,
                        themeChoice = themeChoice,
                        onThemeChange = onThemeChange,
                        dynamicColor = dynamicColor,
                        onDynamicColorChange = onDynamicColorChange,
                    )
                }
            }
        }
    }
}
