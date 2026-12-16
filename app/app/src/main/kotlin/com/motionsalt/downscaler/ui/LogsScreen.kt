package com.motionsalt.downscaler.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.motionsalt.core.ActivityLevel
import com.motionsalt.downscaler.Api
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.data.SessionState
import com.motionsalt.downscaler.ui.theme.Ms
import com.motionsalt.downscaler.ui.theme.MsMonoSmall
import kotlinx.coroutines.launch

@Composable
fun LogsScreen(session: SessionState) {
    val entries = session.activityEntries
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Download & Job Activity", style = MaterialTheme.typography.headlineSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = {
                    val p = session.pairing ?: return@OutlinedButton
                    scope.launch {
                        runCatching { Api.call(p, "/activity/clear", "POST") }
                        SessionRepository.kick()
                    }
                }) { Text("Clear Logs") }
                OutlinedButton(onClick = {
                    val text = entries.joinToString("\n") { it.formattedLine() }
                    clipboard.setText(AnnotatedString(text))
                }) { Text("Copy") }
            }
        }

        if (entries.isEmpty()) {
            Text("No activity entries yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(entries, key = { it.id }) { e ->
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
