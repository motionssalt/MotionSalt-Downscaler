package com.motionsalt.downscaler.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.motionsalt.core.Job
import com.motionsalt.core.dl.DlNotifications
import com.motionsalt.downscaler.dl.Packaging

/** Packaging choices for one finished job. Supports full or selected-files ZIP plus explicit confirmation temp upload. */
@Composable
fun PackageButtons(
    job: Job,
    partMb: Int,
    selectedRelPaths: List<String>? = null,
    totalFileCount: Int = 0,
) {
    val context = LocalContext.current
    var confirmLink by remember { mutableStateOf(false) }
    var zipFirst by remember { mutableStateOf(false) }
    val isSubset = selectedRelPaths != null && selectedRelPaths.isNotEmpty() && selectedRelPaths.size < totalFileCount
    val zipPaths = if (isSubset) selectedRelPaths else null

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(
            onClick = {
                Packaging.start(
                    c = context,
                    jobId = job.id,
                    zip = true,
                    gofile = false,
                    partMb = partMb,
                    downloadZip = true,
                    selectedRelPaths = zipPaths,
                )
            },
            enabled = selectedRelPaths == null || selectedRelPaths.isNotEmpty(),
        ) {
            Text(if (isSubset) "Download Selected as ZIP (${selectedRelPaths!!.size})" else "Download as ZIP")
        }
        OutlinedButton(onClick = { confirmLink = true }) { Text("Create temp link") }
    }
    if (confirmLink) AlertDialog(
        onDismissRequest = { confirmLink = false },
        title = { Text("Upload to GoFile?") },
        text = {
            Column {
                Text("Anyone with the link can download these files. GoFile decides how long they stay.")
                Row { Checkbox(zipFirst, { zipFirst = it }); Text("Put everything in one ZIP first", Modifier.padding(top = 12.dp)) }
            }
        },
        confirmButton = {
            TextButton({
                confirmLink = false
                Packaging.start(context, job.id, zipFirst, true, partMb, downloadZip = false, selectedRelPaths = zipPaths)
            }) { Text("Upload") }
        },
        dismissButton = { TextButton({ confirmLink = false }) { Text("Cancel") } },
    )
}

@Composable
fun PackagingStatus(partMb: Int, onPartMb: (Int) -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val task by Packaging.task.collectAsState()
    val message by Packaging.message.collectAsState()
    var text by remember { mutableStateOf(partMb.toString()) }
    OutlinedTextField(
        text,
        { v -> text = v.filter(Char::isDigit).take(5); text.toIntOrNull()?.takeIf { it > 0 }?.let(onPartMb) },
        label = { Text("Split size for uploads (MB)") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
    message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    val t = task ?: return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(if (t.active) t.title else t.doneMessage().first, style = MaterialTheme.typography.titleMedium)
            Text(
                listOfNotNull(
                    "${t.fileCount} file(s)",
                    t.sourceBytes?.let { "source ${DlNotifications.bytes(it)}" },
                    "result ${DlNotifications.bytes(t.parts.sumOf { it.sizeBytes }.takeIf { it > 0 } ?: t.totalBytes)}",
                    DlNotifications.speed(t.speedBps ?: 0.0)?.takeIf { t.active },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
            )
            if (t.active) {
                val pct = t.asJob().pct
                if (pct != null) LinearProgressIndicator(progress = { (pct / 100).toFloat() }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton({ Packaging.cancel() }) { Text("Cancel") }
            }
            t.failedParts.forEach { Text("Failed: ${it.name} (${it.error ?: "upload error"})", color = MaterialTheme.colorScheme.error) }
            t.links.forEach { Text(it) }
            if (t.links.isNotEmpty()) TextButton({ clipboard.setText(AnnotatedString(t.links.joinToString("\n"))) }) { Text("Copy all links") }
            if (!t.active && t.state != "completed") TextButton({ Packaging.retry(context) }) { Text("Retry") }
        }
    }
}
