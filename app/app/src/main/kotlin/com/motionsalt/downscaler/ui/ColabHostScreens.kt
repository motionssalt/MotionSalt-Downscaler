@file:OptIn(ExperimentalMaterial3Api::class)
package com.motionsalt.downscaler.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.motionsalt.colabhost.ColabAccount
import com.motionsalt.colabhost.ScreenSecurity
import com.motionsalt.downscaler.colab.ColabHostManager
import com.motionsalt.downscaler.colab.ColabHostMode
import com.motionsalt.downscaler.colab.ColabHostState
import com.motionsalt.downscaler.ui.components.TonalCard

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun ColabHostWebViewHost(state: ColabHostState) {
    val ctx = LocalContext.current
    val activity = remember(ctx) { ctx.findActivity() }
    val wv = if (state.hasWebView) ColabHostManager.webView else null
    LaunchedEffect(activity, state.isBrowserVisible) {
        if (activity != null) ScreenSecurity.setSecure(activity, state.isBrowserVisible)
    }
    DisposableEffect(activity) {
        onDispose { if (activity != null) ScreenSecurity.clear(activity) }
    }
    if (wv != null) {
        key(wv) {
            AndroidView(
                factory = {
                    wv.apply {
                        (parent as? ViewGroup)?.removeView(this)
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }
                },
                onRelease = { view -> (view.parent as? ViewGroup)?.removeView(view) },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
fun ColabHostBrowserOverlay(state: ColabHostState) {
    // One permanent slot: the WebView is never detached or resized when the browser is minimized or maximised,
    // so the Colab page is not reloaded. Only the toolbar and the safe-area padding change.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(if (state.isBrowserVisible) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier),
    ) {
        if (state.isBrowserVisible) Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(onClick = {
                        if (state.mode == ColabHostMode.SignIn) ColabHostManager.cancelSignIn()
                        else ColabHostManager.minimizeBrowser()
                    }) {
                        Icon(
                            if (state.mode == ColabHostMode.SignIn) Icons.Rounded.Close else Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                    Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            if (state.mode == ColabHostMode.SignIn) "Google Sign-In" else "Colab Session",
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            state.activeAccount?.nickname ?: "Colab",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    IconButton(onClick = { ColabHostManager.reload() }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Reload")
                    }
                    if (state.mode == ColabHostMode.SignIn) {
                        TextButton(onClick = { ColabHostManager.finishSignIn() }) {
                            Text("Done")
                        }
                    } else {
                        TextButton(onClick = { ColabHostManager.minimizeBrowser() }) {
                            Text("Minimize")
                        }
                    }
                }
                if (state.isLoading && state.progress in 1..99) {
                    LinearProgressIndicator(progress = { (state.progress / 100f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            ColabHostWebViewHost(state)
        }
    }

    BackHandler(enabled = state.isBrowserVisible) {
        if (state.mode == ColabHostMode.SignIn) ColabHostManager.cancelSignIn()
        else ColabHostManager.minimizeBrowser()
    }

    if (state.pendingNavChoice != null) {
        AlertDialog(
            onDismissRequest = { ColabHostManager.dismissBlockedNotice() },
            icon = { Icon(Icons.Rounded.Warning, contentDescription = null) },
            title = { Text("Open external link?") },
            text = { Text("This embedded Colab view only allows Google Colab and Google sign-in. Open ${state.pendingNavChoice.host} in your system browser?") },
            confirmButton = {
                TextButton(onClick = { ColabHostManager.openPendingHostInBrowser() }) { Text("Open in browser") }
            },
            dismissButton = {
                TextButton(onClick = { ColabHostManager.dismissBlockedNotice() }) { Text("Stay here") }
            },
        )
    }
}

@Composable
fun ColabAccountsSheet(state: ColabHostState) {
    var addName by remember { mutableStateOf("") }
    var renameId by remember { mutableStateOf<String?>(null) }
    var renameValue by remember { mutableStateOf("") }

    ModalBottomSheet(onDismissRequest = { ColabHostManager.closeAccountsSheet() }) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Colab Google Accounts", style = MaterialTheme.typography.titleLarge)
            if (!state.multiProfileSupported) {
                Text(
                    "Multi-profile WebView is unavailable on this WebView version; accounts will share cookies.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (!state.privacyNoticeAccepted) {
                TonalCard(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Text("Each saved Google account uses an isolated WebView profile stored locally on your phone.", style = MaterialTheme.typography.bodyMedium)
                    Button(onClick = { ColabHostManager.acceptPrivacyNotice() }) { Text("Got it") }
                }
            }
            state.accounts.forEach { acc ->
                val selected = acc.id == state.selectedAccountId
                Surface(
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.medium,
                    onClick = { ColabHostManager.selectAccount(acc.id) },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(Icons.Rounded.Person, contentDescription = null)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(acc.nickname, style = MaterialTheme.typography.titleSmall)
                            Text(if (selected) "Selected" else "Tap to select", style = MaterialTheme.typography.bodySmall)
                        }
                        IconButton(onClick = { renameId = acc.id; renameValue = acc.nickname }) {
                            Icon(Icons.Rounded.Edit, contentDescription = "Rename")
                        }
                        IconButton(onClick = { ColabHostManager.removeAccount(acc.id) }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Remove")
                        }
                    }
                }
            }
            OutlinedTextField(
                value = addName,
                onValueChange = { addName = it },
                label = { Text("New account label") },
                placeholder = { Text("e.g. Main Google") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    val label = addName.trim().ifBlank { "Account ${state.accounts.size + 1}" }
                    addName = ""
                    ColabHostManager.startAddAccountSignIn(label)
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Sign in to Google account")
            }
            if (state.accounts.isNotEmpty()) {
                Button(
                    onClick = { ColabHostManager.openColabForSelected() },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Open MotionSalt Downscaler Colab")
                }
            }
        }
    }

    if (renameId != null) {
        AlertDialog(
            onDismissRequest = { renameId = null },
            title = { Text("Rename account") },
            text = {
                OutlinedTextField(value = renameValue, onValueChange = { renameValue = it }, singleLine = true)
            },
            confirmButton = {
                TextButton(onClick = {
                    renameId?.let { ColabHostManager.renameAccount(it, renameValue) }
                    renameId = null
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renameId = null }) { Text("Cancel") } },
        )
    }
}
