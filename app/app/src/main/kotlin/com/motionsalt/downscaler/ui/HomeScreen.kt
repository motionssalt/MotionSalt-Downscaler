package com.motionsalt.downscaler.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.motionsalt.core.Job
import com.motionsalt.core.LinkState
import com.motionsalt.core.NotificationModel
import com.motionsalt.core.Recovery
import com.motionsalt.core.RuntimeReadiness
import com.motionsalt.core.RuntimeState
import com.motionsalt.core.formatBytes
import com.motionsalt.core.formatDuration
import com.motionsalt.downscaler.colab.ColabHostManager
import com.motionsalt.downscaler.colab.ColabHostState
import com.motionsalt.downscaler.data.GitHubDownloadManager
import com.motionsalt.downscaler.data.Phase
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.data.SessionState
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.StatusPill
import com.motionsalt.downscaler.ui.components.TonalCard
import com.motionsalt.downscaler.ui.theme.Ms

@Composable
fun HomeScreen(
    session: SessionState,
    colab: ColabHostState,
    onOpenSetup: () -> Unit,
    onOpenNewJob: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenDownloads: () -> Unit = {},
) {
    val health = session.health
    val setup = session.setup
    val connected = session.phase == Phase.Connected && session.reachable
    val runtimeView = RuntimeReadiness.evaluate(connected, setup)
    val jobs = session.jobs.orEmpty()
    val remoteJobs by GitHubDownloadManager.remoteJobs.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("MotionSalt Downscaler", style = MaterialTheme.typography.headlineSmall)
        PermissionsCard()

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val (linkLabel, linkBg, linkFg) = when (session.linkState) {
                LinkState.Live -> Triple("Tunnel live", Ms.colors.successContainer, Ms.colors.onSuccessContainer)
                LinkState.Slow -> Triple("Slow link", Ms.colors.warningContainer, Ms.colors.onWarningContainer)
                LinkState.NoSignal -> Triple("Reconnecting", MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
            }
            StatusPill(linkLabel, MsIcons.Wifi, linkBg, linkFg)

            val gpuName = health?.gpu?.name ?: setup?.capabilities?.gpuName
            val gpuLabel = when {
                gpuName == null -> "CPU mode"
                setup?.state == "done" && !setup.capabilities.nvenc -> "$gpuName · CPU encode"
                else -> gpuName
            }
            StatusPill(gpuLabel, MsIcons.Bolt, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        }

        TonalCard(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Text("Toolchain Setup · ${runtimeView.title}", style = MaterialTheme.typography.titleMedium)
            Text(
                if (runtimeView.state == RuntimeState.Installing) {
                    "${runtimeView.detail} (${setup?.percent ?: health?.setupPercent ?: 0}%)"
                } else {
                    runtimeView.detail
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (val recovery = runtimeView.recovery) {
                    null -> if (runtimeView.state == RuntimeState.Ready) {
                        Button(onClick = onOpenNewJob) { Text("New Downscale Job") }
                    } else {
                        Button(onClick = onOpenSetup) { Text("View Setup") }
                    }
                    Recovery.Reconnect -> Button(
                        onClick = { SessionRepository.tryReconnect() },
                        enabled = !session.reconnecting,
                    ) {
                        Text(if (session.reconnecting) "Reconnecting..." else recovery.label)
                    }
                    else -> Button(
                        onClick = {
                            SessionRepository.startSetup(
                                retry = setup?.state == "done" || setup?.state == "failed",
                                step = setup?.failed?.id,
                            )
                            onOpenSetup()
                        },
                    ) {
                        Text(recovery.label)
                    }
                }
                OutlinedButton(onClick = onOpenSetup) { Text("Details") }
            }
        }

        val activeRemote = remoteJobs.firstOrNull { it.active } ?: remoteJobs.firstOrNull()
        if (activeRemote != null) {
            TonalCard {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("GitHub Remote Job · ${activeRemote.workflowState.label}", style = MaterialTheme.typography.titleSmall)
                    Text("${activeRemote.overallPct.toInt()}%", style = MaterialTheme.typography.labelLarge)
                }
                Text(activeRemote.currentOperation, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LinearProgressIndicator(
                    progress = { (activeRemote.overallPct / 100.0).toFloat().coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = onOpenDownloads) { Text("Open Unified Downloads") }
            }
        }
        if (jobs.isNotEmpty()) {
            Text("Processing Jobs", style = MaterialTheme.typography.titleMedium)
            jobs.forEach { job ->
                JobMonitorCard(job = job)
            }
        }

        if (colab.isSessionActive) {
            TonalCard {
                Text("Embedded Colab Active", style = MaterialTheme.typography.titleMedium)
                Text("Account: ${colab.activeAccount?.nickname ?: "Active"} · Running in background", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { ColabHostManager.showBrowser() }) { Text("Show Colab") }
                    OutlinedButton(onClick = { SessionRepository.requestStopConfirmation() }) { Text("Stop Session") }
                }
            }
        }

        session.latestLine?.let { line ->
            TonalCard {
                Text("Latest Activity", style = MaterialTheme.typography.titleSmall)
                Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = onOpenLogs) { Text("Open Activity & Logs") }
            }
        }
    }
}

