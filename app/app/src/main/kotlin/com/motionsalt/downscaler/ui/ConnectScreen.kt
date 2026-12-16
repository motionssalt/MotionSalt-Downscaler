package com.motionsalt.downscaler.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.data.ActionsUiState
import com.motionsalt.downscaler.ui.components.MsIcons
import com.motionsalt.downscaler.ui.components.TonalCard

@Composable
fun ConnectScreen(state: ActionsUiState) {
    val ctx = LocalContext.current
    var pat by rememberSaveable { mutableStateOf("") }
    var showPat by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var processorOwner by rememberSaveable { mutableStateOf(ActionsRepository.prefs.processorOwner) }
    var processorRepo by rememberSaveable { mutableStateOf(ActionsRepository.prefs.processorRepo) }
    var storageOwner by rememberSaveable { mutableStateOf(ActionsRepository.prefs.storageOwner) }
    var storageRepo by rememberSaveable { mutableStateOf(ActionsRepository.prefs.storageRepo) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Spacer(Modifier.height(12.dp))
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.size(60.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Icon(MsIcons.Brand, contentDescription = null, modifier = Modifier.size(34.dp))
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("MotionSalt Downscaler", style = MaterialTheme.typography.headlineMedium)
            Text(
                "Connect your GitHub Personal Access Token to process videos with GitHub Actions and store outputs privately.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        TonalCard {
            Text("GitHub Personal Access Token", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = pat,
                onValueChange = { pat = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("PAT (github_pat_… or ghp_…)") },
                singleLine = true,
                enabled = !state.connecting,
                visualTransformation = if (showPat) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                leadingIcon = { Icon(MsIcons.Key, contentDescription = null) },
                trailingIcon = {
                    IconButton(onClick = { showPat = !showPat }) {
                        Icon(
                            if (showPat) MsIcons.VisibilityOff else MsIcons.Visibility,
                            contentDescription = if (showPat) "Hide token" else "Show token",
                        )
                    }
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !state.connecting,
                    onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty().trim()
                        if (clip.isNotBlank()) pat = clip
                    },
                ) {
                    Icon(MsIcons.Paste, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Paste")
                }
                if (pat.isNotEmpty()) {
                    TextButton(enabled = !state.connecting, onClick = { pat = "" }) {
                        Text("Clear")
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(enabled = !state.connecting, onClick = { showAdvanced = !showAdvanced }) {
                    Text("Repos")
                    Icon(if (showAdvanced) MsIcons.ExpandLess else MsIcons.ExpandMore, contentDescription = null)
                }
            }

            if (showAdvanced) {
                Text(
                    "Leave owner blank to use your authenticated GitHub username.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = processorOwner,
                    onValueChange = { processorOwner = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Processor owner (default: your login)") },
                    singleLine = true,
                    enabled = !state.connecting,
                )
                OutlinedTextField(
                    value = processorRepo,
                    onValueChange = { processorRepo = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Processor repo") },
                    singleLine = true,
                    enabled = !state.connecting,
                )
                OutlinedTextField(
                    value = storageOwner,
                    onValueChange = { storageOwner = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Private storage owner (default: your login)") },
                    singleLine = true,
                    enabled = !state.connecting,
                )
                OutlinedTextField(
                    value = storageRepo,
                    onValueChange = { storageRepo = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Private storage repo") },
                    singleLine = true,
                    enabled = !state.connecting,
                )
            }

            if (!state.connectionError.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        state.connectionError,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            Button(
                onClick = {
                    ActionsRepository.connect(
                        pat = pat,
                        processorOwner = processorOwner,
                        processorRepo = processorRepo,
                        storageOwner = storageOwner,
                        storageRepo = storageRepo,
                    )
                },
                enabled = !state.connecting && pat.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (state.connecting) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Verifying…")
                } else {
                    Text("Verify & Connect")
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("How it works", style = MaterialTheme.typography.titleSmall)
            Text(
                "• Your PAT is encrypted with AES-256-GCM in Android Keystore and never leaves the phone except to call api.github.com.\n" +
                    "• Job links, .torrent files, progress timelines, and processed videos stay in your private storage repository.\n" +
                    "• The public workflow receives only an opaque job ID — never filenames or links.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
