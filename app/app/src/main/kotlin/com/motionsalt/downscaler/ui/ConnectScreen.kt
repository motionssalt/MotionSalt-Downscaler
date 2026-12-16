package com.motionsalt.downscaler.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.unit.dp
import com.motionsalt.core.AppInfo
import com.motionsalt.downscaler.colab.ColabHostManager
import com.motionsalt.downscaler.colab.ColabHostState
import com.motionsalt.downscaler.data.ConnectIssue
import com.motionsalt.downscaler.data.GitHubDownloadManager
import com.motionsalt.downscaler.data.Phase
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.data.SessionState
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.TonalCard

@Composable
fun ConnectScreen(
    session: SessionState,
    colab: ColabHostState,
    onOpenSettings: () -> Unit = {},
    onOpenDownloads: () -> Unit = {},
    onOpenRemoteJob: () -> Unit = {},
) {
    var codeInput by remember { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current
    val ghConn by GitHubDownloadManager.connection.collectAsState()
    val remoteJobs by GitHubDownloadManager.remoteJobs.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(AppInfo.BRAND, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Text("Connect to Colab", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Launch the embedded Colab notebook on a saved Google account or paste an MSD1 connection code.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TonalCard(containerColor = MaterialTheme.colorScheme.primaryContainer) {
            Text("Embedded Colab Browser", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
            Text(
                if (colab.accounts.isEmpty()) "No Google accounts saved yet. Add one to launch Colab directly inside the app."
                else "${colab.accounts.size} account(s) ready. Keeps running in background with screen off.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { ColabHostManager.openColabForSelected() },
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(MsIcons.Rocket, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (colab.accounts.isEmpty()) "Add account" else "Open Colab")
                }
                OutlinedButton(onClick = { ColabHostManager.openAccountsSheet() }) {
                    Text("Accounts")
                }
            }
        }
        TonalCard {
            Text("Manual Connection Code", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = codeInput,
                onValueChange = { codeInput = it; SessionRepository.clearIssue() },
                label = { Text("Paste MSD1 code or deep link") },
                singleLine = false,
                maxLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        clipboard.getText()?.text?.let { codeInput = it }
                    },
                ) {
                    Icon(MsIcons.Paste, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Paste")
                }
                Button(
                    onClick = { SessionRepository.connect(codeInput.trim()) },
                    enabled = codeInput.isNotBlank() && session.phase != Phase.Connecting,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (session.phase == Phase.Connecting) "Connecting…" else "Connect")
                }
            }
            if (session.issue != null) {
                val msg = when (session.issue) {
                    ConnectIssue.BadCode -> "That does not look like a valid MSD1 connection code."
                    ConnectIssue.Unreachable -> "Could not reach Colab tunnel. Check that the notebook cell is running."
                    ConnectIssue.Unauthorized -> "Connection token rejected."
                    ConnectIssue.Incompatible -> session.issueDetail ?: "App version mismatch."
                    ConnectIssue.Other -> session.issueDetail ?: "Connection failed."
                }
                Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (SessionRepository.hasSaved) {
                TextButton(onClick = { SessionRepository.tryReconnect() }) {
                    Text("Reconnect to last saved session")
                }
            }
        }
        TonalCard {
            Text("GitHub Remote Downloads & Settings", style = MaterialTheme.typography.titleMedium)
            Text(
                if (ghConn.isConnected) "Connected to GitHub as @${ghConn.username} (${ghConn.repoFullName}). You can queue downloads or monitor progress before connecting Colab."
                else "Configure an optional GitHub PAT in Settings to download remotely via GitHub Actions.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onOpenSettings) { Text("GitHub & Settings") }
                if (ghConn.isConnected) {
                    Button(onClick = onOpenRemoteJob) { Text("Remote Download") }
                }
                if (remoteJobs.isNotEmpty() || ghConn.isConnected) {
                    OutlinedButton(onClick = onOpenDownloads) { Text("Downloads") }
                }
            }
        }
    }
}