@Composable
private fun JobMonitorCard(job: Job) {
    val container = when (job.state) {
        "failed" -> MaterialTheme.colorScheme.errorContainer
        "completed" -> MaterialTheme.colorScheme.surfaceContainerHigh
        else -> MaterialTheme.colorScheme.surfaceContainer
    }
    TonalCard(containerColor = container) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(job.title, style = MaterialTheme.typography.titleMedium)
                Text(
                    "Status: ${job.state.uppercase()} · Done ${job.doneCount} · Remaining ${job.remainingCount} · Failed ${job.failedCount}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (job.active) {
            val rawPct: Double? = job.pct
            val pct = (rawPct ?: 0.0).toFloat()
            Text(job.stageTitle ?: job.currentFile ?: "Processing...", style = MaterialTheme.typography.bodyMedium)
            if (rawPct == null || rawPct <= 0.0) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(
                progress = { (pct / 100f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
            val spd = NotificationModel.speedText(job.speedBps)
            val eta = job.etaS?.let { formatDuration(it) } ?: "--"
            val el = job.elapsedS?.let { formatDuration(it) } ?: "0:00"
            Text(
                buildString {
                    append("${pct.toInt()}%")
                    if (spd != null) append(" · $spd")
                    append(" · Elapsed: $el · ETA: $eta")
                },
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = { SessionRepository.cancelJob(job.id) }) {
                Icon(MsIcons.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Cancel Job")
            }
        } else {
            if (job.sourceTotalBytes > 0L && job.outputTotalBytes > 0L) {
                Text(
                    "Total size: ${formatBytes(job.sourceTotalBytes)} -> ${formatBytes(job.outputTotalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }

        job.error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        if (job.results.isNotEmpty()) {
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            job.results.forEach { res ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (res.status == "ok") {
                        val v = res.verification
                        Text(
                            "${res.outputFilename ?: res.sourceFilename} (${v?.outputResolution ?: ""})",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (v != null) {
                            Text(
                                "${formatBytes(v.sourceSizeBytes)} -> ${formatBytes(v.outputSizeBytes)} · " +
                                    "Audio ${if (v.audioPreserved) "OK" else "DIFF"} · " +
                                    "Subs ${if (v.subtitlesPreserved) "OK" else "DIFF"} · " +
                                    "Chapters ${if (v.chaptersPreserved) "OK" else "DIFF"} · " +
                                    "Fonts ${if (v.attachmentsPreserved) "OK" else "DIFF"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = Ms.colors.success,
                            )
                            if (v.differences.isNotEmpty()) {
                                Text(
                                    "FFprobe check: ${v.differences.joinToString("; ")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        res.containerFallbackReason?.let { fb ->
                            Text(fb, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                        }
                        res.aiSubtitle?.let { ai ->
                            if (!ai.skipped && ai.filename != null) {
                                Text(
                                    "AI Subtitles: ${ai.languageName ?: ai.language ?: ""} (${ai.cues} cues · ${ai.model ?: ""}) -> ${ai.filename}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    } else {
                        Text(
                            "FAILED: ${res.sourceFilename} — ${res.error ?: "Unknown error"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}
