package com.motionsalt.downscaler.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.motionsalt.core.Recovery
import com.motionsalt.core.RuntimeReadiness
import com.motionsalt.downscaler.data.Phase
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.data.SessionState
import com.motionsalt.downscaler.ui.components.StepRow
import com.motionsalt.downscaler.ui.components.TonalCard

@Composable
fun SetupScreen(
    session: SessionState,
    onBack: (() -> Unit)? = null,
) {
    val setup = session.setup
    val connected = session.phase == Phase.Connected && session.reachable

    LaunchedEffect(connected, setup?.state, setup?.dependencyState) {
        if (connected) SessionRepository.loadDiagnostics()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (onBack != null) {
            TextButton(onClick = onBack) { Text("Back to Home") }
        }
        Text("Environment Setup", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Verifies GPU/NVENC, FFmpeg/FFprobe, libtorrent, and Faster-Whisper in your Colab runtime.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        TonalCard {
            val stateLabel = setup?.state ?: "idle"
            val pct = setup?.percent ?: 0
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Status: ${stateLabel.replaceFirstChar { it.uppercase() }}", style = MaterialTheme.typography.titleMedium)
                Text("$pct%", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            }
            val running = stateLabel == "running" || stateLabel == "starting" || stateLabel == "checking"
            if (running && pct <= 0) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { (pct / 100f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())

            setup?.steps?.forEach { st ->
                StepRow(title = st.title, state = st.state, message = st.errorMessage ?: st.message, percent = st.percent)
            }

            val view = RuntimeReadiness.evaluate(connected, setup)
            Text(view.title, style = MaterialTheme.typography.titleSmall)
            Text(view.detail, style = MaterialTheme.typography.bodySmall)
            if (view.recovery == Recovery.Reconnect && session.reconnectFailed) {
                Text(
                    "Reconnect failed. Verify the Colab cell is still running or pair again.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            view.recovery?.let { recovery ->
                Button(
                    onClick = {
                        if (recovery == Recovery.Reconnect) SessionRepository.tryReconnect()
                        else SessionRepository.startSetup(
                            retry = setup?.state == "done" || setup?.state == "failed",
                            step = setup?.failed?.id,
                        )
                    },
                    enabled = !(recovery == Recovery.Reconnect && session.reconnecting),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (recovery == Recovery.Reconnect && session.reconnecting) "Reconnecting..." else recovery.label)
                }
            }
        }

        TonalCard {
            Text("Runtime Diagnostics", style = MaterialTheme.typography.titleMedium)
            val rows = session.runtimeDiagnostics?.map { (label, value) ->
                if (label == "Connection" && !connected) label to "Disconnected" else label to value
            } ?: if (!connected) listOf("Connection" to "Disconnected") else emptyList()
            rows.forEach { (label, value) ->
                Text("$label: $value", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedButton(
                onClick = { if (connected) SessionRepository.loadDiagnostics() else SessionRepository.tryReconnect() },
                enabled = connected || !session.reconnecting,
            ) {
                Text(
                    when {
                        !connected && session.reconnecting -> "Reconnecting..."
                        !connected -> "Reconnect"
                        session.runtimeDiagnostics == null -> "Check runtime"
                        else -> "Refresh"
                    },
                )
            }
        }

        setup?.capabilities?.let { caps ->
            if (caps.ffmpegVersion != null) {
                TonalCard {
                    Text("Detected Toolchain", style = MaterialTheme.typography.titleMedium)
                    Text("FFmpeg: ${caps.ffmpegVersion}", style = MaterialTheme.typography.bodySmall)
                    val gpuDesc = if (caps.gpu) {
                        val vram = if (caps.gpuMemTotalMb != null) ", ${caps.gpuMemFreeMb ?: "?"} of ${caps.gpuMemTotalMb} MB VRAM free" else ""
                        val enc = if (caps.nvenc) "NVENC encode verified" else "encoding on CPU: ${caps.nvencReason ?: "NVENC unavailable"}"
                        "${caps.gpuName ?: "Yes"}$vram ($enc)"
                    } else {
                        "CPU mode (no GPU allocated)"
                    }
                    Text("GPU / NVENC: $gpuDesc", style = MaterialTheme.typography.bodySmall)
                    Text("CUDA (Whisper): ${if (caps.cuda) "available" else "CPU fallback"}", style = MaterialTheme.typography.bodySmall)
                    Text("libtorrent: ${caps.libtorrentVersion ?: "Pending"}", style = MaterialTheme.typography.bodySmall)
                    Text("Faster-Whisper: ${caps.fasterWhisperVersion ?: "Pending"}", style = MaterialTheme.typography.bodySmall)
                    caps.gpuHint?.let { hint ->
                        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
