@file:OptIn(ExperimentalLayoutApi::class)

package com.motionsalt.downscaler.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.motionsalt.core.AppInfo
import com.motionsalt.core.StoreSecretState
import com.motionsalt.downscaler.BuildConfig
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.data.ActionsUiState
import com.motionsalt.downscaler.dl.Destinations
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.TonalCard
import com.motionsalt.downscaler.ui.theme.Ms
import com.motionsalt.downscaler.ui.theme.MsMonoSmall
import com.motionsalt.downscaler.ui.theme.ThemeChoice
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsScreen(
    state: ActionsUiState,
    themeChoice: ThemeChoice,
    onThemeChange: (ThemeChoice) -> Unit,
    dynamicColor: Boolean,
    onDynamicColorChange: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val conn = state.connection
    var folderLabel by remember { mutableStateOf(Destinations.label(ctx)) }
    var hasCustomFolder by remember { mutableStateOf(Destinations.tree(ctx) != null) }
    var showReplaceDialog by remember { mutableStateOf(false) }
    var showDisconnectDialog by remember { mutableStateOf(false) }
    var showLogsDialog by remember { mutableStateOf(false) }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            runCatching { Destinations.remember(ctx, uri) }
            folderLabel = Destinations.label(ctx)
            hasCustomFolder = Destinations.tree(ctx) != null
        }
    }

    if (showReplaceDialog) {
        var newPat by remember { mutableStateOf("") }
        var show by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var err by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { if (!busy) showReplaceDialog = false },
            title = { Text("Replace GitHub PAT") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Your existing token is kept until the new one passes verification.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = newPat,
                        onValueChange = { newPat = it },
                        singleLine = true,
                        enabled = !busy,
                        label = { Text("New PAT") },
                        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                        trailingIcon = {
                            IconButton(onClick = { show = !show }) {
                                Icon(if (show) MsIcons.VisibilityOff else MsIcons.Visibility, contentDescription = null)
                            }
                        },
                    )
                    if (!err.isNullOrBlank()) {
                        Text(err!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = !busy && newPat.isNotBlank(),
                    onClick = {
                        busy = true
                        err = null
                        ActionsRepository.replaceToken(newPat) { ok, msg ->
                            busy = false
                            if (ok) showReplaceDialog = false else err = msg
                        }
                    },
                ) { Text(if (busy) "Verifying…" else "Verify & Save") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { showReplaceDialog = false }) { Text("Cancel") }
            },
        )
    }

    if (showDisconnectDialog) {
        AlertDialog(
            onDismissRequest = { showDisconnectDialog = false },
            title = { Text("Disconnect GitHub?") },
            text = { Text("This wipes your encrypted PAT from Android Keystore on this device. Your private repo jobs and files remain untouched on GitHub.") },
            confirmButton = {
                TextButton(onClick = {
                    showDisconnectDialog = false
                    ActionsRepository.disconnect()
                }) { Text("Disconnect") }
            },
            dismissButton = {
                TextButton(onClick = { showDisconnectDialog = false }) { Text("Cancel") }
            },
        )
    }

    if (showLogsDialog) {
        val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
        AlertDialog(
            onDismissRequest = { showLogsDialog = false },
            title = { Text("Activity log") },
            text = {
                if (state.logs.isEmpty()) {
                    Text("No log entries yet.", style = MaterialTheme.typography.bodySmall)
                } else {
                    LazyColumn(modifier = Modifier.height(340.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(state.logs.asReversed()) { entry ->
                            Text(
                                "[${fmt.format(Date(entry.timestampMs))}] ${entry.level}: ${entry.message}",
                                style = MsMonoSmall,
                                color = if (entry.level == "ERROR") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLogsDialog = false }) { Text("Close") }
            },
            dismissButton = {
                if (state.logs.isNotEmpty()) {
                    TextButton(onClick = { ActionsRepository.clearLogs() }) { Text("Clear") }
                }
            },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Settings", style = MaterialTheme.typography.headlineMedium)
        }

        if (conn != null) {
            item {
                TonalCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(MsIcons.CloudDone, contentDescription = null, tint = Ms.colors.success)
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Connected as @${conn.username}", style = MaterialTheme.typography.titleMedium)
                            Text("Stored securely in Android Keystore (AES-256-GCM)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    InfoLine("Processor repo", conn.processorFullName)
                    InfoLine("Workflow", if (conn.workflowActive) "msd-process.yml (active)" else "Inactive")
                    InfoLine("Private storage", "${conn.storageFullName} (private)")
                    InfoLine(
                        "Runner secret",
                        when (conn.storeSecretState) {
                            StoreSecretState.Configured -> "MSD_STORE_TOKEN configured"
                            StoreSecretState.Missing -> "MSD_STORE_TOKEN missing"
                            StoreSecretState.Unknown -> "Managed by repo owner"
                        },
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = { ActionsRepository.reverifySetup() }) {
                            Icon(MsIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Re-verify")
                        }
                        OutlinedButton(onClick = { showReplaceDialog = true }) {
                            Icon(MsIcons.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Replace PAT")
                        }
                        TextButton(onClick = { showDisconnectDialog = true }) {
                            Icon(MsIcons.Logout, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Disconnect")
                        }
                    }
                }
            }
        }

        item {
            TonalCard {
                Text("Downloads & storage", style = MaterialTheme.typography.titleMedium)
                InfoLine("Output folder", folderLabel)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { folderPicker.launch(null) }) {
                        Icon(MsIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Choose folder")
                    }
                    if (hasCustomFolder) {
                        TextButton(onClick = {
                            Destinations.clear(ctx)
                            folderLabel = Destinations.label(ctx)
                            hasCustomFolder = false
                        }) { Text("Reset default") }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-download finished files", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Automatically fetch verified outputs as each file finishes while the app is open.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.autoDownloadFinished,
                        onCheckedChange = { ActionsRepository.setAutoDownloadFinished(it) },
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("Parallel download connections", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Connections used per file (${state.downloadConnections} active). Default 8 (Balanced) or 16 (Turbo).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1 to "1", 4 to "4", 8 to "8 (Balanced)", 16 to "16 (Turbo)", 32 to "32").forEach { (n, label) ->
                        FilterChip(
                            selected = state.downloadConnections == n,
                            onClick = { ActionsRepository.setDownloadConnections(n) },
                            label = { Text(label) },
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("Large job warning threshold", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "Warn before starting jobs larger than ${state.storageWarnGb} GB (GitHub limits: 2 GiB/asset, 14 GB runner SSD).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(10, 25, 50, 100).forEach { gb ->
                        FilterChip(
                            selected = state.storageWarnGb == gb,
                            onClick = { ActionsRepository.setStorageWarnGb(gb) },
                            label = { Text("$gb GB") },
                        )
                    }
                }
            }
        }

        item { PermissionsCard() }

        item {
            TonalCard {
                Text("Appearance", style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThemeChoice.entries.forEach { choice ->
                        FilterChip(
                            selected = themeChoice == choice,
                            onClick = { onThemeChange(choice) },
                            label = { Text(choice.label) },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Dynamic color (Android 12+)", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(checked = dynamicColor, onCheckedChange = onDynamicColorChange)
                }
            }
        }

        item {
            TonalCard {
                Text("Diagnostics & about", style = MaterialTheme.typography.titleMedium)
                InfoLine("Version", AppInfo.versionLine(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE))
                InfoLine("Backend", "GitHub Actions (private releases)")
                OutlinedButton(onClick = { showLogsDialog = true }) {
                    Icon(MsIcons.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("View activity log (${state.logs.size})")
                }
            }
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}
