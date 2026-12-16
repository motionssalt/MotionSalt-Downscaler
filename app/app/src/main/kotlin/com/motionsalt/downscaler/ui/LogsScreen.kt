package com.motionsalt.downscaler.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.motionsalt.core.ActivityEntry
import com.motionsalt.core.ActivityLevel
import com.motionsalt.downscaler.Api
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.data.SessionState
import com.motionsalt.downscaler.ui.theme.Ms
import com.motionsalt.downscaler.ui.theme.MsMonoSmall
import kotlinx.coroutines.launch

@Composable
fun LogsScreen(session: SessionState) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ActivityLogPanel(
            session = session,
            title = "Download & Session Activity",
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
fun ActivityLogPanel(
    session: SessionState,
    title: String = "Download Logger",
    modifier: Modifier = Modifier,
) {
    val entries = session.activityEntries
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var followLatest by remember { mutableStateOf(true) }
    var exportTextCache by remember { mutableStateOf("") }

    val saveLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(exportTextCache.toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    LaunchedEffect(entries.size, entries.lastOrNull()?.rev, followLatest) {
        if (followLatest && entries.isNotEmpty()) {
            listState.scrollToItem(entries.lastIndex)
        }
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = { followLatest = !followLatest }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text(if (followLatest) "Auto-scroll on" else "Auto-scroll off", maxLines = 1, softWrap = false)
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            run {
                OutlinedButton(
                    onClick = {
                        val p = session.pairing ?: return@OutlinedButton
                        scope.launch {
                            runCatching { Api.call(p, "/activity/clear", "POST") }
                            SessionRepository.kick()
                        }
                    },
                    enabled = entries.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) { Text("Clear", maxLines = 1, softWrap = false) }
                OutlinedButton(
                    onClick = {
                        val p = session.pairing
                        scope.launch {
                            val txt = if (p != null) {
                                runCatching { Api.callRawText(p, "/activity/export") }
                                    .getOrElse { entries.joinToString("\n") { it.formattedLine() } }
                            } else {
                                entries.joinToString("\n") { it.formattedLine() }
                            }
                            exportTextCache = txt
                            saveLauncher.launch("motionsalt-activity.log")
                        }
                    },
                    enabled = entries.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) { Text("Export", maxLines = 1, softWrap = false) }
                OutlinedButton(
                    onClick = {
                        val txt = entries.joinToString("\n") { it.formattedLine() }
                        clipboard.setText(AnnotatedString(txt))
                    },
                    enabled = entries.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp),
                ) { Text("Copy", maxLines = 1, softWrap = false) }
            }
        }
        if (entries.isEmpty()) {
            Text(
                "No activity entries yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f, fill = true).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(entries, key = { it.id }) { e: ActivityEntry ->
                    val color = when (e.level) {
                        ActivityLevel.SUCCESS -> Ms.colors.success
                        ActivityLevel.WARNING -> Ms.colors.warning
                        ActivityLevel.ERROR -> MaterialTheme.colorScheme.error
                        ActivityLevel.PROGRESS -> MaterialTheme.colorScheme.primary
                        ActivityLevel.INFO -> MaterialTheme.colorScheme.onSurface
                    }
                    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text(e.formattedLine(), style = MsMonoSmall, color = color)
                        e.pct?.let { p ->
                            LinearProgressIndicator(
                                progress = { (p / 100.0).toFloat().coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
