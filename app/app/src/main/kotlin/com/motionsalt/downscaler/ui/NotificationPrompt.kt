package com.motionsalt.downscaler.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext

/** Asked once, after the first successful connection, with the reason before the system prompt. */
@Composable
fun NotificationPrompt() {
    if (Build.VERSION.SDK_INT < 33) return
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("notification_prompt", 0) }
    var show by remember {
        mutableStateOf(
            !prefs.getBoolean("asked", false) &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED,
        )
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun close() { prefs.edit().putBoolean("asked", true).apply(); show = false }
    if (show) AlertDialog(
        onDismissRequest = ::close,
        title = { Text("Stay informed in the background") },
        text = { Text("Notifications show progress and tell you when setup, a job or a download finishes or fails.") },
        confirmButton = { TextButton({ close(); request.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Continue") } },
        dismissButton = { TextButton(::close) { Text("Not now") } },
    )
}
