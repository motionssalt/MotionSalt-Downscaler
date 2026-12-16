@file:OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)

package com.motionsalt.downscaler.ui

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.motionsalt.core.ActionsDefaults
import com.motionsalt.core.ActionsFormat
import com.motionsalt.core.AiSubtitleModel
import com.motionsalt.core.AiSubtitleOutput
import com.motionsalt.core.AiSubtitleWhen
import com.motionsalt.core.AudioMode
import com.motionsalt.core.CompressionMode
import com.motionsalt.core.EncoderPreset
import com.motionsalt.core.OutputContainer
import com.motionsalt.core.StagedTorrentSource
import com.motionsalt.core.SubtitleKeepMode
import com.motionsalt.core.TorrentParser
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.data.ActionsUiState
import com.motionsalt.downscaler.data.DuplicateJobException
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.TonalCard
import com.motionsalt.downscaler.ui.theme.Ms

@Composable
fun NewJobScreen(
    state: ActionsUiState,
    onJobSubmitted: () -> Unit,
) {
    val ctx = LocalContext.current
    val config = state.jobConfig

    var title by rememberSaveable { mutableStateOf("") }
    var linksText by rememberSaveable { mutableStateOf("") }
    var manualSelectSpec by rememberSaveable { mutableStateOf("") }
    var customHeight by rememberSaveable { mutableStateOf("") }
    var torrents by remember { mutableStateOf<List<StagedTorrentSource>>(emptyList()) }
    var editingTorrentId by remember { mutableStateOf<String?>(null) }
    var fetchingTorrentUrl by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    var duplicateJobId by remember { mutableStateOf<String?>(null) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var showLangDialog by remember { mutableStateOf(false) }
    var consumedInspectId by remember { mutableStateOf<String?>(null) }

    // When a magnet inspect job completes, attach it automatically and open its file selector.
    val inspectJob = state.activeInspectJob
    LaunchedEffect(inspectJob?.jobId, inspectJob?.inspected?.files?.size, inspectJob?.isFailed) {
        if (inspectJob == null || inspectJob.jobId == consumedInspectId) return@LaunchedEffect
        val insp = inspectJob.inspected
        if (insp != null && insp.files.isNotEmpty() && !insp.torrentAsset.isNullOrBlank()) {
            consumedInspectId = inspectJob.jobId
            val defaults = insp.files.filter { it.isVideo }.mapTo(LinkedHashSet()) { it.index }
                .ifEmpty { insp.files.mapTo(LinkedHashSet()) { it.index } }
            val staged = StagedTorrentSource(
                displayName = insp.torrentName,
                releaseTag = "job-${inspectJob.jobId}",
                releaseAsset = insp.torrentAsset,
                files = insp.files,
                selectedIndices = defaults,
            )
            torrents = torrents + staged
            editingTorrentId = staged.id
            // Remove the first magnet line since it is now attached with cached metadata.
            val remaining = linksText.lineSequence().filter { it.isNotBlank() }.toMutableList()
            val mIdx = remaining.indexOfFirst { ActionsFormat.isMagnetUri(it) }
            if (mIdx >= 0) remaining.removeAt(mIdx)
            linksText = remaining.joinToString("\n")
            ActionsRepository.dismissInspect()
        } else if (inspectJob.isFailed) {
            consumedInspectId = inspectJob.jobId
            localError = "Could not fetch magnet metadata. You can still submit the magnet directly."
            ActionsRepository.dismissInspect()
        }
    }

    val torrentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        localError = null
        val added = mutableListOf<StagedTorrentSource>()
        for (uri in uris) {
            try {
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Could not read torrent file")
                if (bytes.size > ActionsDefaults.MAX_TORRENT_BYTES) error("Torrent exceeds 5 MiB limit")
                val parsed = TorrentParser.parse(bytes)
                val fileName = queryDisplayName(ctx, uri) ?: parsed.name
                val defaultSel = parsed.videoIndices.ifEmpty { parsed.allIndices }
                added += StagedTorrentSource(
                    displayName = fileName,
                    bytes = bytes,
                    files = parsed.files,
                    selectedIndices = defaultSel,
                )
            } catch (e: Exception) {
                localError = "Failed to read .torrent: ${e.message ?: "invalid file"}"
            }
        }
        if (added.isNotEmpty()) {
            torrents = torrents + added
            editingTorrentId = added.last().id
        }
    }

    val editingTorrent = torrents.firstOrNull { it.id == editingTorrentId }
    if (editingTorrent != null) {
        TorrentFileSelectorSheet(
            torrent = editingTorrent,
            onDismiss = { editingTorrentId = null },
            onSave = { newSel ->
                torrents = torrents.map { if (it.id == editingTorrent.id) it.copy(selectedIndices = newSel) else it }
                editingTorrentId = null
            },
        )
    }

    if (showLangDialog) {
        AlertDialog(
            onDismissRequest = { showLangDialog = false },
            title = { Text("Subtitle language") },
            text = {
                LazyColumn(modifier = Modifier.height(320.dp)) {
                    items(ActionsDefaults.SUBTITLE_LANGUAGES) { (code, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = config.aiLanguage == code,
                                onClick = {
                                    ActionsRepository.updateJobConfig(config.copy(aiLanguage = code))
                                    showLangDialog = false
                                },
                            )
                            Text(label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showLangDialog = false }) { Text("Close") }
            },
        )
    }

    fun doSubmit(allowDuplicate: Boolean) {
        localError = null
        val customH = customHeight.trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val v = raw.toIntOrNull()
            if (v == null || v !in 144..2160 || v % 2 != 0) {
                localError = "Custom height must be an even number between 144 and 2160."
                return
            }
            v
        }
        val effConfig = if (customH != null) config.copy(targetHeight = customH) else config
        val links = linksText.lineSequence().map(String::trim).filter(String::isNotBlank).toList()
        if (effConfig.downloadOnly) {
            if (torrents.isNotEmpty() || links.any { ActionsFormat.isMagnetUri(it) || ActionsFormat.isTorrentUrl(it) }) {
                localError = "Direct download-only mode supports HTTP(S) links only; torrents require GitHub Actions."
                return
            }
            ActionsRepository.submitDirectDownloadOnly(links) { res ->
                res.onSuccess {
                    title = ""
                    linksText = ""
                    manualSelectSpec = ""
                    torrents = emptyList()
                    onJobSubmitted()
                }.onFailure { err ->
                    localError = err.message ?: "Failed to queue direct download."
                }
            }
            return
        }
        ActionsRepository.submitJob(
            title = title,
            links = links,
            linkSelectFilesSpec = manualSelectSpec,
            torrents = torrents,
            config = effConfig,
            allowDuplicate = allowDuplicate,
        ) { res ->
            res.onSuccess {
                title = ""
                linksText = ""
                manualSelectSpec = ""
                torrents = emptyList()
                onJobSubmitted()
            }.onFailure { err ->
                if (err is DuplicateJobException) {
                    duplicateJobId = err.existingJobId
                } else {
                    localError = err.message ?: "Failed to submit job."
                }
            }
        }
    }

    if (duplicateJobId != null) {
        AlertDialog(
            onDismissRequest = { duplicateJobId = null },
            title = { Text("Similar job already running") },
            text = { Text("An active job with the exact same sources and settings is already queued or processing. Open it instead, or start a second run?") },
            confirmButton = {
                TextButton(onClick = {
                    val id = duplicateJobId!!
                    duplicateJobId = null
                    ActionsRepository.selectJob(id)
                    onJobSubmitted()
                }) { Text("Open existing") }
            },
            dismissButton = {
                TextButton(onClick = {
                    duplicateJobId = null
                    doSubmit(allowDuplicate = true)
                }) { Text("Start anyway") }
            },
        )
    }

    val linkLines = linksText.lineSequence().map(String::trim).filter(String::isNotBlank).toList()
    val hasMagnetOrTorrentLink = linkLines.any { ActionsFormat.isMagnetUri(it) || ActionsFormat.isTorrentUrl(it) }
    val firstMagnet = linkLines.firstOrNull { ActionsFormat.isMagnetUri(it) }
    val firstTorrentUrl = linkLines.firstOrNull { ActionsFormat.isTorrentUrl(it) }
    val canSubmit = !state.submitting && (linkLines.isNotEmpty() || torrents.isNotEmpty())

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("New job", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Sources stay in your private storage repo. The workflow only sees an opaque job ID.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // Sources card
        item {
            TonalCard {
                Text("Sources", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Job title (optional, kept private)") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = linksText,
                    onValueChange = { linksText = it },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 3,
                    maxLines = 6,
                    label = { Text("HTTP(S), Google Drive, .torrent URLs, or magnets (one per line)") },
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty().trim()
                        if (clip.isNotBlank()) {
                            linksText = if (linksText.isBlank()) clip else "$linksText\n$clip"
                        }
                    }) {
                        Icon(MsIcons.Paste, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Paste")
                    }
                    OutlinedButton(onClick = {
                        torrentPicker.launch(arrayOf("application/x-bittorrent", "application/octet-stream", "*/*"))
                    }) {
                        Icon(MsIcons.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pick .torrent")
                    }
                    if (firstTorrentUrl != null) {
                        OutlinedButton(
                            enabled = !fetchingTorrentUrl,
                            onClick = {
                                fetchingTorrentUrl = true
                                localError = null
                                ActionsRepository.fetchTorrentUrl(firstTorrentUrl) { res ->
                                    fetchingTorrentUrl = false
                                    res.onSuccess { (parsed, bytes) ->
                                        val staged = StagedTorrentSource(
                                            displayName = parsed.name,
                                            bytes = bytes,
                                            files = parsed.files,
                                            selectedIndices = parsed.videoIndices.ifEmpty { parsed.allIndices },
                                        )
                                        torrents = torrents + staged
                                        editingTorrentId = staged.id
                                        linksText = linkLines.filterNot { it == firstTorrentUrl }.joinToString("\n")
                                    }.onFailure {
                                        localError = "Could not load .torrent URL: ${it.message}"
                                    }
                                }
                            },
                        ) {
                            Text(if (fetchingTorrentUrl) "Loading…" else "Select torrent files")
                        }
                    }
                    if (firstMagnet != null) {
                        OutlinedButton(
                            enabled = !state.submitting && inspectJob == null,
                            onClick = {
                                localError = null
                                ActionsRepository.inspectMagnet(firstMagnet) { res ->
                                    res.onFailure { localError = it.message ?: "Inspect failed." }
                                }
                            },
                        ) {
                            Text(if (inspectJob != null) "Inspecting magnet…" else "Inspect magnet files")
                        }
                    }
                }

                if (inspectJob != null && inspectJob.isActive) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "Fetching magnet file list on GitHub Actions (${inspectJob.statusLabel})…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }

                if (hasMagnetOrTorrentLink) {
                    OutlinedTextField(
                        value = manualSelectSpec,
                        onValueChange = { manualSelectSpec = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("Optional torrent file indices (e.g. 1,3-5)") },
                        supportingText = { Text("Leave blank to download all video files, or tap Inspect to pick by name.") },
                    )
                }

                if (torrents.isNotEmpty()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    torrents.forEach { t ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(t.displayName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${t.selectedCount} of ${t.files.size} files selected · ${ActionsFormat.formatBytes(t.selectedBytes)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(onClick = { editingTorrentId = t.id }) { Text("Select") }
                            IconButton(onClick = { torrents = torrents.filterNot { it.id == t.id } }) {
                                Icon(MsIcons.Close, contentDescription = "Remove torrent")
                            }
                        }
                    }
                }
            }
        }

        val estimatedSourceBytes = torrents.sumOf { it.selectedBytes }
        val warnThresholdBytes = state.storageWarnGb.toLong() * 1_073_741_824L
        if (!config.downloadOnly && (estimatedSourceBytes >= warnThresholdBytes || linkLines.size >= 15)) {
            item {
                Surface(
                    color = Ms.colors.warningContainer,
                    contentColor = Ms.colors.onWarningContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(MsIcons.Warning, contentDescription = null, modifier = Modifier.size(20.dp))
                            Text(
                                buildString {
                                    if (estimatedSourceBytes >= warnThresholdBytes) {
                                        append("Selected sources total ${ActionsFormat.formatBytes(estimatedSourceBytes)} (above your ${state.storageWarnGb} GB warning threshold). ")
                                    } else {
                                        append("${linkLines.size} links queued. ")
                                    }
                                    append("GitHub Releases limit each asset to <2 GiB (larger outputs split automatically) and standard runners have ~14 GB SSD per file. Very large archives risk hitting GitHub storage limits.")
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                customHeight = ""
                                ActionsRepository.updateJobConfig(
                                    config.copy(mode = CompressionMode.Compact, targetHeight = 480, downloadOnly = false),
                                )
                            }) {
                                Text("Use Compact (480p)")
                            }
                            if (!hasMagnetOrTorrentLink && torrents.isEmpty()) {
                                OutlinedButton(onClick = {
                                    ActionsRepository.updateJobConfig(config.copy(downloadOnly = true))
                                }) {
                                    Text("Switch to Download-only")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Compression card
        item {
            TonalCard {
                Text("Compression (HEVC)", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Uses CPU libx265 by default (automatically uses GPU NVENC only if a real GPU is available on the runner).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CompressionMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = config.mode == mode,
                            onClick = { ActionsRepository.updateJobConfig(config.copy(mode = mode)) },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(mode.label, style = MaterialTheme.typography.bodyMedium)
                            Text(mode.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (config.mode == CompressionMode.Lossless) {
                    Surface(
                        color = Ms.colors.warningContainer,
                        contentColor = Ms.colors.onWarningContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(MsIcons.Warning, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text(
                                "True lossless preserves exact pixels after any resize and often produces files larger than the original (and may exceed GitHub's 2 GiB per-file asset limit).",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text("Target resolution (never upscales)", style = MaterialTheme.typography.titleSmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    ActionsDefaults.TARGET_HEIGHTS.forEach { h ->
                        val label = h?.let { "${it}p" } ?: "Original"
                        FilterChip(
                            selected = customHeight.isBlank() && config.targetHeight == h,
                            onClick = {
                                customHeight = ""
                                ActionsRepository.updateJobConfig(config.copy(targetHeight = h))
                            },
                            label = { Text(label) },
                        )
                    }
                }
                OutlinedTextField(
                    value = customHeight,
                    onValueChange = { customHeight = it.filter(Char::isDigit).take(4) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Custom height in px (optional, even 144–2160)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
        }

        // AI Subtitles & Packaging card
        item {
            TonalCard {
                Text("AI Subtitles (Faster-Whisper)", style = MaterialTheme.typography.titleMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AiSubtitleOutput.entries.forEach { out ->
                        val enabled = !(out == AiSubtitleOutput.Embed && config.container == OutputContainer.Mp4)
                        FilterChip(
                            selected = config.aiSubtitles == out,
                            enabled = enabled,
                            onClick = { ActionsRepository.updateJobConfig(config.copy(aiSubtitles = out)) },
                            label = { Text(out.label) },
                        )
                    }
                }
                if (config.aiSubtitles != AiSubtitleOutput.Off) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AiSubtitleWhen.entries.forEach { w ->
                            FilterChip(
                                selected = config.aiWhen == w,
                                onClick = { ActionsRepository.updateJobConfig(config.copy(aiWhen = w)) },
                                label = { Text(w.label) },
                            )
                        }
                    }
                    Text("Model (larger models are slower on CPU)", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AiSubtitleModel.entries.forEach { m ->
                            FilterChip(
                                selected = config.aiModel == m,
                                onClick = { ActionsRepository.updateJobConfig(config.copy(aiModel = m)) },
                                label = { Text(m.label) },
                            )
                        }
                    }
                    val langLabel = ActionsDefaults.SUBTITLE_LANGUAGES.firstOrNull { it.first == config.aiLanguage }?.second ?: config.aiLanguage
                    OutlinedButton(onClick = { showLangDialog = true }) {
                        Icon(MsIcons.Subtitles, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Language: $langLabel")
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Also package as ZIP", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Individual files are still uploaded immediately as they finish. ZIP must be under 2 GiB total.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = config.packageZip,
                        onCheckedChange = { ActionsRepository.updateJobConfig(config.copy(packageZip = it)) },
                    )
                }

                TextButton(onClick = { showAdvanced = !showAdvanced }) {
                    Icon(if (showAdvanced) MsIcons.ExpandLess else MsIcons.ExpandMore, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Audio, container, mode & speed preset")
                }
                if (showAdvanced) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Download-only (no GitHub storage)", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Downloads HTTP(S) links straight to this phone and skips GitHub Actions & Releases.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = config.downloadOnly,
                            onCheckedChange = { ActionsRepository.updateJobConfig(config.copy(downloadOnly = it)) },
                        )
                    }
                    Text("Container", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutputContainer.entries.forEach { c ->
                            FilterChip(
                                selected = config.container == c,
                                onClick = { ActionsRepository.updateJobConfig(config.copy(container = c)) },
                                label = { Text(c.label) },
                            )
                        }
                    }
                    Text("Audio tracks", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AudioMode.entries.forEach { a ->
                            FilterChip(
                                selected = config.audioMode == a,
                                onClick = { ActionsRepository.updateJobConfig(config.copy(audioMode = a)) },
                                label = { Text(a.label) },
                            )
                        }
                    }
                    Text("Existing subtitles", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SubtitleKeepMode.entries.forEach { s ->
                            FilterChip(
                                selected = config.subtitleKeep == s,
                                onClick = { ActionsRepository.updateJobConfig(config.copy(subtitleKeep = s)) },
                                label = { Text(s.label) },
                            )
                        }
                    }
                    Text("Encoder speed preset", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EncoderPreset.entries.forEach { p ->
                            FilterChip(
                                selected = config.preset == p,
                                onClick = { ActionsRepository.updateJobConfig(config.copy(preset = p)) },
                                label = { Text(p.label) },
                            )
                        }
                    }
                }
            }
        }

        if (!localError.isNullOrBlank()) {
            item {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(localError!!, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
                }
            }
        }

        item {
            Button(
                onClick = { doSubmit(allowDuplicate = false) },
                enabled = canSubmit,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.submitting) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Staging & dispatching…")
                } else {
                    Text(if (config.downloadOnly) "Queue direct download" else "Start processing")
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun TorrentFileSelectorSheet(
    torrent: StagedTorrentSource,
    onDismiss: () -> Unit,
    onSave: (Set<Int>) -> Unit,
) {
    var selected by remember(torrent.id) { mutableStateOf(torrent.selectedIndices) }
    val selectedBytes = remember(selected) {
        torrent.files.filter { it.index in selected }.sumOf { it.sizeBytes }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(torrent.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${selected.size} of ${torrent.files.size} selected · ${ActionsFormat.formatBytes(selectedBytes)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = false,
                    onClick = { selected = torrent.files.filter { it.isVideo }.mapTo(LinkedHashSet()) { it.index } },
                    label = { Text("Videos only") },
                )
                FilterChip(
                    selected = selected.size == torrent.files.size,
                    onClick = { selected = torrent.files.mapTo(LinkedHashSet()) { it.index } },
                    label = { Text("All") },
                )
                FilterChip(
                    selected = selected.isEmpty(),
                    onClick = { selected = emptySet() },
                    label = { Text("None") },
                )
            }
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp),
            ) {
                items(torrent.files, key = { it.index }) { f ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = f.index in selected,
                            onCheckedChange = { checked ->
                                selected = if (checked) selected + f.index else selected - f.index
                            },
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(f.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                buildString {
                                    append("#${f.index} · ${ActionsFormat.formatBytes(f.sizeBytes)}")
                                    if (f.path != f.name) append(" · ${f.path.substringBeforeLast('/')}")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onDismiss, modifier = Modifier.weight(1f)) { Text("Cancel") }
                Button(
                    enabled = selected.isNotEmpty(),
                    onClick = { onSave(selected) },
                    modifier = Modifier.weight(1f),
                ) { Text("Done (${selected.size})") }
            }
        }
    }
}

private fun queryDisplayName(ctx: Context, uri: Uri): String? {
    return runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
}
