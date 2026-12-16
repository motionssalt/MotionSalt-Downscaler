package com.motionsalt.downscaler.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.motionsalt.core.AppInfo
import com.motionsalt.core.GitHubConnectionStatus
import com.motionsalt.core.GitHubRepoStatus
import com.motionsalt.downscaler.BuildConfig
import com.motionsalt.downscaler.data.GitHubDownloadManager
import com.motionsalt.downscaler.data.Phase
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.StatusPill
import com.motionsalt.downscaler.ui.components.TonalCard
import com.motionsalt.downscaler.ui.theme.Ms
import com.motionsalt.downscaler.ui.theme.NavStyle
import com.motionsalt.downscaler.ui.theme.ThemeChoice

@Composable
fun SettingsScreen(
    themeChoice: ThemeChoice,
    onThemeChange: (ThemeChoice) -> Unit,
    navStyle: NavStyle,
    onNavStyleChange: (NavStyle) -> Unit,
) {
    val session by SessionRepository.state.collectAsState()
    val ghConn by GitHubDownloadManager.connection.collectAsState()
    val ghBusy by GitHubDownloadManager.busy.collectAsState()
    var patInput by remember { mutableStateOf("") }
    var showToken by remember { mutableStateOf(false) }
    var repoInput by remember(ghConn.repoName) { mutableStateOf(ghConn.repoName) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall)

        // Optional GitHub Integration
        TonalCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("GitHub Integration (Optional)", style = MaterialTheme.typography.titleMedium)
                val (badgeText, badgeBg, badgeFg) = when (ghConn.status) {
                    GitHubConnectionStatus.Connected -> Triple("Connected", Ms.colors.successContainer, Ms.colors.onSuccessContainer)
                    GitHubConnectionStatus.Verifying -> Triple("Verifying…", Ms.colors.warningContainer, Ms.colors.onWarningContainer)
                    GitHubConnectionStatus.AuthError, GitHubConnectionStatus.PermissionError, GitHubConnectionStatus.Error ->
                        Triple(ghConn.status.label, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
                    GitHubConnectionStatus.Disconnected ->
                        Triple("Disconnected", MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
                }
                StatusPill(badgeText, MsIcons.Sync, badgeBg, badgeFg)
            }
            Text(
                "Optional remote download backend using GitHub Actions. If not configured, Google Colab handles both downloading and video processing.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = patInput,
                onValueChange = { patInput = it },
                label = { Text(if (ghConn.isConnected) "New Personal Access Token (optional to re-verify)" else "GitHub Personal Access Token (PAT)") },
                placeholder = { Text(if (ghConn.isConnected) "Stored encrypted in Android Keystore" else "github_pat_... or ghp_...") },
                singleLine = true,
                visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showToken = !showToken }) {
                        Text(if (showToken) "Hide" else "Show")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = repoInput,
                onValueChange = { repoInput = it },
                label = { Text("Designated private repository name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (ghConn.username != null || ghConn.repoFullName != null) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        ghConn.username?.let { u ->
                            val disp = ghConn.displayName?.let { " ($it)" }.orEmpty()
                            Text("Account: @$u$disp", style = MaterialTheme.typography.bodyMedium)
                        }
                        ghConn.repoFullName?.let { r ->
                            val vis = if (ghConn.repoPrivate) "Private" else "Public"
                            Text("Repository: $r ($vis)", style = MaterialTheme.typography.bodyMedium)
                        }
                        Text(
                            "Repository status: ${ghConn.repoStatus.label}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ghConn.repoStatus == GitHubRepoStatus.PublicWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ghConn.permissionsSummary?.let { p ->
                            Text(p, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            ghConn.errorMessage?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { GitHubDownloadManager.connectAndVerify(patInput, repoInput) },
                    enabled = !ghBusy && (patInput.isNotBlank() || ghConn.isConnected),
                ) {
                    Text(if (ghBusy) "Verifying…" else if (ghConn.isConnected) "Re-verify & Sync" else "Connect & Verify")
                }
                if (ghConn.isConnected || ghConn.status != GitHubConnectionStatus.Disconnected) {
                    OutlinedButton(
                        onClick = {
                            patInput = ""
                            GitHubDownloadManager.disconnect()
                        },
                        enabled = !ghBusy,
                    ) {
                        Text("Disconnect")
                    }
                }
            }

            Text(
                "Security & limits: Token is encrypted with Android Keystore (AES-256-GCM) and never sent to Colab or written to logs. Fine-grained PAT scopes needed: Contents, Actions & Workflows (Read & Write), plus Administration (Read & Write) if creating the repo automatically. GitHub Free private repos provide 2,000 Actions min/mo and 500 MB artifact storage (live Colab streaming bypasses the artifact cap).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        TonalCard {
            Text("Appearance", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeChoice.entries.forEach { ch ->
                    FilterChip(
                        selected = themeChoice == ch,
                        onClick = { onThemeChange(ch) },
                        label = { Text(ch.label) },
                    )
                }
            }
            Text("Navigation bar", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NavStyle.entries.forEach { st ->
                    FilterChip(
                        selected = navStyle == st,
                        onClick = { onNavStyleChange(st) },
                        label = { Text(st.label) },
                    )
                }
            }
        }

        if (session.phase == Phase.Connected) {
            TonalCard {
                Text("Colab Session", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { SessionRepository.leaveSessionRunning() }) {
                        Text("Detach App")
                    }
                    Button(
                        onClick = { SessionRepository.requestStopConfirmation() },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    ) {
                        Text("Stop Colab")
                    }
                }
            }
        }

        TonalCard {
            Text("About", style = MaterialTheme.typography.titleMedium)
            Text(AppInfo.NAME, style = MaterialTheme.typography.bodyLarge)
            Text("Version: ${AppInfo.versionLine(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)}", style = MaterialTheme.typography.bodyMedium)
            Text(
                "Note: Google Colab's FAQ disallows peer-to-peer/torrent traffic and public file hosting on managed runtimes. GitHub-hosted runners are restricted by GitHub Terms to project-related work and quota limits; torrent tasks remain disabled on GitHub Actions.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
