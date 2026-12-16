package com.motionsalt.downscaler.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.motionsalt.core.AppInfo
import com.motionsalt.downscaler.BuildConfig
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.ui.components.TonalCard
import com.motionsalt.downscaler.ui.theme.NavStyle
import com.motionsalt.downscaler.ui.theme.ThemeChoice

@Composable
fun SettingsScreen(
    themeChoice: ThemeChoice,
    onThemeChange: (ThemeChoice) -> Unit,
    navStyle: NavStyle,
    onNavStyleChange: (NavStyle) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall)

        TonalCard {
            Text("Appearance", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeChoice.entries.forEach { ch ->
                    FilterChip(
                        selected = themeChoice == ch,
                        onClick = { onThemeChange(ch) },
                        label = { Text(ch.label) },
                    )
                }
            }
            Text("Navigation bar", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NavStyle.entries.forEach { st ->
                    FilterChip(
                        selected = navStyle == st,
                        onClick = { onNavStyleChange(st) },
                        label = { Text(st.label) },
                    )
                }
            }
        }

        TonalCard {
            Text("Session", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { SessionRepository.leaveSessionRunning() }) {
                    Text("Detach App")
                }
                Button(
                    onClick = { SessionRepository.requestStopConfirmation() },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) {
                    Text("Stop Colab")
                }
            }
        }

        TonalCard {
            Text("About", style = MaterialTheme.typography.titleMedium)
            Text(AppInfo.NAME, style = MaterialTheme.typography.bodyLarge)
            Text("Version: ${AppInfo.versionLine(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)}", style = MaterialTheme.typography.bodyMedium)
            Text(
                "Note: Google Colab's FAQ disallows peer-to-peer/torrent traffic and public file hosting on managed runtimes. Torrent features require explicit acknowledgment and are disabled by default.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
