@file:OptIn(ExperimentalMaterial3Api::class)

package com.motionsalt.downscaler.ui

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
import com.motionsalt.core.BatchItem
import com.motionsalt.core.InputBatch
import com.motionsalt.core.NotificationModel
import com.motionsalt.core.TorrentItem
import com.motionsalt.core.formatBytes
import com.motionsalt.core.formatDuration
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

        // Source mode selector
        TonalCard {
            Text("1. Source Input", style = MaterialTheme.typography.titleMedium)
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
                    Button(
                        onClick = {
                            val urls = linksText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                            SessionRepository.prefs.downloadConnections = connections
                            SessionRepository.submitLinks(urls, connections)
                        },
                        enabled = !session.inputBusy && linksText.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(MsIcons.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Download & Inspect Links")
                    }
                }

                InputSourceMode.TorrentFile -> {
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
                        enabled = !session.inputBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(MsIcons.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Choose .torrent File")
                    }
                }

                InputSourceMode.Magnet -> {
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
                        enabled = !session.inputBusy && magnetText.trim().startsWith("magnet:?", ignoreCase = true),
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
                TorrentActivityCard(tor = tor, session = session)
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

        // Q4 Inspect & Select Section
        if (activeBatch != null && activeBatch.items.isNotEmpty()) {
            InspectAndSelectSection(batch = activeBatch)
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
private fun TorrentActivityCard(tor: TorrentItem, session: SessionState) {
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
                onClick = { SessionRepository.selectTorrentFiles(tor.id, chosenIndices.toList()) },
                enabled = chosenIndices.isNotEmpty() && !session.inputBusy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Download Selected Files")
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
    val selectedIds = remember(batch.items) { batch.items.filter { it.selected }.map { it.id }.toSet() }
    TonalCard {
        Text("2. Inspect & Select Videos", style = MaterialTheme.typography.titleMedium)
        Text(
            "Selected: ${batch.selection.selectedCount} / ${batch.selection.totalCount} · ${formatBytes(batch.selection.selectedBytes)} / ${formatBytes(batch.selection.totalBytes)}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { SessionRepository.selectBatchItems(batch.id, selectAll = true) }) { Text("Select All") }
            OutlinedButton(onClick = { SessionRepository.selectBatchItems(batch.id, selectAll = false) }) { Text("Deselect All") }
        }
        batch.items.forEach { item ->
            BatchItemRow(
                item = item,
                onToggle = { checked ->
                    val next = if (checked) selectedIds + item.id else selectedIds - item.id
                    SessionRepository.selectBatchItems(batch.id, selectedIds = next.toList())
                },
            )
        }
    }
}

@Composable
private fun BatchItemRow(item: BatchItem, onToggle: (Boolean) -> Unit) {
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
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Checkbox(checked = item.selected, onCheckedChange = onToggle)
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
