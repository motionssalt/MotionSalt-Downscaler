package com.motionsalt.downscaler.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.motionsalt.core.dl.DlNotifications
import com.motionsalt.core.dl.DlState
import com.motionsalt.downscaler.Api
import com.motionsalt.downscaler.data.SessionRepository
import com.motionsalt.downscaler.data.SessionState
import com.motionsalt.downscaler.dl.Destinations
import com.motionsalt.downscaler.dl.DownloadService
import com.motionsalt.downscaler.dl.Downloads
import java.util.UUID
import kotlinx.coroutines.launch

@Composable
fun DownloadsScreen(session: SessionState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    remember { Downloads.store(context) }
    val records by Downloads.items.collectAsState()
    val live by Downloads.live.collectAsState()
    var folder by remember { mutableStateOf(Destinations.tree(context)) }
    var error by remember { mutableStateOf<String?>(null) }
    var askNotifications by remember { mutableStateOf(false) }
    var notificationsOn by remember { mutableStateOf(context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) { Destinations.remember(context, uri); folder = Destinations.tree(context) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { notificationsOn = it }

    fun fetch(jobId: String) {
        val pair = session.pairing ?: return
        error = null
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) askNotifications = true
        scope.launch {
            runCatching {
                val files = Api.call(pair, "/files/$jobId").getJSONArray("files")
                val batch = UUID.randomUUID().toString().take(8)
                Downloads.enqueue(context, (0 until files.length()).map { i ->
                    val f = files.getJSONObject(i)
                    Downloads.newRecord(
                        batch, f.getString("filename"), f.getString("rel_path"), jobId, null,
                        f.getLong("size_bytes"), f.optString("sha256").takeIf { it.length == 64 },
                    )
                })
                if (files.length() == 0) error = "This job has no output files."
            }.onFailure { error = "Could not list the files. Check the Colab connection and try again." }
        }
    }

    if (askNotifications) AlertDialog(
        onDismissRequest = { askNotifications = false },
        title = { Text("Show download progress?") },
        text = { Text("Notifications show progress with Pause and Cancel while the app is in the background.") },
        confirmButton = { TextButton({ askNotifications = false; permission.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Continue") } },
        dismissButton = { TextButton({ askNotifications = false }) { Text("Not now") } },
    )

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("Downloads", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 16.dp))
            Text(if (folder != null) "Saving to your chosen folder" else "Saving to app storage until you choose a folder")
            if (Destinations.hasLostTree(context)) Text("Permission for the save folder was lost. Choose it again.", color = MaterialTheme.colorScheme.error)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ pickFolder.launch(null) }) { Text("Choose folder") }
                TextButton({ context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }) { Text("Battery settings") }
            }
            Text("If downloads stop with the screen off, set battery use for this app to unrestricted.", style = MaterialTheme.typography.bodySmall)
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
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        items(session.jobs.orEmpty().filter { !it.active }, key = { "job-" + it.id }) { job ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(job.title, Modifier.weight(1f))
                Button({ fetch(job.id) }) { Text("Download results") }
            }
        }
        items(records.reversed(), key = { it.id }) { r ->
            val s = live?.takeIf { it.id == r.id }
            val done = s?.doneBytes ?: r.doneBytes
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(r.name)
                    val facts = listOfNotNull(
                        r.state.name.lowercase().replace('_', ' '),
                        r.size?.let { "${DlNotifications.bytes(done)} of ${DlNotifications.bytes(it)}" },
                        DlNotifications.speed(s?.speedBps ?: 0.0),
                        DlNotifications.eta(s?.etaS)?.let { "ETA $it" },
                    )
                    Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    r.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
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
