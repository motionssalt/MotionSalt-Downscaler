@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.motionsalt.downscaler.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalHapticFeedback
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.motionsalt.core.AiSubtitleOptions
import com.motionsalt.core.AiSubtitleRequest
import com.motionsalt.core.BatchItem
import com.motionsalt.core.JobConfigRequest
import com.motionsalt.core.InputBatch
import com.motionsalt.core.NotificationModel
import com.motionsalt.core.DownloadBackend
import com.motionsalt.core.ProcessPlan
import com.motionsalt.core.isMagnetUri
import com.motionsalt.core.resolveBackendAvailability
import com.motionsalt.core.TorrentItem
import com.motionsalt.core.formatBytes
import com.motionsalt.core.formatDuration
import com.motionsalt.downscaler.data.GitHubDownloadManager
import com.motionsalt.downscaler.data.Phase
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.data.SessionState
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.StatusPill
import com.motionsalt.downscaler.ui.components.TonalCard
import com.motionsalt.downscaler.ui.theme.Ms

private enum class InputSourceMode { Links, TorrentFile, Magnet }

@Composable
fun NewJobScreen(
    session: SessionState,
    onOpenLogs: () -> Unit,
    onJobStarted: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(InputSourceMode.Links) }
    var linksText by remember { mutableStateOf("") }
    var magnetText by remember { mutableStateOf("") }
    var timeoutText by remember { mutableStateOf("60") }
    var connections by remember { mutableStateOf(SessionRepository.prefs.downloadConnections) }
    var showPolicyDialog by remember { mutableStateOf(false) }
    var pendingTorrentAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    val torrentFilePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val bytes = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
        if (bytes == null || bytes.isEmpty()) return@rememberLauncherForActivityResult
        var name = "upload.torrent"
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: name
            }
        }
        val tmo = timeoutText.toDoubleOrNull()?.coerceIn(5.0, 300.0) ?: 60.0
        SessionRepository.uploadTorrent(name, bytes, tmo)
    }

    fun requireTorrentAck(action: () -> Unit) {
        if (SessionRepository.prefs.torrentRiskAccepted) {
            action()
        } else {
            pendingTorrentAction = action
            showPolicyDialog = true
        }
    }

    val activeBatch = session.batches.firstOrNull { it.id == session.selectedBatchId }
        ?: session.batches.firstOrNull { it.state == "ready" }
        ?: session.batches.firstOrNull()

    val plan = rememberPlanState()
    val ghConn by GitHubDownloadManager.connection.collectAsState()
    val selectedBackend by GitHubDownloadManager.selectedBackend.collectAsState()
    val ghBusy by GitHubDownloadManager.busy.collectAsState()
    val ghError by GitHubDownloadManager.error.collectAsState()
    val backendAvail = resolveBackendAvailability(selectedBackend, ghConn.isConnected)
    val colabConnected = session.phase == Phase.Connected

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Fetch & Inspect Videos", style = MaterialTheme.typography.headlineSmall)

        session.inputError?.let { err ->
            TonalCard(containerColor = MaterialTheme.colorScheme.errorContainer) {
                Text("Input Error", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onErrorContainer)
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                TextButton(onClick = { SessionRepository.clearInputError() }) { Text("Dismiss") }
            }
        }

        // Output settings are chosen BEFORE anything downloads and apply to every file.
        PlanEditor(plan, session, "1. Output settings (applied to every file)")
        PipelineOptions(plan)

        ghError?.let { err ->
            TonalCard(containerColor = MaterialTheme.colorScheme.errorContainer) {
                Text("GitHub Download Error", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onErrorContainer)
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                TextButton(onClick = { GitHubDownloadManager.clearError() }) { Text("Dismiss") }
            }
        }
        // Download Backend Selector
        TonalCard {
            Text("2. Download backend", style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = selectedBackend == DownloadBackend.Colab,
                    onClick = { GitHubDownloadManager.selectBackend(DownloadBackend.Colab) },
                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                    enabled = colabConnected,
                    label = { Text("Google Colab") },
                )
                SegmentedButton(
                    selected = selectedBackend == DownloadBackend.GitHubActions,
                    onClick = { GitHubDownloadManager.selectBackend(DownloadBackend.GitHubActions) },
                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                    enabled = ghConn.isConnected,
                    label = { Text("GitHub Actions") },
                )
            }
            Text(
                when {
                    selectedBackend == DownloadBackend.GitHubActions && ghConn.isConnected ->
                        "Downloading on GitHub (${ghConn.repoFullName}). ${if (colabConnected) "Completed files stream straight to Colab and start processing immediately." else "Colab is offline: files up to 450 MB stage as 1-day artifacts for later Colab handoff."}"
                    backendAvail.requiresExplicitSwitch -> backendAvail.message ?: "GitHub is disconnected."
                    else -> "Downloading and processing directly on Google Colab. ${if (!ghConn.isConnected) "Connect a GitHub PAT in Settings to unlock GitHub Actions downloads." else ""}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (backendAvail.requiresExplicitSwitch) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (backendAvail.requiresExplicitSwitch || !ghConn.isConnected) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (backendAvail.requiresExplicitSwitch && colabConnected) {
                        Button(onClick = { GitHubDownloadManager.selectBackend(DownloadBackend.Colab) }) {
                            Text("Continue with Google Colab")
                        }
                    }
                    OutlinedButton(onClick = onOpenSettings) {
                        Text(if (ghConn.isConnected) "GitHub Settings" else "Configure GitHub")
                    }
                }
            }
        }
        // Source mode selector
        TonalCard {
            Text("3. Add sources", style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = mode == InputSourceMode.Links,
                    onClick = { mode = InputSourceMode.Links },
                    shape = SegmentedButtonDefaults.itemShape(0, 3),
                    label = { Text("Links / Drive") },
                )
                SegmentedButton(
                    selected = mode == InputSourceMode.TorrentFile,
                    onClick = { mode = InputSourceMode.TorrentFile },
                    shape = SegmentedButtonDefaults.itemShape(1, 3),
                    label = { Text(".torrent") },
                )
                SegmentedButton(
                    selected = mode == InputSourceMode.Magnet,
                    onClick = { mode = InputSourceMode.Magnet },
                    shape = SegmentedButtonDefaults.itemShape(2, 3),
                    label = { Text("Magnet") },
                )
            }

            when (mode) {
                InputSourceMode.Links -> {
                    OutlinedTextField(
                        value = linksText,
                        onValueChange = { linksText = it },
                        label = { Text("HTTP(S) video / ZIP or public Google Drive links (one per line)") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("Connections per link: $connections", style = MaterialTheme.typography.bodySmall)
                    Slider(
                        value = connections.toFloat(),
                        onValueChange = { connections = it.toInt().coerceIn(1, 16) },
                        valueRange = 1f..16f,
                        steps = 14,
                    )
                    val parsedLines = linksText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    val hasMagnetLine = parsedLines.any { isMagnetUri(it) }
                    val onlySingleMagnet = parsedLines.size == 1 && isMagnetUri(parsedLines.first())
                    if (hasMagnetLine) {
                        Text(
                            if (onlySingleMagnet) {
                                "Magnet link detected — tapping below will inspect its metadata immediately so you can select which videos to download."
                            } else {
                                "Magnet links cannot be mixed with direct HTTP links here. Paste the magnet in the Magnet tab to list and select videos."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    val useGitHub = selectedBackend == DownloadBackend.GitHubActions && !hasMagnetLine
                    Button(
                        onClick = {
                            SessionRepository.prefs.downloadConnections = connections
                            if (onlySingleMagnet) {
                                val tmo = timeoutText.toDoubleOrNull()?.coerceIn(5.0, 300.0) ?: 60.0
                                requireTorrentAck {
                                    SessionRepository.submitMagnet(parsedLines.first(), tmo)
                                }
                            } else if (useGitHub) {
                                GitHubDownloadManager.submitRemoteJob(
                                    urls = parsedLines,
                                    plan = plan.snapshot(),
                                    connections = connections,
                                    onDispatched = onJobStarted,
                                )
                            } else {
                                SessionRepository.submitLinks(parsedLines, connections, plan.snapshot().takeIf { it.autoProcess })
                            }
                        },
                        enabled = !session.inputBusy && !ghBusy && parsedLines.isNotEmpty() &&
                            when {
                                onlySingleMagnet -> colabConnected
                                hasMagnetLine -> false
                                useGitHub -> ghConn.isConnected
                                else -> colabConnected
                            },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(MsIcons.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            when {
                                onlySingleMagnet -> "Load Magnet & List Videos"
                                useGitHub && colabConnected && plan.autoProcess -> "Download via Colab -> GitHub Actions"
                                useGitHub -> "Download Remotely via GitHub Actions"
                                plan.autoProcess -> "Download & Process Links"
                                else -> "Download & Inspect Links"
                            },
                        )
                    }
                }

                InputSourceMode.TorrentFile -> {
                    if (selectedBackend == DownloadBackend.GitHubActions) {
                        Text("Colab reads the .torrent file list. GitHub Actions downloads the selected videos and matched subtitles, then sends them to Colab for processing.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Text(
                        "Pick a .torrent file to inspect its file list first. Only videos & matched subtitles you select will download.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = timeoutText,
                        onValueChange = { timeoutText = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Metadata timeout (seconds)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            requireTorrentAck {
                                torrentFilePicker.launch(arrayOf("application/x-bittorrent", "*/*"))
                            }
                        },
                        enabled = !session.inputBusy && colabConnected,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(MsIcons.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Choose .torrent File")
                    }
                }

                InputSourceMode.Magnet -> {
                    if (selectedBackend == DownloadBackend.GitHubActions) {
                        Text("Colab reads the magnet metadata only. GitHub Actions downloads the selected videos and matched subtitles, then sends them to Colab for processing.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    OutlinedTextField(
                        value = magnetText,
                        onValueChange = { magnetText = it },
                        label = { Text("Paste magnet:? URI") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = timeoutText,
                        onValueChange = { timeoutText = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Metadata timeout (seconds)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            val tmo = timeoutText.toDoubleOrNull()?.coerceIn(5.0, 300.0) ?: 60.0
                            requireTorrentAck {
                                SessionRepository.submitMagnet(magnetText.trim(), tmo)
                            }
                        },
                        enabled = !session.inputBusy && colabConnected && isMagnetUri(magnetText),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(MsIcons.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Load Magnet Metadata")
                    }
                }
            }
        }

        // Dedicated DOWNLOAD ACTIVITY section
        if (session.torrents.isNotEmpty() || session.batches.any { it.active }) {
            Text("DOWNLOAD ACTIVITY", style = MaterialTheme.typography.titleMedium)
            session.torrents.forEach { tor ->
                TorrentActivityCard(tor = tor, session = session, backend = selectedBackend, githubBusy = ghBusy)
            }
            session.batches.filter { it.sourceType == "links" && (it.active || it.errors.isNotEmpty()) }.forEach { b ->
                BatchDownloadProgressCard(b)
            }
        }

        // Embedded Clean Download Logger (latest messages + Clear + Export)
        TonalCard {
            Box(modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 300.dp)) {
                ActivityLogPanel(session = session, title = "Download Activity Log", modifier = Modifier.fillMaxSize())
            }
            TextButton(onClick = onOpenLogs) { Text("Open Full Screen Activity Log") }
        }

        // Q4 Inspect & Select Section + Q5 Processing & AI Subtitles Config
        if (activeBatch != null && activeBatch.autoProcess) {
            TonalCard {
                Text("Processing automatically", style = MaterialTheme.typography.titleMedium)
                Text(
                    "${activeBatch.items.size} video(s) handed to processing so far. Progress for each file is on the Home tab.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onJobStarted) { Text("Open job progress") }
            }
        } else if (activeBatch != null && activeBatch.items.isNotEmpty()) {
            InspectAndSelectSection(batch = activeBatch)
            if (activeBatch.selection.selectedCount > 0) {
                ProcessConfigSection(
                    batch = activeBatch,
                    plan = plan,
                    session = session,
                    onJobStarted = onJobStarted,
                )
            }
        }
    }

    if (showPolicyDialog) {
        AlertDialog(
            onDismissRequest = { showPolicyDialog = false },
            title = { Text("Colab Torrent Policy Notice") },
            text = {
                Text(
                    "Google Colab FAQ restricts peer-to-peer/torrent traffic on Google-managed runtimes and using torrents can put your Colab account or session at risk. Only use torrents you have rights to access and proceed at your own discretion.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        SessionRepository.prefs.torrentRiskAccepted = true
                        showPolicyDialog = false
                        pendingTorrentAction?.invoke()
                        pendingTorrentAction = null
                    },
                ) { Text("I Understand & Accept") }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showPolicyDialog = false
                        pendingTorrentAction = null
                    },
                ) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun TorrentActivityCard(tor: TorrentItem, session: SessionState, backend: DownloadBackend, githubBusy: Boolean) {
    if (tor.status == "delegated_to_github") {
        TonalCard { Text("${tor.name}: sent to GitHub Actions. Track this job in Downloads.") }
        return
    }
    var chosenIndices by remember(tor.id, tor.files.size) {
        mutableStateOf(tor.files.filter { it.kind == "video" }.map { it.index }.toSet())
    }
    TonalCard(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Text("Torrent: ${tor.name}", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val statusLabel = when (tor.status) {
                "resolving_metadata" -> "Retrieving metadata…"
                "metadata_timeout" -> "Metadata timed out"
                "awaiting_selection" -> "Ready to select files"
                "downloading" -> "Downloading"
                "paused" -> "Paused"
                "completed" -> "Completed"
                "cancelled" -> "Cancelled"
                else -> tor.status
            }
            StatusPill(
                label = statusLabel,
                icon = MsIcons.Download,
                containerColor = if (tor.status == "completed") Ms.colors.successContainer else MaterialTheme.colorScheme.secondaryContainer,
                contentColor = if (tor.status == "completed") Ms.colors.onSuccessContainer else MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text("Peers: ${tor.progress.peers.coerceAtLeast(tor.metadata.connectedPeers)}", style = MaterialTheme.typography.bodySmall)
        }

        if (tor.status == "resolving_metadata") {
            Text(
                "Tracker: ${tor.metadata.trackerStatus} · Elapsed: ${tor.metadata.elapsedS.toInt()}s / ${tor.metadata.timeoutS.toInt()}s",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { SessionRepository.cancelTorrent(tor.id) }) { Text("Cancel") }
            }
        } else if (tor.status == "metadata_timeout") {
            Text(
                tor.metadata.error ?: "Timed out waiting for torrent metadata.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { SessionRepository.retryTorrentMetadata(tor.id) }) { Text("Retry Metadata") }
                OutlinedButton(onClick = { SessionRepository.cancelTorrent(tor.id) }) { Text("Cancel") }
            }
        } else if (tor.status == "awaiting_selection") {
            val videos = tor.files.filter { it.kind == "video" }
            val subsCount = tor.files.count { it.kind == "subtitle" }
            Text(
                "Found ${videos.size} video file(s) and $subsCount subtitle file(s). Select videos to download (matched subtitles are included automatically).",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { chosenIndices = videos.map { it.index }.toSet() }) { Text("Select All") }
                TextButton(onClick = { chosenIndices = emptySet() }) { Text("Deselect All") }
            }
            videos.forEach { f ->
                val checked = f.index in chosenIndices
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { c ->
                            chosenIndices = if (c) chosenIndices + f.index else chosenIndices - f.index
                        },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(f.filename, style = MaterialTheme.typography.bodyMedium)
                        val subInfo = if (f.matchedSubtitles.isNotEmpty()) " · +${f.matchedSubtitles.size} sub(s)" else ""
                        Text("${formatBytes(f.sizeBytes)}$subInfo", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            val selectedBytes = videos.filter { it.index in chosenIndices }.sumOf { it.sizeBytes }
            Text("Selected: ${chosenIndices.size} video(s) · ${formatBytes(selectedBytes)}", style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = {
                    val saved = SessionRepository.prefs.plan
                    when (backend) {
                        DownloadBackend.GitHubActions -> GitHubDownloadManager.submitTorrentSelection(tor.id, chosenIndices.toList(), saved)
                        DownloadBackend.Colab -> SessionRepository.selectTorrentFiles(tor.id, chosenIndices.toList(), saved.takeIf { it.autoProcess })
                    }
                },
                enabled = chosenIndices.isNotEmpty() && !session.inputBusy && !githubBusy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (backend == DownloadBackend.GitHubActions) "Download Selected Files via GitHub Actions" else "Download Selected Files via Colab")
            }
        } else {
            val p = tor.progress
            Text("Overall progress: ${p.pct.toInt()}%", style = MaterialTheme.typography.bodyMedium)
            LinearProgressIndicator(
                progress = { (p.pct / 100.0).toFloat().coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            val spd = NotificationModel.speedText(p.speedBps) ?: "0 KB/s"
            Text(
                "Speed: $spd · Downloaded: ${formatBytes(p.downloadedBytes)} / ${formatBytes(p.totalWantedBytes)}",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "Peers: ${p.peers} · Elapsed: ${p.elapsedHms} · ETA: ${p.etaHms}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (p.sharedPieceOverheadBytes > 0) {
                Text(
                    "Shared piece boundary data (excluded): ${formatBytes(p.sharedPieceOverheadBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            p.currentFile?.let { cf ->
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                Text("CURRENT FILE", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(cf.filename, style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(
                    progress = { (cf.pct / 100.0).toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "Progress: ${cf.pct.toInt()}% · ${formatBytes(cf.downloadedBytes)} / ${formatBytes(cf.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (tor.status == "downloading") {
                    OutlinedButton(onClick = { SessionRepository.pauseTorrent(tor.id) }) { Text("Pause") }
                } else if (tor.status == "paused") {
                    Button(onClick = { SessionRepository.resumeTorrent(tor.id) }) { Text("Resume") }
                }
                if (tor.status == "downloading" || tor.status == "paused") {
                    OutlinedButton(onClick = { SessionRepository.cancelTorrent(tor.id) }) { Text("Cancel") }
                }
                if (tor.status == "completed") {
                    Button(
                        onClick = { SessionRepository.importTorrentToBatch(tor.id) },
                        enabled = !session.inputBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Inspect Downloaded Videos with FFprobe") }
                }
            }
        }
        tor.error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun BatchDownloadProgressCard(batch: InputBatch) {
    val p = batch.progress
    TonalCard(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Text("Direct Links / Drive Batch", style = MaterialTheme.typography.titleMedium)
        Text(
            p.currentFile ?: "${p.doneLinks}/${p.totalLinks} link(s)",
            style = MaterialTheme.typography.bodyMedium,
        )
        if (p.pct != null) {
            LinearProgressIndicator(
                progress = { (p.pct!! / 100.0).toFloat().coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            val totStr = p.totalBytes?.let { " / ${formatBytes(it)}" } ?: ""
            val spd = NotificationModel.speedText(p.speedBps) ?: "0 KB/s"
            Text("${p.pct!!.toInt()}% · ${formatBytes(p.bytes)}$totStr · $spd", style = MaterialTheme.typography.bodySmall)
        } else {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            val spd = NotificationModel.speedText(p.speedBps) ?: "0 KB/s"
            Text("Downloaded ${formatBytes(p.bytes)} · $spd (total size unknown)", style = MaterialTheme.typography.bodySmall)
        }
        p.files.forEach { f ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "${f.filename} · " + when (f.state) {
                        "downloaded" -> "downloaded"
                        "failed" -> "failed"
                        "waiting" -> "waiting"
                        else -> "${f.pct.toInt()}% · ${NotificationModel.speedText(f.speedBps) ?: "starting"}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                )
                if (f.state == "downloading") {
                    LinearProgressIndicator(progress = { (f.pct / 100.0).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                }
                f.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
        }
        if (batch.active) {
            OutlinedButton(onClick = { SessionRepository.cancelBatch(batch.id) }) { Text("Cancel") }
        }
        batch.errors.forEach { err ->
            Text(err.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun InspectAndSelectSection(batch: InputBatch) {
    val items = batch.items
    val selectedIds = remember(items) { items.filter { it.selected }.map { it.id }.toSet() }
    var live by remember { mutableStateOf<Set<String>?>(null) }
    var anchor by remember { mutableStateOf<Int?>(null) }
    val spans = remember { mutableStateMapOf<Int, Pair<Float, Float>>() }
    val haptic = LocalHapticFeedback.current
    val shown = live ?: selectedIds

    fun commit(ids: Set<String>) {
        SessionRepository.selectBatchItems(batch.id, selectedIds = ids.toList())
    }

    TonalCard {
        Text("2. Inspect & Select Videos", style = MaterialTheme.typography.titleMedium)
        Text(
            "Selected: ${shown.size} / ${batch.selection.totalCount} · ${formatBytes(batch.selection.selectedBytes)} / ${formatBytes(batch.selection.totalBytes)}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            "Tap to toggle. Hold and drag to select or deselect many. Hold a second row to fill everything between.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { SessionRepository.selectBatchItems(batch.id, selectAll = true) }) { Text("Select All", maxLines = 1, softWrap = false) }
            OutlinedButton(onClick = { SessionRepository.selectBatchItems(batch.id, selectAll = false) }) { Text("Deselect All", maxLines = 1, softWrap = false) }
        }
        Column(
            modifier = Modifier.fillMaxWidth().pointerInput(items) {
                var gesture: com.motionsalt.core.RangeSelection? = null
                var to = 0
                fun indexAt(y: Float): Int? =
                    spans.entries.firstOrNull { y >= it.value.first && y <= it.value.first + it.value.second }?.key
                detectDragGesturesAfterLongPress(
                    onDragStart = { off ->
                        val idx = indexAt(off.y) ?: return@detectDragGesturesAfterLongPress
                        gesture = com.motionsalt.core.RangeSelection(items.map { it.id }, live ?: selectedIds, anchor, idx)
                        to = idx
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        live = gesture!!.result()
                    },
                    onDrag = { change, _ ->
                        val idx = indexAt(change.position.y)
                        if (idx != null && idx != to) {
                            to = idx
                            live = gesture?.moveTo(idx)
                        }
                    },
                    onDragEnd = {
                        live?.let(::commit)
                        anchor = to
                    },
                    onDragCancel = { live?.let(::commit); anchor = to },
                )
            },
        ) {
            items.forEachIndexed { index, item ->
                BatchItemRow(
                    item = item,
                    selected = item.id in shown,
                    modifier = Modifier.onGloballyPositioned { spans[index] = it.positionInParent().y to it.size.height.toFloat() },
                    onToggle = { checked ->
                        val base = live ?: selectedIds
                        val next = if (checked) base + item.id else base - item.id
                        anchor = index
                        live = next
                        commit(next)
                    },
                )
            }
        }
    }
    // Server state caught up: drop the local preview.
    LaunchedEffect(selectedIds) { live = null }
}

@Composable
private fun BatchItemRow(item: BatchItem, selected: Boolean, modifier: Modifier = Modifier, onToggle: (Boolean) -> Unit) {
    val pr = item.probe
    val audioDesc = pr.audioTracks.joinToString(", ") { t ->
        listOfNotNull(t.language ?: "und", t.codec, t.channels?.let { "${it}ch" }).joinToString("/")
    }.ifBlank { "none" }
    val subDesc = if (pr.subtitleTracks.isEmpty()) {
        "none"
    } else {
        "${pr.subtitleTracks.size} (${pr.subtitleTracks.joinToString(", ") { it.codec }.take(40)})"
    }
    Row(
        modifier = modifier.fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else androidx.compose.ui.graphics.Color.Transparent)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Checkbox(checked = selected, onCheckedChange = onToggle)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.filename, style = MaterialTheme.typography.titleSmall)
            Text(
                "${formatBytes(pr.sizeBytes)} · ${pr.resolution} · ${formatDuration(pr.durationS)} · ${pr.container} · ${pr.bitDepth}-bit${if (pr.isHdr) " HDR" else ""}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("Audio (${pr.audioTracks.size}): $audioDesc", style = MaterialTheme.typography.bodySmall)
            Text("Embedded subs: $subDesc", style = MaterialTheme.typography.bodySmall)
            if (item.externalSubtitles.isNotEmpty()) {
                Text(
                    "External subs: ${item.externalSubtitles.joinToString(", ") { it.filename }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Ms.colors.success,
                )
            }
        }
    }
}


@Stable
class PlanState(p: ProcessPlan) {
    var downscaleEnabled by mutableStateOf(p.downscaleEnabled)
    var targetHeight by mutableStateOf(p.targetHeight)
    var preset by mutableStateOf(p.preset)
    var crf by mutableStateOf(p.crf)
    var useNvenc by mutableStateOf(p.useNvenc)
    var outputFormat by mutableStateOf(p.outputFormat)
    var aiMode by mutableStateOf(p.aiMode)
    var aiModel by mutableStateOf(p.aiModel)
    var aiLanguage by mutableStateOf(p.aiLanguage)
    var aiOutputMode by mutableStateOf(p.aiOutputMode)
    var autoProcess by mutableStateOf(p.autoProcess)
    var parallelDownloads by mutableStateOf(p.parallelDownloads)

    fun snapshot() = ProcessPlan(
        downscaleEnabled, targetHeight, preset, crf, useNvenc, outputFormat,
        aiMode, aiModel, aiLanguage, aiOutputMode, autoProcess, parallelDownloads,
    ).normalized()
}

/** Loads the saved plan once and writes every change back, so settings survive leaving the screen or the app. */
@Composable
fun rememberPlanState(): PlanState {
    val state = remember { PlanState(SessionRepository.prefs.plan) }
    val current = state.snapshot()
    LaunchedEffect(current) { SessionRepository.prefs.plan = current }
    return state
}

@Composable
private fun PlanEditor(plan: PlanState, session: SessionState, title: String) {
    var downscaleEnabled by plan::downscaleEnabled
    var targetHeight by plan::targetHeight
    var preset by plan::preset
    var crf by plan::crf
    val nvencSupported = session.setup?.capabilities?.nvenc == true
    var useNvenc by plan::useNvenc
    var outputFormat by plan::outputFormat

    // AI Subtitle Generation (independent of downscaling; OFF by default)
    var aiMode by plan::aiMode
    var aiModel by plan::aiModel
    var aiLanguage by plan::aiLanguage
    var aiOutputMode by plan::aiOutputMode
    var showLangMenu by remember { mutableStateOf(false) }

    val targets = remember { listOf("144p", "240p", "360p", "480p", "540p", "720p", "1080p", "original") }
    val presets = remember { listOf("ultrafast", "fast", "medium", "slow") }

    TonalCard {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Downscale video", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Never upscales; streams at or below target copy video untouched.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = downscaleEnabled, onCheckedChange = { downscaleEnabled = it })
        }

        if (downscaleEnabled) {
            Text("Target resolution", style = MaterialTheme.typography.labelLarge)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                targets.forEach { t ->
                    FilterChip(
                        selected = targetHeight == t,
                        onClick = { targetHeight = t },
                        label = { Text(if (t == "original") "Original" else t) },
                    )
                }
            }

            Text("x264 speed preset", style = MaterialTheme.typography.labelLarge)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                presets.forEach { p ->
                    FilterChip(
                        selected = preset == p,
                        onClick = { preset = p },
                        label = { Text(p) },
                    )
                }
            }

            Text("Quality CRF: $crf (default 23 · lower = sharper)", style = MaterialTheme.typography.labelLarge)
            Slider(
                value = crf.toFloat(),
                onValueChange = { crf = it.toInt().coerceIn(16, 32) },
                valueRange = 16f..32f,
                steps = 15,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    val caps = session.setup?.capabilities
                    Text("GPU NVENC acceleration", style = MaterialTheme.typography.titleSmall)
                    Text(
                        when {
                            nvencSupported -> "GPU NVENC available (${caps?.gpuName ?: "CUDA"}${caps?.gpuMemFreeMb?.let { ", $it MB VRAM free" } ?: ""})"
                            caps?.gpu == true -> "GPU (${caps.gpuName ?: "detected"}) cannot use NVENC (${caps.nvencReason ?: "test encode failed"}); CPU libx264 will be used"
                            else -> "Unavailable on CPU runtime (CPU libx264 will be used)"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = useNvenc && nvencSupported,
                    onCheckedChange = { useNvenc = it },
                    enabled = nvencSupported,
                )
            }
        }

        Text("Output container", style = MaterialTheme.typography.labelLarge)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = outputFormat == "mkv",
                onClick = { outputFormat = "mkv" },
                label = { Text("MKV (Default)") },
            )
            FilterChip(
                selected = outputFormat == "mp4",
                onClick = {
                    outputFormat = "mp4"
                    if (aiOutputMode == "embed_mkv") aiOutputMode = "external_srt"
                },
                label = { Text("MP4 (External subs/fonts)") },
            )
        }
        if (outputFormat == "mp4") {
            Text(
                "ASS/PGS subtitles & MKV font attachments will be exported alongside MP4. Files with incompatible audio (e.g. DTS) automatically stay MKV.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // Dedicated AI Subtitle Generation card (OFF by default; Faster-Whisper)
    TonalCard {
        Text("AI Subtitle Generation", style = MaterialTheme.typography.titleMedium)
        Text(
            "Powered by Faster-Whisper (runs independently of downscaling; existing subtitles are never overwritten).",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text("Enable subtitle generation", style = MaterialTheme.typography.labelLarge)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AiSubtitleOptions.modes.forEach { (id, label) ->
                FilterChip(
                    selected = aiMode == id,
                    onClick = { aiMode = id },
                    label = { Text(label) },
                )
            }
        }

        if (aiMode != "off") {
            Text("Faster-Whisper model", style = MaterialTheme.typography.labelLarge)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AiSubtitleOptions.models.forEach { (id, label) ->
                    FilterChip(
                        selected = aiModel == id,
                        onClick = { aiModel = id },
                        label = { Text(if (id == "medium") "$label (Default)" else label) },
                    )
                }
            }

            Text("Spoken language", style = MaterialTheme.typography.labelLarge)
            val currentLangLabel = AiSubtitleOptions.languages.firstOrNull { it.first == aiLanguage }?.second ?: aiLanguage
            Box {
                OutlinedButton(onClick = { showLangMenu = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Language: $currentLangLabel")
                }
                DropdownMenu(expanded = showLangMenu, onDismissRequest = { showLangMenu = false }) {
                    AiSubtitleOptions.languages.forEach { (code, name) ->
                        DropdownMenuItem(
                            text = { Text(if (code == "auto") "$name (Default)" else name) },
                            onClick = {
                                aiLanguage = code
                                showLangMenu = false
                            },
                        )
                    }
                }
            }

            Text("Subtitle output method", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = aiOutputMode == "external_srt",
                    onClick = { aiOutputMode = "external_srt" },
                    label = { Text("External SRT (Default)") },
                )
                FilterChip(
                    selected = aiOutputMode == "embed_mkv",
                    onClick = { aiOutputMode = "embed_mkv" },
                    enabled = outputFormat == "mkv",
                    label = { Text("Embed into MKV") },
                )
            }
            if (outputFormat != "mkv") {
                Text(
                    "MKV embedding is disabled because MP4 container was selected; External SRT remains active.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (aiOutputMode == "embed_mkv") {
                Text(
                    "Generated SRT will be muxed into MKV without video re-encoding; existing default flags stay unchanged.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ProcessConfigSection(
    batch: InputBatch,
    plan: PlanState,
    session: SessionState,
    onJobStarted: () -> Unit,
) {
    val nvencSupported = session.setup?.capabilities?.nvenc == true
    val p = plan.snapshot()
    TonalCard {
        Text("4. Start processing", style = MaterialTheme.typography.titleMedium)
        Text(
            "Uses your saved plan: ${if (p.downscaleEnabled) p.targetHeight else "no downscale"} · ${p.outputFormat.uppercase()}" +
                (if (p.aiMode != "off") " · AI subtitles" else ""),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            onClick = { SessionRepository.startJob(p.toJobConfig(batch.id, nvencSupported), onStarted = onJobStarted) },
            enabled = !session.inputBusy && batch.selection.selectedCount > 0,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(MsIcons.Rocket, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Start Processing (${batch.selection.selectedCount} video(s))")
        }
    }
}

@Composable
private fun PipelineOptions(plan: PlanState) {
    TonalCard {
        Text("Download pipeline", style = MaterialTheme.typography.titleMedium)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Process while downloading", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Each video starts processing as soon as it has fully downloaded and passed its size check, while the next one keeps downloading.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = plan.autoProcess, onCheckedChange = { plan.autoProcess = it })
        }
        Text("Files downloaded at the same time: ${plan.parallelDownloads}", style = MaterialTheme.typography.labelLarge)
        Slider(
            value = plan.parallelDownloads.toFloat(),
            onValueChange = { plan.parallelDownloads = it.toInt().coerceIn(1, 4) },
            valueRange = 1f..4f,
            steps = 2,
        )
    }
}
