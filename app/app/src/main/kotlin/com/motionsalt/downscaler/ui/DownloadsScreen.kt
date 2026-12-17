package com.motionsalt.downscaler.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.motionsalt.core.ActionsFormat
import com.motionsalt.core.DownloadItem
import com.motionsalt.core.DownloadItemState
import com.motionsalt.core.JobRecord
import com.motionsalt.core.ReleaseAsset
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.data.ActionsUiState
import com.motionsalt.downscaler.dl.Destinations
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.TonalCard
import com.motionsalt.downscaler.ui.theme.Ms
import com.motionsalt.downscaler.ui.theme.MsMonoSmall
import java.util.Locale

@Composable
fun DownloadsScreen(state: ActionsUiState) {
    val ctx = LocalContext.current
    val folderLabel = remember(state.downloads.size) { Destinations.label(ctx) }
    val hasFinished = state.downloads.any { !it.isActiveOrPaused }
    val hasPausable = state.downloads.any {
        it.state == DownloadItemState.Downloading ||
            it.state == DownloadItemState.Queued ||
            it.state == DownloadItemState.WaitingForNetwork
    }
    val hasResumable = state.downloads.any {
        it.state == DownloadItemState.Paused ||
            it.state == DownloadItemState.WaitingForNetwork
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { NotificationAccessBanner() }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Downloads", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        "Output folder: $folderLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (hasPausable) {
                    TextButton(onClick = { ActionsRepository.pauseAllDownloads() }) {
                        Text("Pause all")
                    }
                }
                if (hasResumable) {
                    TextButton(onClick = { ActionsRepository.resumeAllDownloads() }) {
                        Text("Resume all")
                    }
                }
                if (hasFinished) {
                    TextButton(onClick = { ActionsRepository.clearFinishedDownloads() }) {
                        Text("Clear")
                    }
                }
            }
        }

        if (state.downloads.isEmpty()) {
            item {
                TonalCard {
                    Icon(MsIcons.Download, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(30.dp))
                    Text("No downloads yet", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Open any job and tap Download on finished videos or subtitles. Files are verified before saving.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(state.downloads, key = { it.id }) { item ->
                DownloadRowCard(item, state.jobs)
            }
        }
    }
}

@Composable
private fun DownloadRowCard(item: DownloadItem, jobs: List<JobRecord>) {
    val ctx = LocalContext.current
    var showUpdateLinkDialog by remember(item.id) { mutableStateOf(false) }
    var showRestartDialog by remember(item.id) { mutableStateOf(false) }
    var updateStatusMsg by remember(item.id) { mutableStateOf<String?>(null) }

    if (item.linkMismatchMessage != null) {
        AlertDialog(
            onDismissRequest = { ActionsRepository.dismissLinkMismatch(item.id) },
            title = { Text("File does not match") },
            text = {
                Text(
                    "${item.linkMismatchMessage}\n\nYour partial file (${ActionsFormat.formatBytes(item.downloadedBytes)}) has been kept. Restarting from the new link will delete the partial file.",
                )
            },
            confirmButton = {
                TextButton(onClick = { ActionsRepository.confirmRestartWithPendingLink(item.id) }) {
                    Text("Delete partial & restart")
                }
            },
            dismissButton = {
                TextButton(onClick = { ActionsRepository.dismissLinkMismatch(item.id) }) {
                    Text("Keep partial file")
                }
            },
        )
    }

    if (showRestartDialog) {
        AlertDialog(
            onDismissRequest = { showRestartDialog = false },
            title = { Text("Restart from zero?") },
            text = {
                Text("This deletes the ${ActionsFormat.formatBytes(item.downloadedBytes)} already downloaded for ${item.saveName} and starts over.")
            },
            confirmButton = {
                TextButton(onClick = { ActionsRepository.restartDownloadConfirmed(item.id); showRestartDialog = false }) {
                    Text("Delete and restart")
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestartDialog = false }) {
                    Text("Keep partial file")
                }
            },
        )
    }

    if (showUpdateLinkDialog) {
        UpdateLinkDialog(
            item = item,
            jobs = jobs,
            statusMessage = updateStatusMsg,
            onDismiss = { showUpdateLinkDialog = false; updateStatusMsg = null },
            onSubmitUrl = { url ->
                ActionsRepository.updateDownloadLinkWithUrl(item.id, url) { ok, msg ->
                    if (ok) { showUpdateLinkDialog = false; updateStatusMsg = null }
                    else updateStatusMsg = msg
                }
            },
            onPickAsset = { job, asset ->
                ActionsRepository.updateDownloadLinkWithAsset(item.id, job, asset) { ok, msg ->
                    if (ok) { showUpdateLinkDialog = false; updateStatusMsg = null }
                    else updateStatusMsg = msg
                }
            },
        )
    }

    TonalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val (icon, tint) = when (item.state) {
                DownloadItemState.Done -> MsIcons.CheckCircle to Ms.colors.success
                DownloadItemState.Failed, DownloadItemState.LinkExpired -> MsIcons.Error to MaterialTheme.colorScheme.error
                DownloadItemState.Cancelled, DownloadItemState.Paused, DownloadItemState.WaitingForNetwork -> MsIcons.Warning to Ms.colors.warning
                else -> MsIcons.Download to MaterialTheme.colorScheme.primary
            }
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(item.saveName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val statusText = when (item.state) {
                    DownloadItemState.Queued -> "Queued"
                    DownloadItemState.Downloading -> buildString {
                        append(String.format(Locale.US, "%.0f%%", item.progress * 100f))
                        if (item.speedBps > 0L) append(" · ${ActionsFormat.formatSpeed(item.speedBps)}")
                        item.etaSeconds?.let { append(" · ETA ${ActionsFormat.formatEta(it)}") }
                        if (item.activeConnections > 0) append(" · ${item.activeConnections} conn")
                    }
                    DownloadItemState.Paused -> buildString {
                        append("Paused · ${String.format(Locale.US, "%.0f%%", item.progress * 100f)}")
                        if (!item.supportsRanges) append(" · No resume support")
                    }
                    DownloadItemState.WaitingForNetwork -> "Waiting for network · ${String.format(Locale.US, "%.0f%%", item.progress * 100f)}"
                    DownloadItemState.LinkExpired -> item.error ?: "Link expired"
                    DownloadItemState.Done -> "Saved to ${item.savedDisplayPath ?: "device"}"
                    DownloadItemState.Cancelled -> "Cancelled"
                    DownloadItemState.Failed -> item.error ?: "Download failed"
                }
                Text(
                    statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (item.state == DownloadItemState.Failed || item.state == DownloadItemState.LinkExpired) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
            IconButton(onClick = { ActionsRepository.removeDownload(item.id) }) {
                Icon(MsIcons.Close, contentDescription = "Remove")
            }
        }
        if (item.state == DownloadItemState.Downloading) {
            LinearProgressIndicator(progress = { item.progress }, modifier = Modifier.fillMaxWidth())
            Text(
                "${ActionsFormat.formatBytes(item.downloadedBytes)} / ${ActionsFormat.formatBytes(item.sizeBytes)}",
                style = MsMonoSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { ActionsRepository.pauseDownload(item.id) }) {
                    Text("Pause")
                }
                OutlinedButton(onClick = { ActionsRepository.cancelDownload(item.id) }) {
                    Text("Cancel")
                }
            }
        } else if (item.state == DownloadItemState.Paused || item.state == DownloadItemState.WaitingForNetwork || item.state == DownloadItemState.Queued) {
            LinearProgressIndicator(progress = { item.progress }, modifier = Modifier.fillMaxWidth())
            Text(
                "${ActionsFormat.formatBytes(item.downloadedBytes)} / ${ActionsFormat.formatBytes(item.sizeBytes)}",
                style = MsMonoSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item.state != DownloadItemState.Queued) {
                    Button(onClick = { ActionsRepository.resumeDownload(item.id) }) {
                        Text("Resume")
                    }
                }
                OutlinedButton(onClick = { ActionsRepository.cancelDownload(item.id) }) {
                    Text("Cancel")
                }
            }
        } else if (item.state == DownloadItemState.LinkExpired) {
            LinearProgressIndicator(progress = { item.progress }, modifier = Modifier.fillMaxWidth())
            Text(
                "Link expired · ${ActionsFormat.formatBytes(item.downloadedBytes)} / ${ActionsFormat.formatBytes(item.sizeBytes)} kept",
                style = MsMonoSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { showUpdateLinkDialog = true }) { Text("Update link") }
                OutlinedButton(onClick = { ActionsRepository.retryDownload(item) }) { Text("Retry") }
                OutlinedButton(onClick = { showRestartDialog = true }) { Text("Restart") }
                OutlinedButton(onClick = { ActionsRepository.cancelDownload(item.id) }) { Text("Cancel") }
            }
        } else if (item.state == DownloadItemState.Done) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { ActionsRepository.openDownloaded(ctx, item) }) {
                    Icon(MsIcons.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Open")
                }
                OutlinedButton(onClick = { ActionsRepository.shareDownloaded(ctx, item) }) {
                    Icon(MsIcons.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Share")
                }
            }
        } else if (item.state == DownloadItemState.Failed || item.state == DownloadItemState.Cancelled) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { ActionsRepository.retryDownload(item) }) {
                    Icon(MsIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Retry")
                }
                if (item.state == DownloadItemState.Failed) {
                    OutlinedButton(onClick = { showUpdateLinkDialog = true }) {
                        Text("Update link")
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdateLinkDialog(
    item: DownloadItem,
    jobs: List<JobRecord>,
    statusMessage: String?,
    onDismiss: () -> Unit,
    onSubmitUrl: (String) -> Unit,
    onPickAsset: (JobRecord, ReleaseAsset) -> Unit,
) {
    var linkText by remember(item.id) { mutableStateOf(item.sourceUrl ?: "") }
    val freshAssets = remember(jobs, item.jobId, item.assetId) {
        val sortedJobs = jobs.sortedByDescending { it.jobId == item.jobId }
        sortedJobs.flatMap { j ->
            j.outputAssets
                .filter { it.name.isNotBlank() && !(j.jobId == item.jobId && it.id == item.assetId) }
                .map { a -> j to a }
        }.take(20)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Update download link") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Paste a new link for ${item.saveName}, or pick a freshly produced file below. Partial progress (${ActionsFormat.formatBytes(item.downloadedBytes)}) is verified before continuing.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = linkText,
                    onValueChange = { linkText = it },
                    label = { Text("New HTTP(S) link") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!statusMessage.isNullOrBlank()) {
                    Text(
                        statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (freshAssets.isNotEmpty()) {
                    Text("Or pick a freshly produced file:", style = MaterialTheme.typography.labelMedium)
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
                        items(freshAssets, key = { "${it.first.jobId}:${it.second.id}" }) { (job, asset) ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onPickAsset(job, asset) }
                                    .padding(vertical = 6.dp),
                            ) {
                                Text(job.displayNameForAsset(asset.name), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${job.displayTitle} · ${ActionsFormat.formatBytes(asset.sizeBytes)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = linkText.isNotBlank(),
                onClick = { onSubmitUrl(linkText) },
            ) { Text("Verify & resume") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** Shows when notifications are blocked: asks on Android 13+, then explains how to enable them. */
@Composable
private fun NotificationAccessBanner() {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val enabled = remember(tick) { androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled() }
    if (enabled) return
    fun openSettings() {
        val i = android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(i) }
    }
    val launcher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted -> tick++; if (!granted) openSettings() }
    TonalCard {
        Text("Notifications are off", style = MaterialTheme.typography.titleSmall)
        Text(
            "Turn them on to see download progress, speed and Pause / Cancel buttons while the app is closed. " +
                "If the system dialog does not appear: Settings > Apps > MotionSalt Downscaler > Notifications.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = {
            if (android.os.Build.VERSION.SDK_INT >= 33) launcher.launch(android.Manifest.permission.POST_NOTIFICATIONS) else openSettings()
        }) { Text("Enable notifications") }
    }
}
