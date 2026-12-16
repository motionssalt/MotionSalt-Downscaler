package com.motionsalt.downscaler.ui

import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.motionsalt.core.Job
import com.motionsalt.core.OutputSelectionState
import com.motionsalt.core.RemoteDownloadJob
import com.motionsalt.core.RemoteWorkflowState
import com.motionsalt.core.dl.DlNotifications
import com.motionsalt.core.dl.DlState
import com.motionsalt.core.formatDuration
import com.motionsalt.downscaler.data.GitHubDownloadManager
import com.motionsalt.downscaler.data.Phase
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.data.SessionState
import com.motionsalt.downscaler.dl.Destinations
import com.motionsalt.downscaler.dl.DownloadService
import com.motionsalt.downscaler.dl.Downloads
import com.motionsalt.downscaler.dl.Packaging
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.StatusPill
import com.motionsalt.downscaler.ui.components.TonalCard
import com.motionsalt.downscaler.ui.theme.Ms

/** Unified Download Manager: GitHub remote downloads + Colab transfers/processing + Individual & ZIP file downloads. */
@Composable
fun DownloadsScreen(session: SessionState) {
    val context = LocalContext.current
    val records by Downloads.items.collectAsState()
    val live by Downloads.live.collectAsState()
    val remoteJobs by GitHubDownloadManager.remoteJobs.collectAsState()
    val ghBusy by GitHubDownloadManager.busy.collectAsState()
    val ghError by GitHubDownloadManager.error.collectAsState()
    var error by remember { mutableStateOf<String?>(null) }
    var folder by remember { mutableStateOf(Destinations.tree(context)) }
    var askNotifications by remember { mutableStateOf(false) }
    var partMb by remember { mutableStateOf(SessionRepository.prefs.partSizeMb) }
    val notificationsOn = remember(records.size) { context.getSystemService(NotificationManager::class.java).areNotificationsEnabled() }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) { Destinations.remember(context, uri); folder = uri }
    }

    LaunchedEffect(Unit) { Downloads.store(context); Packaging.watch(context) }

    val selectionStates = remember { mutableStateMapOf<String, OutputSelectionState>() }
    val finishedJobs = session.jobs.orEmpty().filter { !it.active }

    LaunchedEffect(finishedJobs.map { it.id }, session.phase) {
        if (session.phase == Phase.Connected) {
            finishedJobs.forEach { j ->
                SessionRepository.loadOutputFiles(j.id)
            }
        }
    }
    LaunchedEffect(session.outputFilesByJob) {
        session.outputFilesByJob.forEach { (jid, files) ->
            val cur = selectionStates[jid] ?: OutputSelectionState()
            selectionStates[jid] = cur.withFiles(files, selectAllByDefault = cur.files.isEmpty() && files.isNotEmpty())
        }
    }

    if (askNotifications) AlertDialog(
        onDismissRequest = { askNotifications = false },
        title = { Text("Turn on notifications?") },
        text = { Text("Notifications show download progress and keep long transfers running reliably in the background.") },
        confirmButton = { TextButton({ askNotifications = false; context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }) { Text("Open settings") } },
        dismissButton = { TextButton({ askNotifications = false }) { Text("Not now") } },
    )

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
    ) {
        item {
            Text("Downloads", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 16.dp))
            Text(
                if (folder != null) "Saving to your chosen folder"
                else "Saving to Movies/MotionSalt Downscaler (videos) and Download/MotionSalt Downscaler (other files)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            PermissionsCard()
            if (Destinations.hasLostTree(context)) Text("Permission for the save folder was lost. Choose it again.", color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ pickFolder.launch(null) }) { Text("Use another folder", maxLines = 1, softWrap = false) }
                TextButton({ context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }) { Text("Battery settings") }
            }
            if (!notificationsOn) Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("Notifications are off, so progress is only visible inside the app.")
                    TextButton({
                        context.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
                        )
                    }) { Text("Open notification settings") }
                }
            }
            ghError?.let {
                Text("GitHub: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Spacer(Modifier.height(6.dp))
            PackagingStatus(partMb) { partMb = it; SessionRepository.prefs.partSizeMb = it }
        }

        // Section 1: Remote GitHub Actions Jobs + Live Progress & Timeline
        if (remoteJobs.isNotEmpty()) {
            item {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("GitHub Actions Remote Downloads", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { GitHubDownloadManager.refreshNow() }, enabled = !ghBusy) {
                        Text("Refresh")
                    }
                }
            }
            items(remoteJobs, key = { "gh-" + it.jobId }) { rj ->
                val linkedColabJob = session.jobs.orEmpty().firstOrNull { it.id == rj.colabJobId }
                RemoteGitHubJobCard(
                    job = rj,
                    linkedColabJob = linkedColabJob,
                    colabConnected = session.phase == Phase.Connected,
                    busy = ghBusy,
                    onCancel = { GitHubDownloadManager.cancelRemoteJob(rj.jobId) },
                    onRetry = { GitHubDownloadManager.retryRemoteJob(rj.jobId, SessionRepository.prefs.plan) },
                    onHandOff = { GitHubDownloadManager.handOffArtifactsToColab(rj.jobId, SessionRepository.prefs.plan) },
                    onCleanup = { GitHubDownloadManager.cleanupJobArtifacts(rj.jobId) },
                )
            }
        }

        // Section 2: Processed Outputs (Individual & ZIP selection)
        if (finishedJobs.isNotEmpty()) {
            item {
                Text("Completed Jobs (Individual & ZIP Downloads)", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 6.dp))
            }
            items(finishedJobs, key = { "job-" + it.id }) { job ->
                val files = session.outputFilesByJob[job.id].orEmpty()
                val sel = selectionStates[job.id] ?: OutputSelectionState(files = files)
                JobOutputsSelectionCard(
                    job = job,
                    selection = sel,
                    partMb = partMb,
                    onReload = { SessionRepository.loadOutputFiles(job.id) { msg -> error = msg } },
                    onToggle = { rel -> selectionStates[job.id] = sel.toggle(rel) },
                    onSelectAll = { selectionStates[job.id] = sel.selectAll() },
                    onClear = { selectionStates[job.id] = sel.clear() },
                    onDownloadSelected = {
                        val picked = sel.selectedFiles
                        if (picked.isEmpty()) {
                            error = "Select at least one file to download."
                        } else {
                            error = null
                            Packaging.enqueueSelectedFiles(context, job.id, picked)
                            if (!notificationsOn) askNotifications = true
                        }
                    },
                )
            }
        }

        // Section 3: On-Device Downloads Queue
        if (records.isNotEmpty()) {
            item {
                Text("Device Download Queue", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 6.dp))
            }
            items(records.reversed(), key = { it.id }) { r ->
                val s = live?.takeIf { it.id == r.id }
                val done = s?.doneBytes ?: r.doneBytes
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(r.name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                            StatusPill(
                                label = "Colab -> Device",
                                icon = MsIcons.Download,
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                        val facts = listOfNotNull(
                            r.state.name.lowercase().replace('_', ' '),
                            r.size?.let { "${DlNotifications.bytes(done)} of ${DlNotifications.bytes(it)}" },
                            DlNotifications.speed(s?.speedBps ?: 0.0),
                            DlNotifications.eta(s?.etaS)?.let { "ETA $it" },
                        )
                        Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                        r.message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                        val size = r.size
                        if (size != null && size > 0) {
                            LinearProgressIndicator(progress = { (done.toFloat() / size).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        } else if (!r.state.terminal) LinearProgressIndicator(Modifier.fillMaxWidth())
                        Row {
                            fun act(a: String) = DownloadService.send(context, a, r.id)
                            if (r.state == DlState.PAUSED) TextButton({ act(DownloadService.ACTION_RESUME) }) { Text("Resume") }
                            else if (!r.state.terminal) TextButton({ act(DownloadService.ACTION_PAUSE) }) { Text("Pause") }
                            if (r.state == DlState.FAILED) TextButton({ act(DownloadService.ACTION_RETRY) }) { Text("Retry") }
                            if (!r.state.terminal) TextButton({ act(DownloadService.ACTION_CANCEL) }) { Text("Cancel") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JobOutputsSelectionCard(
    job: Job,
    selection: OutputSelectionState,
    partMb: Int,
    onReload: () -> Unit,
    onToggle: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onDownloadSelected: () -> Unit,
) {
    val files = selection.files
    TonalCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(job.title, style = MaterialTheme.typography.titleSmall)
                Text(
                    "${files.size} file(s) · ${DlNotifications.bytes(selection.totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onReload) { Text(if (files.isEmpty()) "Load files" else "Refresh") }
        }

        if (files.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onSelectAll, enabled = !selection.allSelected) { Text("Select All") }
                    OutlinedButton(onClick = onClear, enabled = !selection.noneSelected) { Text("Clear") }
                }
                Text(
                    "${selection.selectedCount} of ${selection.totalCount} · ${DlNotifications.bytes(selection.selectedBytes)}",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                files.forEach { f ->
                    val checked = f.relPath in selection.selectedRelPaths
                    Surface(
                        onClick = { onToggle(f.relPath) },
                        color = if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = { onToggle(f.relPath) })
                            Column(Modifier.weight(1f)) {
                                Text(f.filename, style = MaterialTheme.typography.bodyMedium)
                                val sub = buildList {
                                    if (f.relPath != f.filename) add(f.relPath)
                                    add(DlNotifications.bytes(f.sizeBytes))
                                    f.sha256?.let { add("SHA ${it.take(8)}") }
                                }.joinToString(" · ")
                                Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onDownloadSelected,
                    enabled = !selection.noneSelected,
                ) {
                    Text("Download Individually (${selection.selectedCount})")
                }
            }
        }

        PackageButtons(
            job = job,
            partMb = partMb,
            selectedRelPaths = if (files.isEmpty()) null else selection.selectedFiles.map { it.relPath },
            totalFileCount = files.size,
        )
    }
}

@Composable
private fun RemoteGitHubJobCard(
    job: RemoteDownloadJob,
    linkedColabJob: Job?,
    colabConnected: Boolean,
    busy: Boolean,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onHandOff: () -> Unit,
    onCleanup: () -> Unit,
) {
    var showTimeline by remember(job.jobId) { mutableStateOf(job.active) }
    val (pillBg, pillFg) = when (job.workflowState) {
        RemoteWorkflowState.TransferCompleted -> Ms.colors.successContainer to Ms.colors.onSuccessContainer
        RemoteWorkflowState.Failed -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        RemoteWorkflowState.Cancelled -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
        RemoteWorkflowState.DownloadCompleted -> Ms.colors.warningContainer to Ms.colors.onWarningContainer
        else -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
    }
    val activeService = when {
        linkedColabJob?.active == true -> "GitHub Actions + Colab Processing"
        job.workflowState == RemoteWorkflowState.TransferringToColab -> "Transfer (GitHub -> Colab)"
        job.workflowState == RemoteWorkflowState.TransferCompleted && linkedColabJob != null -> "Google Colab (${linkedColabJob.state})"
        else -> "GitHub Actions (${job.owner}/${job.repo})"
    }

    TonalCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Job ${job.jobId}", style = MaterialTheme.typography.titleMedium)
            StatusPill(job.workflowState.label, MsIcons.Sync, pillBg, pillFg)
        }
        Text("Handled by: $activeService · Stage: ${job.stage.replace('_', ' ')}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(job.currentOperation, style = MaterialTheme.typography.bodyMedium)

        val overallKnown = job.totalBytes > 0L || job.completedCount > 0 ||
            job.workflowState == RemoteWorkflowState.DownloadCompleted ||
            job.workflowState == RemoteWorkflowState.TransferCompleted
        if (job.active) {
            if (!overallKnown ||
                job.workflowState == RemoteWorkflowState.WaitingForRunner ||
                job.workflowState == RemoteWorkflowState.RunnerInitializing
            ) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(
                    progress = { (job.overallPct / 100.0).toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        val summaryFacts = listOfNotNull(
            if (overallKnown) "${job.overallPct.toInt()}% overall" else null,
            if (job.totalBytes > 0) "${DlNotifications.bytes(job.downloadedBytes)} / ${DlNotifications.bytes(job.totalBytes)}" else if (job.downloadedBytes > 0) DlNotifications.bytes(job.downloadedBytes) else null,
            DlNotifications.speed(job.downloadSpeedBps ?: 0.0)?.let { "DL $it" },
            DlNotifications.speed(job.transferSpeedBps ?: 0.0)?.let { "Xfer $it" },
            DlNotifications.eta(job.etaS)?.let { "ETA $it" },
            if (job.failedCount > 0) "Done ${job.completedCount} · Active ${job.activeCount} · Pending ${job.pendingCount} · Failed ${job.failedCount}" else "Done ${job.completedCount} · Active ${job.activeCount} · Pending ${job.pendingCount}",
        )
        Text(summaryFacts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        linkedColabJob?.let { cj ->
            val failedBeforeTransfer = cj.totalCount == 0 && cj.doneCount == 0 && job.workflowState == RemoteWorkflowState.Failed
            Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.small) {
                Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (failedBeforeTransfer) {
                        Text(
                            "Colab Handoff: Not started (remote download failed before transfer)",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    } else {
                        Text(
                            "Colab Processing: ${cj.state.uppercase()} · ${cj.stageTitle ?: cj.currentFile ?: cj.title}",
                            style = MaterialTheme.typography.labelLarge,
                        )
                        cj.pct?.let { p ->
                            LinearProgressIndicator(progress = { (p / 100.0).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                        }
                        Text(
                            "Completed ${cj.doneCount}/${cj.totalCount} · Failed ${cj.failedCount}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        // Independent per-file status rows
        if (job.files.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                job.files.forEachIndexed { idx, f ->
                    val procMatch = linkedColabJob?.results?.firstOrNull { it.sourceFilename == f.filename }
                    val procLabel = when {
                        procMatch?.status == "ok" -> "Completed (${procMatch.outputFilename ?: "done"})"
                        procMatch?.status == "failed" -> "Failed"
                        linkedColabJob?.active == true && linkedColabJob.currentFile == f.filename -> "Processing ${linkedColabJob.pct?.toInt() ?: 0}%"
                        f.queuedForProcessing -> "Queued on Colab"
                        else -> "Waiting"
                    }
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, shape = MaterialTheme.shapes.small) {
                        Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("File ${idx + 1}: ${f.filename}", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                f.totalBytes?.let { Text(DlNotifications.bytes(it), style = MaterialTheme.typography.labelSmall) }
                            }
                            val dlKnown = f.totalBytes != null || f.downloadStatus == "completed"
                            val dlPctLabel = if (dlKnown) "${f.downloadPct.toInt()}%" else DlNotifications.bytes(f.downloadedBytes)
                            val dlEtaLabel = DlNotifications.eta(f.downloadEtaS)?.let { " · ETA $it" }.orEmpty()
                            Text(
                                "GitHub DL: ${f.downloadStatus} ($dlPctLabel${DlNotifications.speed(f.downloadSpeedBps ?: 0.0)?.let { " · $it" }.orEmpty()}$dlEtaLabel)",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (f.downloadStatus == "downloading" && !dlKnown) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            } else if (f.downloadStatus == "downloading" || f.downloadStatus == "completed") {
                                LinearProgressIndicator(
                                    progress = { (f.downloadPct / 100.0).toFloat().coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            val xferPctLabel = if (f.transferStatus == "transferring" || f.transferStatus == "completed" || f.transferStatus == "artifact_ready") {
                                "${f.transferPct.toInt()}%"
                            } else {
                                f.transferStatus.replace('_', ' ')
                            }
                            val xferEtaLabel = DlNotifications.eta(f.transferEtaS)?.let { " · ETA $it" }.orEmpty()
                            Text(
                                "Verify: ${f.verificationStatus} · Transfer: $xferPctLabel${DlNotifications.speed(f.transferSpeedBps ?: 0.0)?.let { " · $it" }.orEmpty()}$xferEtaLabel · Colab: $procLabel",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (f.transferStatus == "preparing") {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            } else if (f.transferStatus == "transferring" || f.transferStatus == "completed" || f.transferStatus == "artifact_ready") {
                                LinearProgressIndicator(
                                    progress = { (f.transferPct / 100.0).toFloat().coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            f.error?.let { ferr ->
                                Text(ferr, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }

        // Benchmarks summary when recorded
        val b = job.benchmarks
        if (b.initDurationS != null || b.downloadDurationS != null || b.totalDurationS != null) {
            val benchParts = listOfNotNull(
                b.initDurationS?.let { "Init ${formatDuration(it)}" },
                b.downloadDurationS?.let { "DL ${formatDuration(it)}" },
                b.transferDurationS?.let { "Transfer ${formatDuration(it)}" },
                b.totalDurationS?.let { "Total ${formatDuration(it)}" },
            )
            Text("Measured timings: ${benchParts.joinToString(" · ")}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }

        job.error?.let { err ->
            Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        // Live Timeline toggle + entries
        if (job.timeline.isNotEmpty()) {
            TextButton(onClick = { showTimeline = !showTimeline }) {
                Text(if (showTimeline) "Hide activity timeline (${job.timeline.size})" else "Show activity timeline (${job.timeline.size})")
            }
            if (showTimeline) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = MaterialTheme.shapes.small) {
                    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        job.timeline.takeLast(20).forEach { ev ->
                            Text(ev.timelineLine(), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (job.active) {
                OutlinedButton(onClick = onCancel, enabled = !busy) { Text("Cancel") }
            }
            if (job.workflowState == RemoteWorkflowState.DownloadCompleted && colabConnected && job.artifacts.isNotEmpty()) {
                Button(onClick = onHandOff, enabled = !busy) { Text("Transfer to Colab") }
            }
            if (job.workflowState == RemoteWorkflowState.Failed || job.workflowState == RemoteWorkflowState.Cancelled) {
                if (job.urls.isNotEmpty()) {
                    Button(onClick = onRetry, enabled = !busy) { Text("Retry") }
                } else {
                    Text("To retry a torrent, inspect it again in New Job and select the files.")
                }
            }
            if (!job.artifactsCleaned && (job.artifacts.isNotEmpty() || !job.active)) {
                TextButton(onClick = onCleanup, enabled = !busy) { Text("Clean artifacts") }
            }
        }
    }
}
