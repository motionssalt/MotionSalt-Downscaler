package com.motionsalt.downscaler.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.motionsalt.core.LinkState
import com.motionsalt.downscaler.colab.ColabHostManager
import com.motionsalt.downscaler.colab.ColabHostState
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.data.SessionState
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.StatusPill
import com.motionsalt.downscaler.ui.components.TonalCard
import com.motionsalt.downscaler.ui.theme.Ms

@Composable
fun HomeScreen(
    session: SessionState,
    colab: ColabHostState,
    onOpenSetup: () -> Unit,
    onOpenNewJob: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val health = session.health
    val setupState = health?.setupState ?: session.setup?.state ?: "idle"
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("MotionSalt Downscaler", style = MaterialTheme.typography.headlineSmall)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val (linkLabel, linkBg, linkFg) = when (session.linkState) {
                LinkState.Live -> Triple("Tunnel live", Ms.colors.successContainer, Ms.colors.onSuccessContainer)
                LinkState.Slow -> Triple("Slow link", Ms.colors.warningContainer, Ms.colors.onWarningContainer)
                LinkState.NoSignal -> Triple("Reconnecting", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
            }
            StatusPill(linkLabel, MsIcons.Wifi, linkBg, linkFg)
            val gpuLabel = health?.gpu?.name ?: "CPU mode"
            StatusPill(gpuLabel, MsIcons.Bolt, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        }

        TonalCard(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Text("Toolchain Setup", style = MaterialTheme.typography.titleMedium)
            Text(
                when (setupState) {
                    "done" -> "FFmpeg, FFprobe, libtorrent, and Faster-Whisper verified."
                    "running" -> "Setup running (${health?.setupPercent ?: 0}%)"
                    "failed" -> "Setup needs attention. Tap to retry."
                    else -> "Verify FFmpeg, FFprobe, GPU/NVENC, libtorrent, and Whisper before starting."
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (setupState != "done") {
                    Button(onClick = { SessionRepository.startSetup(); onOpenSetup() }) {
                        Text(if (setupState == "running") "View Setup" else "Run Setup")
                    }
                } else {
                    Button(onClick = onOpenNewJob) {
                        Text("New Downscale Job")
                    }
                }
                OutlinedButton(onClick = onOpenSetup) { Text("Details") }
            }
        }

        if (colab.isSessionActive) {
            TonalCard {
                Text("Embedded Colab Active", style = MaterialTheme.typography.titleMedium)
                Text("Account: ${colab.activeAccount?.nickname ?: "Active"} · Running in background", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { ColabHostManager.showBrowser() }) { Text("Show Colab") }
                    OutlinedButton(onClick = { SessionRepository.requestStopConfirmation() }) { Text("Stop Session") }
                }
            }
        }

        session.latestLine?.let { line ->
            TonalCard {
                Text("Latest Activity", style = MaterialTheme.typography.titleSmall)
                Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onOpenLogs) { Text("Open Activity & Logs") }
            }
        }
    }
}
