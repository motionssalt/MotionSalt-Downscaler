package com.motionsalt.downscaler.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.motionsalt.core.ActionsFormat
import com.motionsalt.core.DownloadItem
import com.motionsalt.core.DownloadItemState
import com.motionsalt.core.JobRecord
import com.motionsalt.core.ReleaseAsset
import com.motionsalt.core.dl.SegmentState
import com.motionsalt.core.dl.SegmentStatus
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
    val liveQueueIds = remember(state.downloads) {
        state.downloads
            .filter {
                it.state == DownloadItemState.Downloading ||
                    it.state == DownloadItemState.Queued ||
                    it.state == DownloadItemState.Paused ||
                    it.state == DownloadItemState.WaitingForNetwork
            }
            .sortedBy { it.queueOrder }
            .map { it.id }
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
                        "Open any job, select videos in Results, and tap Download. Selected items download one by one using parallel connections.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(state.downloads, key = { it.id }) { item ->
                val qIdx = liveQueueIds.indexOf(item.id)
                DownloadRowCard(
                    item = item,
                    jobs = state.jobs,
                    queuePos = if (qIdx >= 0 && liveQueueIds.size > 1) (qIdx + 1) to liveQueueIds.size else null,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DownloadRowCard(
    item: DownloadItem,
    jobs: List<JobRecord>,
    queuePos: Pair<Int, Int>?,
) {
    val ctx = LocalContext.current
    var showUpdateLinkDialog by remember(item.id) { mutableStateOf(false) }
    var showRestartDialog by remember(item.id) { mutableStateOf(false) }
    var showSegments by remember(item.id) { mutableStateOf(false) }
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

    val pct = (item.progress * 100f).toInt().coerceIn(0, 100)
    val connSummary = if (!item.supportsRanges) {
        "1 conn (no Range)"
    } else if (item.state == DownloadItemState.Downloading) {
        "${item.activeConnections}/${item.maxConnections} conn"
    } else {
        "0/${item.maxConnections} conn"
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
                Text(
                    item.relPath.ifBlank { item.saveName },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                val statusText = buildString {
                    when (item.state) {
                        DownloadItemState.Queued -> {
                            append("Queued · $pct% · $connSummary")
                            queuePos?.let { (p, n) -> append(" · #$p of $n") }
                        }
                        DownloadItemState.Downloading -> {
                            append("Downloading · $pct%")
                            append(" · ${ActionsFormat.formatSpeed(item.speedBps)}")
                            item.etaSeconds?.let { append(" · ETA ${ActionsFormat.formatEta(it)}") }
                            append(" · $connSummary")
                            queuePos?.let { (p, n) -> append(" · #$p of $n") }
                        }
                        DownloadItemState.Paused -> {
                            append("Paused · $pct% · $connSummary")
                            if (!item.supportsRanges) append(" · No resume support")
                        }
                        DownloadItemState.WaitingForNetwork -> append("Waiting for network · $pct% · $connSummary")
                        DownloadItemState.LinkExpired -> append(item.error ?: "Link expired · $pct%")
                        DownloadItemState.Done -> append("Saved to ${item.savedDisplayPath ?: "device"}")
                        DownloadItemState.Cancelled -> append("Cancelled")
                        DownloadItemState.Failed -> append(item.error ?: "Download failed")
                    }
                    if (item.isSubtitle && item.state != DownloadItemState.Done) {
                        append(" · Subtitle")
                    }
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

        if (item.state != DownloadItemState.Done && item.state != DownloadItemState.Cancelled) {
            LinearProgressIndicator(progress = { item.progress }, modifier = Modifier.fillMaxWidth())
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "${ActionsFormat.formatBytes(item.downloadedBytes)} / ${ActionsFormat.formatBytes(item.sizeBytes)} ($pct%)",
                    style = MsMonoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    connSummary,
                    style = MsMonoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (item.segments.isNotEmpty()) {
                SegmentMapSection(
                    segments = item.segments,
                    totalBytes = item.sizeBytes,
                    expanded = showSegments,
                    onToggleExpand = { showSegments = !showSegments },
                )
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (item.state) {
                DownloadItemState.Downloading -> {
                    OutlinedButton(onClick = { ActionsRepository.pauseDownload(item.id) }) {
                        Text("Pause")
                    }
                    OutlinedButton(onClick = { ActionsRepository.cancelDownload(item.id) }) {
                        Text("Cancel")
                    }
                }
                DownloadItemState.Queued -> {
                    OutlinedButton(onClick = { ActionsRepository.pauseDownload(item.id) }) {
                        Text("Pause")
                    }
                    OutlinedButton(onClick = { ActionsRepository.cancelDownload(item.id) }) {
                        Text("Cancel")
                    }
                }
                DownloadItemState.Paused -> {
                    Button(onClick = { ActionsRepository.resumeDownload(item.id) }) {
                        Text("Resume")
                    }
                    OutlinedButton(onClick = { showUpdateLinkDialog = true }) {
                        Text("Update link")
                    }
                    OutlinedButton(onClick = { ActionsRepository.cancelDownload(item.id) }) {
                        Text("Cancel")
                    }
                }
                DownloadItemState.WaitingForNetwork -> {
                    Button(onClick = { ActionsRepository.resumeDownload(item.id) }) {
                        Text("Resume")
                    }
                    OutlinedButton(onClick = { ActionsRepository.pauseDownload(item.id) }) {
                        Text("Pause")
                    }
                    OutlinedButton(onClick = { ActionsRepository.cancelDownload(item.id) }) {
                        Text("Cancel")
                    }
                }
                DownloadItemState.LinkExpired -> {
                    Button(onClick = { showUpdateLinkDialog = true }) { Text("Update link") }
                    OutlinedButton(onClick = { ActionsRepository.retryDownload(item) }) { Text("Retry") }
                    OutlinedButton(onClick = { showRestartDialog = true }) { Text("Restart") }
                    OutlinedButton(onClick = { ActionsRepository.cancelDownload(item.id) }) { Text("Cancel") }
                }
                DownloadItemState.Done -> {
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
                DownloadItemState.Failed -> {
                    Button(onClick = { ActionsRepository.retryDownload(item) }) {
                        Icon(MsIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Retry")
                    }
                    OutlinedButton(onClick = { showUpdateLinkDialog = true }) {
                        Text("Update link")
                    }
                    OutlinedButton(onClick = { ActionsRepository.cancelDownload(item.id) }) {
                        Text("Cancel")
                    }
                }
                DownloadItemState.Cancelled -> {
                    OutlinedButton(onClick = { ActionsRepository.retryDownload(item) }) {
                        Icon(MsIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Retry")
                    }
                }
            }
        }
    }
}

@Composable
private fun SegmentMapSection(
    segments: List<SegmentState>,
    totalBytes: Long,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
) {
    val ordered = remember(segments) { segments.sortedBy { it.startByte } }
    val doneCount = ordered.count { it.isComplete }
    val activeCount = ordered.count { it.status == SegmentStatus.Active && !it.isComplete }
    val trackColor = MaterialTheme.colorScheme.surfaceVariant
    val primaryColor = MaterialTheme.colorScheme.primary
    val successColor = Ms.colors.success
    val warningColor = Ms.colors.warning
    val errorColor = MaterialTheme.colorScheme.error
    val dividerColor = MaterialTheme.colorScheme.surface

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp)),
        ) {
            drawRect(color = trackColor, topLeft = Offset.Zero, size = size)
            val span = maxOf(totalBytes, ordered.maxOfOrNull { it.endByteExclusive } ?: 0L).coerceAtLeast(1L)
            for (seg in ordered) {
                val left = (seg.startByte.toDouble() / span.toDouble()).toFloat() * size.width
                val right = (seg.endByteExclusive.toDouble() / span.toDouble()).toFloat() * size.width
                val segWidth = (right - left).coerceAtLeast(1f)
                val ratio = if (seg.length > 0L) {
                    (seg.downloadedBytes.toDouble() / seg.length.toDouble()).toFloat().coerceIn(0f, 1f)
                } else 0f
                val fillColor = when {
                    seg.isComplete || seg.status == SegmentStatus.Done -> successColor
                    seg.status == SegmentStatus.Active -> primaryColor
                    seg.status == SegmentStatus.Failed -> errorColor
                    else -> warningColor
                }
                if (ratio > 0f) {
                    drawRect(
                        color = fillColor,
                        topLeft = Offset(left, 0f),
                        size = Size((segWidth * ratio).coerceAtLeast(1f), size.height),
                    )
                }
                if (left > 1f) {
                    drawLine(
                        color = dividerColor,
                        start = Offset(left, 0f),
                        end = Offset(left, size.height),
                        strokeWidth = 1.5f,
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggleExpand),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Segments: $doneCount/${ordered.size} done" + if (activeCount > 0) " · $activeCount active" else "",
                style = MsMonoSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                if (expanded) "Hide map" else "Details",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                ordered.forEach { seg ->
                    val segPct = if (seg.length > 0L) ((seg.downloadedBytes * 100L) / seg.length).toInt().coerceIn(0, 100) else 0
                    val tag = when {
                        seg.isComplete -> "Done"
                        seg.status == SegmentStatus.Active -> "Active${seg.activeWorkerId?.let { " (conn ${it + 1})" } ?: ""}"
                        seg.status == SegmentStatus.Failed -> "Failed"
                        else -> "Paused"
                    }
                    Text(
                        "#${seg.index + 1} · ${ActionsFormat.formatBytes(seg.startByte)}–${ActionsFormat.formatBytes(seg.endByteExclusive)} · $segPct% · $tag",
                        style = MsMonoSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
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
