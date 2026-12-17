package com.motionsalt.downscaler.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.runtime.LaunchedEffect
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
import com.motionsalt.core.JobResultSelectionState
import com.motionsalt.core.ProjectSelectionState
import com.motionsalt.core.ResultTarget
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

    var multiSelect by remember { mutableStateOf(ProjectSelectionState()) }
    var confirmBulkDelete by remember { mutableStateOf(false) }
    var deletePhoneVideos by remember { mutableStateOf(false) }

    LaunchedEffect(visibleJobs) {
        multiSelect = multiSelect.retainedWith(visibleJobs.map { it.jobId })
    }
    if (multiSelect.active) {
        BackHandler { multiSelect = multiSelect.exit() }
    }

    if (confirmBulkDelete && multiSelect.selectedCount > 0) {
        val count = multiSelect.selectedCount
        AlertDialog(
            onDismissRequest = { confirmBulkDelete = false },
            title = { Text("Delete $count project${if (count == 1) "" else "s"}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "This removes the selected private releases, tags, and job files from GitHub, and cancels any active downloads, partial files, and download notifications for these projects.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { deletePhoneVideos = !deletePhoneVideos },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Checkbox(
                                checked = deletePhoneVideos,
                                onCheckedChange = { deletePhoneVideos = it },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "Also delete already downloaded videos from phone",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    "Completed files saved on your phone are kept unless checked.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                    onClick = {
                        val ids = multiSelect.selectedIds.toList()
                        val wipePhone = deletePhoneVideos
                        confirmBulkDelete = false
                        multiSelect = multiSelect.exit()
                        ActionsRepository.deleteProjects(ids, deletePhoneVideos = wipePhone)
                    },
                ) { Text("Delete ($count)") }
            },
            dismissButton = {
                TextButton(onClick = { confirmBulkDelete = false }) { Text("Cancel") }
            },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            if (multiSelect.active) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            IconButton(
                                enabled = !state.bulkDeleting,
                                onClick = { multiSelect = multiSelect.exit() },
                            ) {
                                Icon(MsIcons.Close, contentDescription = "Exit selection")
                            }
                            Text(
                                "${multiSelect.selectedCount} selected",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                enabled = multiSelect.selectedCount > 0 && !state.bulkDeleting,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                ),
                                onClick = {
                                    deletePhoneVideos = false
                                    confirmBulkDelete = true
                                },
                            ) {
                                if (state.bulkDeleting) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(MsIcons.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Delete")
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            TextButton(
                                enabled = !state.bulkDeleting && multiSelect.selectedCount < visibleJobs.size,
                                onClick = { multiSelect = multiSelect.selectAll(visibleJobs.map { it.jobId }) },
                            ) { Text("Select All") }
                            TextButton(
                                enabled = !state.bulkDeleting && multiSelect.selectedCount > 0,
                                onClick = { multiSelect = multiSelect.deselectAll() },
                            ) { Text("Deselect All") }
                        }
                    }
                }
            } else {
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
                        enabled = !state.syncing && !state.bulkDeleting,
                        onClick = { ActionsRepository.syncHistory(showSpinner = true) },
                    ) {
                        if (state.syncing || state.bulkDeleting) {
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
        }

        state.bulkDeleteReport?.takeIf { it.hasFailures }?.let { report ->
            item {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "Could not delete ${report.failures.size} project${if (report.failures.size == 1) "" else "s"} (${report.succeededIds.size} deleted)",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        report.failures.forEach { failure ->
                            Text(
                                "• ${failure.displayTitle}: ${failure.error ?: "Failed"}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !state.bulkDeleting,
                                onClick = {
                                    ActionsRepository.deleteProjects(
                                        report.failedIds,
                                        deletePhoneVideos = report.deletePhoneVideos,
                                    )
                                },
                            ) {
                                Icon(MsIcons.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Retry failed")
                            }
                            TextButton(
                                enabled = !state.bulkDeleting,
                                onClick = { ActionsRepository.clearBulkDeleteReport() },
                            ) { Text("Dismiss") }
                        }
                    }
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
                JobSummaryCard(
                    job = job,
                    selectionMode = multiSelect.active,
                    selected = multiSelect.isSelected(job.jobId),
                    onClick = {
                        if (multiSelect.active) multiSelect = multiSelect.toggle(job.jobId)
                        else ActionsRepository.selectJob(job.jobId)
                    },
                    onLongClick = {
                        multiSelect = if (multiSelect.active) multiSelect.toggle(job.jobId)
                        else multiSelect.enterWith(job.jobId)
                    },
                )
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
                JobSummaryCard(
                    job = job,
                    selectionMode = multiSelect.active,
                    selected = multiSelect.isSelected(job.jobId),
                    onClick = {
                        if (multiSelect.active) multiSelect = multiSelect.toggle(job.jobId)
                        else ActionsRepository.selectJob(job.jobId)
                    },
                    onLongClick = {
                        multiSelect = if (multiSelect.active) multiSelect.toggle(job.jobId)
                        else multiSelect.enterWith(job.jobId)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun JobSummaryCard(
    job: JobRecord,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
) {
    val activeFile = job.files.lastOrNull { it.stage !in setOf("done", "failed", "queued") }
    TonalCard(
        containerColor = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        modifier = Modifier.combinedClickable(
            onClick = onClick,
            onLongClick = onLongClick,
        ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (selectionMode) {
                Checkbox(
                    checked = selected,
                    onCheckedChange = { onClick() },
                )
            }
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
    val results = remember(job.jobId, job.assets, job.files) {
        JobResultSelectionState.buildSelectableResults(job)
    }
    var selection by remember(job.jobId) { mutableStateOf(JobResultSelectionState(items = results)) }
    LaunchedEffect(results) {
        selection = selection.withItems(results)
    }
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

        // Selectable finished outputs (videos + companion subtitles, including split large videos)
        if (results.isNotEmpty()) {
            item {
                TonalCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Results (${results.size})", style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (job.isActive) {
                                    "Finished files can be queued now while others are still processing."
                                } else {
                                    "${selection.selectedCount} selected · ${ActionsFormat.formatBytes(selection.selectedBytes)}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (job.isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (job.isActive) {
                                Text(
                                    "${selection.selectedCount} selected · ${ActionsFormat.formatBytes(selection.selectedBytes)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TextButton(
                            enabled = selection.readyItems.isNotEmpty() && !selection.allSelected,
                            onClick = { selection = selection.selectAll() },
                        ) {
                            Text("Select All")
                        }
                        TextButton(
                            enabled = !selection.noneSelected,
                            onClick = { selection = selection.deselectAll() },
                        ) {
                            Text("Deselect All")
                        }
                        Spacer(Modifier.weight(1f))
                        Button(
                            enabled = selection.selectedCount > 0,
                            onClick = {
                                ActionsRepository.enqueueSelectedResults(job, selection.selectedItems)
                                selection = selection.deselectAll()
                                onOpenDownloads()
                            },
                        ) {
                            Icon(MsIcons.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (selection.selectedCount > 0) "Download (${selection.selectedCount})" else "Download",
                            )
                        }
                    }

                    results.forEach { res ->
                        val primaryDlId = when (val t = res.target) {
                            is ResultTarget.SingleAsset -> "${job.jobId}:${t.asset.id}"
                            is ResultTarget.SplitVideo -> "${job.jobId}:split:${t.pkg.baseName}"
                        }
                        val dlItem = state.downloads.firstOrNull { it.id == primaryDlId }
                        val checked = res.key in selection.selectedKeys
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = res.isReady) {
                                    selection = selection.toggle(res.key)
                                }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = checked,
                                enabled = res.isReady,
                                onCheckedChange = { selection = selection.toggle(res.key) },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    res.savePath.ifBlank { res.displayName },
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val meta = buildString {
                                    append(ActionsFormat.formatBytes(res.primaryBytes))
                                    res.subtitleAsset?.let { sub ->
                                        append(" + subtitle (${ActionsFormat.formatBytes(sub.sizeBytes)})")
                                    }
                                    when (dlItem?.state) {
                                        DownloadItemState.Queued -> append(" · Queued")
                                        DownloadItemState.Downloading -> append(" · Downloading ${String.format(Locale.US, "%.0f%%", dlItem.progress * 100f)}")
                                        DownloadItemState.Paused -> append(" · Paused ${String.format(Locale.US, "%.0f%%", dlItem.progress * 100f)}")
                                        DownloadItemState.WaitingForNetwork -> append(" · Waiting for network")
                                        DownloadItemState.LinkExpired -> append(" · Link expired")
                                        DownloadItemState.Done -> append(" · Saved")
                                        DownloadItemState.Failed -> append(" · Failed")
                                        DownloadItemState.Cancelled -> append(" · Cancelled")
                                        null -> {}
                                    }
                                }
                                Text(
                                    meta,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (dlItem?.state == DownloadItemState.Done) Ms.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (res.missingParts.isNotEmpty()) {
                                    Text(
                                        "Missing split parts: ${res.missingParts.joinToString(", ")}",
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
