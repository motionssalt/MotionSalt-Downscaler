package com.motionsalt.downscaler.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import com.motionsalt.downscaler.colab.ColabHostManager
import com.motionsalt.downscaler.colab.ColabHostState
import com.motionsalt.downscaler.data.GitHubDownloadManager
import com.motionsalt.downscaler.data.Phase
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.data.SessionState
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.theme.NavStyle
import com.motionsalt.downscaler.ui.theme.ThemeChoice

enum class Tab(val label: String, val icon: ImageVector) {
    Home("Home", MsIcons.Home),
    NewJob("New job", MsIcons.AddCircle),
    Downloads("Downloads", MsIcons.Download),
    Logs("Activity", MsIcons.Terminal),
    Settings("Settings", MsIcons.Settings),
}

@Composable
fun AppRoot(
    themeChoice: ThemeChoice,
    onThemeChange: (ThemeChoice) -> Unit,
    navStyle: NavStyle,
    onNavStyleChange: (NavStyle) -> Unit,
    showDownloads: Int = 0,
) {
    val session by SessionRepository.state.collectAsState()
    val colab by ColabHostManager.state.collectAsState()
    var tab by remember { mutableStateOf(Tab.Home) }
    var showSetup by remember { mutableStateOf(false) }
    LaunchedEffect(showDownloads) { if (showDownloads > 0) tab = Tab.Downloads }

    FirstRunPermissions()
    if (session.phase == Phase.Connected) NotificationPrompt()

    Box(modifier = Modifier.fillMaxSize()) {
        // The WebView lives in one permanent full-size slot (see ColabHostBrowserOverlay); the app UI is drawn above it when minimized.
        if (colab.hasWebView) {
            Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                ColabHostBrowserOverlay(colab)
            }
        }
        if (!colab.isBrowserVisible) Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Box(modifier = Modifier.fillMaxSize()) {
        if (session.phase != Phase.Connected && (tab == Tab.Downloads || tab == Tab.Settings || tab == Tab.NewJob)) {
            // Downloads, GitHub Settings, and GitHub Remote Downloads remain accessible even while Colab is disconnected.
            Surface(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                Column {
                    TextButton(onClick = { tab = Tab.Home }) { Text("Back to connect") }
                    when (tab) {
                        Tab.Downloads -> DownloadsScreen(session)
                        Tab.Settings -> SettingsScreen(themeChoice, onThemeChange, navStyle, onNavStyleChange)
                        Tab.NewJob -> NewJobScreen(
                            session = session,
                            onOpenLogs = { tab = Tab.Downloads },
                            onJobStarted = { tab = Tab.Downloads },
                            onOpenSettings = { tab = Tab.Settings },
                        )
                        else -> Unit
                    }
                }
            }
        } else if (session.phase != Phase.Connected) {
            ConnectScreen(
                session = session,
                colab = colab,
                onOpenSettings = { tab = Tab.Settings },
                onOpenDownloads = { tab = Tab.Downloads },
                onOpenRemoteJob = { tab = Tab.NewJob },
            )
        } else if (showSetup) {
            Surface(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                SetupScreen(session = session, onBack = { showSetup = false })
            }
        } else {
            Scaffold(
                contentWindowInsets = WindowInsets.safeDrawing,
                bottomBar = {
                    NavigationBar {
                        Tab.entries.forEach { t ->
                            NavigationBarItem(
                                selected = tab == t,
                                onClick = { tab = t },
                                icon = { Icon(t.icon, contentDescription = t.label) },
                                label = { Text(t.label) },
                            )
                        }
                    }
                },
            ) { innerPadding ->
                Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                  BusyBanner(session)
                  Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (tab) {
                        Tab.Home -> HomeScreen(
                            session = session,
                            colab = colab,
                            onOpenSetup = { showSetup = true },
                            onOpenNewJob = { tab = Tab.NewJob },
                            onOpenLogs = { tab = Tab.Logs },
                            onOpenDownloads = { tab = Tab.Downloads },
                        )
                        Tab.NewJob -> NewJobScreen(
                            session = session,
                            onOpenLogs = { tab = Tab.Logs },
                            onJobStarted = { tab = if (GitHubDownloadManager.selectedBackend.value.id == "github_actions") Tab.Downloads else Tab.Home },
                            onOpenSettings = { tab = Tab.Settings },
                        )
                        Tab.Downloads -> DownloadsScreen(session)
                        Tab.Logs -> LogsScreen(session = session)
                        Tab.Settings -> SettingsScreen(themeChoice, onThemeChange, navStyle, onNavStyleChange)
                    }
                  }
                }
            }
        }
        } }

        if (colab.showAccountsSheet) {
            ColabAccountsSheet(colab)
        }
        if (session.stopConfirmVisible) {
            AlertDialog(
                onDismissRequest = { SessionRepository.dismissStopConfirmation() },
                title = { Text("Stop Colab session?") },
                text = { Text("This cancels running work and releases the Colab runtime.") },
                confirmButton = {
                    TextButton(onClick = { SessionRepository.stopEverything() }) { Text("Stop") }
                },
                dismissButton = {
                    TextButton(onClick = { SessionRepository.dismissStopConfirmation() }) { Text("Cancel") }
                },
            )
        }
    }
}

/** Always-visible activity strip: real operation text plus a moving bar, so nothing ever looks frozen. */
@Composable
private fun BusyBanner(session: SessionState) {
    val remoteJobs by GitHubDownloadManager.remoteJobs.collectAsState()
    val activeRemote = remoteJobs.firstOrNull { it.active }
    val label = when {
        session.setup?.state == "running" -> "Checking the Colab environment"
        session.jobs.orEmpty().any { it.active } -> session.jobs.orEmpty().firstOrNull { it.active }?.let { it.stageTitle ?: it.currentFile ?: "Processing" } ?: "Processing"
        activeRemote != null -> "${activeRemote.workflowState.label}: ${activeRemote.currentOperation}"
        session.batches.any { it.active } -> "Fetching and inspecting your links"
        session.torrents.isNotEmpty() && session.torrents.any { it.active } -> "Working on a transfer"
        else -> null
    } ?: return
    Surface(color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            session.latestLine?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1)
            }
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
    }
}
