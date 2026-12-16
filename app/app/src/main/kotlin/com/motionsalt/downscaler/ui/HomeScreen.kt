package com.motionsalt.downscaler.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.motionsalt.core.ActionsFormat
import com.motionsalt.core.DownloadItemState
import com.motionsalt.core.FileProgress
import com.motionsalt.core.JobRecord
import com.motionsalt.core.StoreSecretState
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.data.ActionsUiState
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.StatusPill
import com.motionsalt.downscaler.ui.components.TonalCard
import com.motionsalt.downscaler.ui.theme.Ms
import com.motionsalt.downscaler.ui.theme.MsMonoSmall
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HomeScreen(
    state: ActionsUiState,
    onOpenNewJob: () -> Unit,
    onOpenDownloads: () -> Unit,
) {
    val selected = state.selectedJob
    if (selected != null) {
        BackHandler { ActionsRepository.selectJob(null) }
        JobDetailScreen(
            job = selected,
            state = state,
            onBack = { ActionsRepository.selectJob(null) },
            onOpenDownloads = onOpenDownloads,
        )
        return
    }

    val visibleJobs = remember(state.jobs) {
        state.jobs.filterNot { it.isInspect && it.isComplete }
    }
    val activeJobs = remember(visibleJobs) { visibleJobs.filter { it.isActive } }
    val pastJobs = remember(visibleJobs) { visibleJobs.filterNot { it.isActive } }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Jobs", style = MaterialTheme.typography.headlineMedium)
                    state.connection?.let { c ->
                        Text(
                            "@${c.username} · ${c.processorRepo}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                IconButton(
                    enabled = !state.syncing,
                    onClick = { ActionsRepository.syncHistory(showSpinner = true) },
                ) {
                    if (state.syncing) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(MsIcons.Refresh, contentDescription = "Refresh jobs")
                    }
                }
                Button(onClick = onOpenNewJob) {
                    Text("New job")
                }
            }
        }

        if (state.connection?.storeSecretState == StoreSecretState.Missing) {
            item {
                Surface(
                    color = Ms.colors.warningContainer,
                    contentColor = Ms.colors.onWarningContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(MsIcons.Warning, contentDescription = null)
                        Text(
                            "Secret MSD_STORE_TOKEN is not set on ${state.connection.processorFullName}. Runs cannot write to private storage until it is configured.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }

        if (visibleJobs.isEmpty() && !state.syncing) {
            item {
                TonalCard {
                    Icon(
                        MsIcons.Movie,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(32.dp),
                    )
                    Text("No jobs yet", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Paste direct links, Google Drive links, magnets, or pick a .torrent file to downscale privately on GitHub Actions.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onOpenNewJob) {
                        Text("Create your first job")
                    }
                }
            }
        }

        if (activeJobs.isNotEmpty()) {
            item {
                Text(
                    "Active (${activeJobs.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            items(activeJobs, key = { it.jobId }) { job ->
                JobSummaryCard(job = job, onClick = { ActionsRepository.selectJob(job.jobId) })
            }
        }

        if (pastJobs.isNotEmpty()) {
            item {
                Text(
                    "History (${pastJobs.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            items(pastJobs, key = { it.jobId }) { job ->
                JobSummaryCard(job = job, onClick = { ActionsRepository.selectJob(job.jobId) })
            }
        }
    }
}

@Composable
private fun JobSummaryCard(job: JobRecord, onClick: () -> Unit) {
    val activeFile = job.files.lastOrNull { it.stage !in setOf("done", "failed", "queued") }
    TonalCard(
        modifier = Modifier.clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                job.displayTitle,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            JobStatusBadge(job)
        }
        val subtitle = buildString {
            append(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(job.createdAtMs)))
            if (job.outputAssets.isNotEmpty()) append(" · ${job.outputAssets.size} file(s) ready")
            job.totalReductionPct?.let { pct ->
                append(" · ${ActionsFormat.formatSavings(pct)}")
            }
        }
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (job.isActive) {
            val line = activeFile?.let { fp ->
                buildString {
                    append(fp.stageLabel)
                    fp.percent?.let { append(" · ${String.format(Locale.US, "%.0f%%", it)}") }
                    fp.speedBps?.let { append(" · ${ActionsFormat.formatSpeed(it)}") }
                    fp.speedMultiplier?.let { append(" · ${String.format(Locale.US, "%.2fx", it)}") }
                    fp.etaSeconds?.let { append(" · ETA ${ActionsFormat.formatEta(it)}") }
                }
            } ?: "Waiting for runner…"
            Text(line, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            val pct = activeFile?.percent
            if (pct != null) {
                LinearProgressIndicator(
                    progress = { (pct / 100.0).toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        } else if (job.totalOriginalBytes > 0L) {
            Text(
                "${ActionsFormat.formatBytes(job.totalOriginalBytes)} → ${ActionsFormat.formatBytes(job.totalFinalBytes)}",
                style = MsMonoSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun JobStatusBadge(job: JobRecord) {
    val (icon, bg, fg) = when {
        job.isComplete -> Triple(MsIcons.CheckCircle, Ms.colors.successContainer, Ms.colors.onSuccessContainer)
        job.isFailed || job.isNeedsAttention -> Triple(MsIcons.Error, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
        job.isCancelled || job.isPausedTimeout -> Triple(MsIcons.Warning, Ms.colors.warningContainer, Ms.colors.onWarningContainer)
        job.isActive -> Triple(MsIcons.Sync, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
        else -> Triple(MsIcons.Schedule, MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
    }
    StatusPill(label = job.statusLabel, icon = icon, containerColor = bg, contentColor = fg)
}

@Composable
private fun JobDetailScreen(
    job: JobRecord,
    state: ActionsUiState,
    onBack: () -> Unit,
    onOpenDownloads: () -> Unit,
) {
    var selectedAssetIds by remember(job.jobId) { mutableStateOf(setOf<Long>()) }
    var confirmDelete by remember { mutableStateOf(false) }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Remove job?") },
            text = { Text("This deletes the private release and output assets for this job from GitHub and removes it from history.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    ActionsRepository.deleteRemoteJob(job.jobId)
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(MsIcons.ArrowBack, contentDescription = "Back")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        job.displayTitle,
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        buildString {
                            append(job.jobId)
                            if (job.effectiveGeneration > 0) append(" · gen ${job.effectiveGeneration}")
                            job.runId?.let { append(" · run #$it") }
                        },
                        style = MsMonoSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { ActionsRepository.syncHistory(showSpinner = true) }) {
                    Icon(MsIcons.Refresh, contentDescription = "Refresh")
                }
            }
        }

        item {
            TonalCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    JobStatusBadge(job)
                    job.totalReductionPct?.let { pct ->
                        Text(
                            ActionsFormat.formatSavings(pct),
                            style = MaterialTheme.typography.titleSmall,
                            color = if (pct >= 0) Ms.colors.success else Ms.colors.warning,
                        )
                    }
                }
                if (job.totalOriginalBytes > 0L) {
                    Text(
                        "Total: ${ActionsFormat.formatBytes(job.totalOriginalBytes)} → ${ActionsFormat.formatBytes(job.totalFinalBytes)}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (job.effectiveGeneration > 0 || !job.leaseOwner.isNullOrBlank() || job.lastHeartbeatMs != null) {
                    val hbText = job.lastHeartbeatMs?.let { ts ->
                        DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(ts))
                    }
                    Text(
                        buildString {
                            append("Gen ${job.effectiveGeneration}")
                            job.runId?.let { append(" · Run #$it") }
                            job.leaseOwner?.let { append(" · Lease $it") }
                            hbText?.let { append(" · Heartbeat $it") }
                        },
                        style = MsMonoSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (job.isNeedsAttention) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            buildString {
                                append("Handover needs attention. Checkpoint is preserved safely")
                                job.needsAttentionReason?.takeIf { it.isNotBlank() }?.let { append(": $it") }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                } else if (job.isContinuing) {
                    Text(
                        "Reached the 5h checkpoint limit. Automatic handover queued generation ${job.effectiveGeneration + 1} and will resume unfinished files without redoing completed ones.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (job.isPausedTimeout) {
                    Text(
                        "Reached the checkpoint time limit. Tap Resume to continue from the remaining files.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!job.deleteError.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "Delete failed: ${job.deleteError}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedButton(onClick = { ActionsRepository.deleteRemoteJob(job.jobId) }) {
                                Icon(MsIcons.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Retry delete")
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (job.isActive) {
                        OutlinedButton(onClick = { ActionsRepository.cancelJob(job.jobId) }) {
                            Icon(MsIcons.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Cancel")
                        }
                    } else if (job.isFailed || job.isCancelled || job.isPausedTimeout || job.isNeedsAttention) {
                        Button(onClick = { ActionsRepository.retryOrResumeJob(job.jobId) }) {
                            Icon(MsIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (job.doneFileCount > 0 || job.isPausedTimeout || job.isNeedsAttention) "Resume unfinished" else "Retry")
                        }
                    }
                    if (!job.isActive) {
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { confirmDelete = true }) {
                            Icon(MsIcons.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Delete")
                        }
                    }
                }
            }
        }

        // Available private release assets (download while processing supported!)
        val outputs = job.outputAssets
        val splitPackages = job.splitPackages
        val zip = job.zipAsset
        if (outputs.isNotEmpty() || splitPackages.isNotEmpty() || zip != null) {
            item {
                TonalCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Available files", style = MaterialTheme.typography.titleMedium)
                            if (job.isActive) {
                                Text(
                                    "Finished files can be downloaded now while others are still processing.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        if (outputs.size > 1) {
                            TextButton(onClick = {
                                selectedAssetIds = if (selectedAssetIds.size == outputs.size) emptySet()
                                else outputs.mapTo(LinkedHashSet()) { it.id }
                            }) {
                                Text(if (selectedAssetIds.size == outputs.size) "None" else "Select all")
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (selectedAssetIds.isNotEmpty()) {
                            Button(onClick = {
                                val chosen = outputs.filter { it.id in selectedAssetIds }
                                ActionsRepository.downloadAssets(job, chosen)
                                selectedAssetIds = emptySet()
                                onOpenDownloads()
                            }) {
                                Icon(MsIcons.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Download (${selectedAssetIds.size})")
                            }
                        } else if (outputs.size > 1) {
                            Button(onClick = {
                                ActionsRepository.downloadAssets(job, outputs)
                                onOpenDownloads()
                            }) {
                                Icon(MsIcons.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Download all (${outputs.size})")
                            }
                        }
                        if (zip != null) {
                            OutlinedButton(onClick = {
                                ActionsRepository.downloadAsset(job, zip)
                                onOpenDownloads()
                            }) {
                                Icon(MsIcons.Archive, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("ZIP (${ActionsFormat.formatBytes(zip.sizeBytes)})")
                            }
                        }
                    }

                    outputs.forEach { asset ->
                        val dlItem = state.downloads.firstOrNull { it.jobId == job.jobId && it.assetId == asset.id }
                        val displayName = job.displayNameForAsset(asset.name)
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (outputs.size > 1) {
                                Checkbox(
                                    checked = asset.id in selectedAssetIds,
                                    onCheckedChange = { checked ->
                                        selectedAssetIds = if (checked) selectedAssetIds + asset.id else selectedAssetIds - asset.id
                                    },
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(displayName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    buildString {
                                        append(ActionsFormat.formatBytes(asset.sizeBytes))
                                        when (dlItem?.state) {
                                            DownloadItemState.Downloading -> append(" · Downloading ${String.format(Locale.US, "%.0f%%", dlItem.progress * 100f)}")
                                            DownloadItemState.Done -> append(" · Saved")
                                            DownloadItemState.Failed -> append(" · Failed")
                                            else -> {}
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(
                                enabled = dlItem?.state != DownloadItemState.Downloading,
                                onClick = {
                                    ActionsRepository.downloadAsset(job, asset)
                                    onOpenDownloads()
                                },
                            ) {
                                Icon(
                                    if (dlItem?.state == DownloadItemState.Done) MsIcons.CheckCircle else MsIcons.Download,
                                    contentDescription = "Download $displayName",
                                    tint = if (dlItem?.state == DownloadItemState.Done) Ms.colors.success else MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }

                    splitPackages.forEach { pkg ->
                        val dlId = "${job.jobId}:split:${pkg.baseName}"
                        val dlItem = state.downloads.firstOrNull { it.id == dlId }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(pkg.displayName, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val meta = buildString {
                                    append("${pkg.partAssets.size} parts · ${ActionsFormat.formatBytes(pkg.totalBytes)}")
                                    when (dlItem?.state) {
                                        DownloadItemState.Downloading -> append(" · Downloading ${String.format(Locale.US, "%.0f%%", dlItem.progress * 100f)}")
                                        DownloadItemState.Done -> append(" · Reassembled")
                                        DownloadItemState.Failed -> append(" · Failed (resume ready)")
                                        else -> {}
                                    }
                                }
                                Text(
                                    meta,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (pkg.missingParts.isNotEmpty()) {
                                    Text(
                                        "Missing split parts: ${pkg.missingParts.joinToString(", ")}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                } else if (!dlItem?.error.isNullOrBlank()) {
                                    Text(
                                        dlItem!!.error!!,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                            IconButton(
                                enabled = pkg.isComplete && dlItem?.state != DownloadItemState.Downloading,
                                onClick = {
                                    ActionsRepository.downloadSplitPackage(job, pkg)
                                    onOpenDownloads()
                                },
                            ) {
                                Icon(
                                    if (dlItem?.state == DownloadItemState.Done) MsIcons.CheckCircle else MsIcons.Download,
                                    contentDescription = "Download and reassemble ${pkg.displayName}",
                                    tint = if (dlItem?.state == DownloadItemState.Done) Ms.colors.success else MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }

        // Per-file live timeline
        item {
            Text(
                "Per-file timeline",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (job.files.isEmpty()) {
            item {
                TonalCard {
                    Text(
                        if (job.isActive) "Waiting for runner to post the first progress update…"
                        else "No per-file timeline entries recorded.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(job.files, key = { it.fileKey }) { fp ->
                FileTimelineRow(fp)
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun FileTimelineRow(fp: FileProgress) {
    val (icon, tint) = when (fp.stage) {
        "done", "inspected" -> MsIcons.CheckCircle to Ms.colors.success
        "failed" -> MsIcons.Error to MaterialTheme.colorScheme.error
        "queued" -> MsIcons.Schedule to MaterialTheme.colorScheme.onSurfaceVariant
        else -> MsIcons.Sync to MaterialTheme.colorScheme.primary
    }
    TonalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    fp.displayName?.takeIf { it.isNotBlank() } ?: fp.fileKey,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    buildString {
                        append(fp.stageLabel)
                        fp.encoder?.let { append(" · ${if (it == "hevc_nvenc") "GPU HEVC" else "CPU HEVC"}") }
                        fp.percent?.let { append(" · ${String.format(Locale.US, "%.1f%%", it)}") }
                        fp.speedBps?.let { append(" · ${ActionsFormat.formatSpeed(it)}") }
                        fp.speedMultiplier?.let { append(" · ${String.format(Locale.US, "%.2fx", it)}") }
                        fp.etaSeconds?.let { append(" · ETA ${ActionsFormat.formatEta(it)}") }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (fp.stage !in setOf("done", "failed", "queued", "inspected")) {
            val pct = fp.percent
            if (pct != null) {
                LinearProgressIndicator(
                    progress = { (pct / 100.0).toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            val doneBytes = fp.bytes
            if (doneBytes != null) {
                Text(
                    buildString {
                        append(ActionsFormat.formatBytes(doneBytes))
                        fp.totalBytes?.let { append(" / ${ActionsFormat.formatBytes(it)}") }
                    },
                    style = MsMonoSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        val origBytes = fp.originalBytes
        val outBytes = fp.finalBytes
        if (fp.stage == "done" && origBytes != null && outBytes != null) {
            val saved = fp.reductionPct?.let { " (${ActionsFormat.formatSavings(it)})" }.orEmpty()
            Text(
                "${ActionsFormat.formatBytes(origBytes)} → ${ActionsFormat.formatBytes(outBytes)}$saved",
                style = MsMonoSmall,
                color = if ((fp.reductionPct ?: 0.0) >= 0.0) Ms.colors.success else Ms.colors.warning,
            )
        }
        if (fp.stage == "failed") {
            Text(
                ActionsFormat.friendlyError(fp.error),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}
