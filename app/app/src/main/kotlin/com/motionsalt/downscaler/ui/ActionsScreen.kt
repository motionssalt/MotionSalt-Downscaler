package com.motionsalt.downscaler.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.motionsalt.core.GitHubApiException
import com.motionsalt.core.GitHubClient
import com.motionsalt.downscaler.data.SecureCredentialStore
import com.motionsalt.downscaler.dl.Destinations
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val Owner = "motionssalt"
private const val Processor = "MotionSalt-Downscaler"
private const val Storage = "motionsalt-download-runner"
private val opaqueId = Regex("[a-f0-9]{32}")
private val safeAsset = Regex("(?:file[0-9]+-[0-9]+\\.(?:mkv|srt)|outputs\\.zip)")

@Composable
fun ActionsScreen() {
    val context = LocalContext.current
    val credentials = remember { SecureCredentialStore(context) }
    val history = remember { context.getSharedPreferences("actions_job_history", 0) }
    val api = remember { GitHubClient() }
    val scope = rememberCoroutineScope()
    var connected by remember { mutableStateOf(credentials.hasPat()) }
    var editing by remember { mutableStateOf(!connected) }
    var patInput by remember { mutableStateOf("") }
    var showPat by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf("") }
    var height by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("visually_lossless") }
    var subs by remember { mutableStateOf<String?>(null) }
    var zip by remember { mutableStateOf(false) }
    var jobs by remember { mutableStateOf(history.getStringSet("ids", emptySet()).orEmpty().filter(opaqueId::matches).toSet()) }
    var selected by remember { mutableStateOf(history.getString("selected", null)?.takeIf { it in jobs }) }
    var run by remember { mutableStateOf<JSONObject?>(null) }
    var release by remember { mutableStateOf<JSONObject?>(null) }
    var offline by remember { mutableStateOf(false) }

    fun select(id: String) {
        run = null
        release = null
        selected = id
        history.edit().putString("selected", id).apply()
    }
    fun entries(array: JSONArray?) = (0 until (array?.length() ?: 0)).mapNotNull { array?.optJSONObject(it) }
    fun perform(block: suspend () -> String) {
        if (busy) return
        busy = true
        notice = ""
        scope.launch {
            try { notice = block() }
            catch (e: CancellationException) { throw e }
            catch (e: GitHubApiException) { notice = e.httpCode?.let { "GitHub request failed (HTTP $it)." } ?: "GitHub request failed. Check connectivity and token access." }
            catch (_: Exception) { notice = "Operation failed. No credential or source details were recorded." }
            finally { busy = false }
        }
    }
    fun token() = credentials.loadPat() ?: error("Not connected")

    LaunchedEffect(selected, connected, editing) {
        val id = selected ?: return@LaunchedEffect
        if (!connected || editing) return@LaunchedEffect
        while (true) {
            try {
                val (latestRun, latestRelease) = withContext(Dispatchers.IO) {
                    val pat = token()
                    val runId = history.getLong("run:$id", 0).takeIf { it > 0 }
                        ?: api.findProcessingRun(pat, Owner, Processor, id)?.also { history.edit().putLong("run:$id", it).apply() }
                    runId?.let { api.getProcessingRun(pat, Owner, Processor, it) } to api.readProcessingRelease(pat, Owner, Storage, id)
                }
                run = latestRun
                release = latestRelease
                offline = false
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { offline = true }
            delay(if (offline || run?.optString("status") == "completed") 30_000 else 12_000)
        }
    }

    Scaffold { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("MotionSalt · GitHub Actions", style = MaterialTheme.typography.headlineSmall)
            if (editing) {
                Text("Enter the PAT for the processing and private storage repositories. It is encrypted on this device and never sent as a workflow input.")
                OutlinedTextField(patInput, { patInput = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Personal access token") },
                    visualTransformation = if (showPat) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    trailingIcon = { TextButton(onClick = { showPat = !showPat }) { Text(if (showPat) "Hide" else "Show") } })
                Button(enabled = !busy && patInput.isNotBlank(), onClick = {
                    val candidate = patInput.trim()
                    perform {
                        val login = withContext(Dispatchers.IO) {
                            val user = api.verifyProcessingConnection(candidate, Owner, Processor, Storage)
                            credentials.savePat(candidate)
                            user
                        }
                        patInput = ""; showPat = false; connected = true; editing = false
                        "Connected as $login. Workflow access checked; production runner readiness is checked when a job starts."
                    }
                }) { Text("Verify and connect") }
                if (connected) TextButton(enabled = !busy, onClick = { patInput = ""; showPat = false; editing = false }) { Text("Keep current token") }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(enabled = !busy, onClick = { editing = true }) { Text("Replace token") }
                    TextButton(enabled = !busy, onClick = { credentials.clearPat(); run = null; release = null; connected = false; editing = true; notice = "Disconnected locally" }) { Text("Disconnect") }
                }
                Text("New job", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(sources, { sources = it }, Modifier.fillMaxWidth(), label = { Text("HTTP, Drive or magnet links, one per line") })
                OutlinedTextField(height, { height = it }, Modifier.fillMaxWidth(), label = { Text("Target height (optional)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                Column {
                    listOf("visually_lossless" to "Visually lossless (default)", "balanced" to "Balanced", "lossless" to "True lossless").forEach { (value, label) ->
                        Row { RadioButton(selected = mode == value, onClick = { mode = value }); Text(label, Modifier.padding(top = 12.dp)) }
                    }
                }
                if (mode == "lossless") Text("Lossless preserves the encoded pixels, after any resize, and may make the file larger.")
                Row { Checkbox(checked = zip, onCheckedChange = { zip = it }); Text("Also create a ZIP", Modifier.padding(top = 12.dp)) }
                listOf(null to "No generated subtitles", "srt" to "Generate SRT", "embed" to "Embed generated subtitles").forEach { (value, label) ->
                    Row { RadioButton(selected = subs == value, onClick = { subs = value }); Text(label, Modifier.padding(top = 12.dp)) }
                }
                Button(enabled = !busy && sources.isNotBlank(), onClick = submit@{
                    val links = sources.lineSequence().map(String::trim).filter(String::isNotBlank).distinct().toList()
                    val h = height.trim().toIntOrNull()
                    if (links.size !in 1..32 || links.any { raw ->
                            val uri = Uri.parse(raw)
                            raw.length > 16384 || raw.any { it.code < 32 } || when (uri.scheme) {
                                "http", "https" -> uri.host.isNullOrBlank()
                                "magnet" -> !raw.startsWith("magnet:?xt=")
                                else -> true
                            }
                        } || (height.isNotBlank() && (h == null || h !in 144..2160 || h % 2 != 0))) {
                        notice = "Use 1–32 valid links and an even height between 144 and 2160, or leave height blank."
                        return@submit
                    }
                    val id = UUID.randomUUID().toString().replace("-", "")
                    val manifest = JSONObject().put("sources", JSONArray(links)).put("mode", mode)
                    h?.let { manifest.put("height", it) }
                    subs?.let { manifest.put("subtitles", it) }
                    if (zip) manifest.put("package", "zip")
                    perform {
                        withContext(Dispatchers.IO) { api.stageProcessingJob(token(), Owner, Storage, id, manifest) }
                        jobs = jobs + id
                        history.edit().putStringSet("ids", jobs).apply()
                        select(id)
                        sources = ""
                        val runId = withContext(Dispatchers.IO) { api.dispatchProcessingJob(token(), Owner, Processor, id) }
                        runId?.let { history.edit().putLong("run:$id", it).apply() }
                        "Private job staged and workflow dispatched."
                    }
                }) { Text("Start processing") }
                HorizontalDivider()
                Text("Job history", style = MaterialTheme.typography.titleMedium)
                jobs.sorted().forEach { id -> TextButton(enabled = !busy && selected != id, onClick = { select(id) }) { Text(id) } }
                selected?.let { id ->
                    Text("Job $id")
                    Text(if (offline) "Status temporarily unavailable; reconnecting" else listOfNotNull(run?.optString("status"), run?.optString("conclusion")?.takeIf { it.isNotBlank() && it != "null" }).joinToString(" · ").ifBlank { "Awaiting workflow status" })
                    val runId = run?.optLong("id")?.takeIf { it > 0 }
                    if (runId != null && run?.optString("status") != "completed") {
                        OutlinedButton(enabled = !busy, onClick = { perform {
                            if (withContext(Dispatchers.IO) { api.cancelWorkflowRun(token(), Owner, Processor, runId) }) "Cancellation requested." else "GitHub did not accept the cancellation."
                        } }) { Text("Cancel run") }
                    }
                    if (runId != null && run?.optString("status") == "completed" && run?.optString("conclusion") != "success") {
                        OutlinedButton(enabled = !busy, onClick = { perform {
                            withContext(Dispatchers.IO) { api.retryProcessingRun(token(), Owner, Processor, runId) }
                            "Retry requested. Unfinished files may be processed again."
                        } }) { Text("Retry run") }
                    }
                    val events = runCatching { JSONArray(release?.optString("body") ?: "[]") }.getOrNull()
                    entries(events).groupBy { it.optString("file") }.values.forEach { group ->
                        val event = group.last()
                        Text(buildString {
                            append(event.optString("file")); append(": "); append(event.optString("stage"))
                            listOf("percent" to "%", "speed_bps" to " B/s", "speed_multiplier" to "× speed", "eta_seconds" to " s ETA", "original_bytes" to " B input", "final_bytes" to " B output", "reduction_pct" to "% saved").forEach { (key, unit) ->
                                if (event.has(key) && !event.isNull(key)) append(" · ${event.get(key)}$unit")
                            }
                        })
                    }
                    val assets = entries(release?.optJSONArray("assets")).filter { it.optString("state") == "uploaded" && safeAsset.matches(it.optString("name")) }
                    fun save(items: List<JSONObject>) = perform {
                        var single: Uri? = null
                        withContext(Dispatchers.IO) {
                            val pat = token()
                            items.forEach { asset ->
                                val dest = Destinations.create(context, "processing/$id/${asset.getString("name")}")
                                try {
                                    val out = if (dest.scheme == "file") java.io.File(dest.path!!).outputStream() else context.contentResolver.openOutputStream(dest) ?: error("Cannot open output")
                                    out.use { api.downloadProcessingAsset(pat, Owner, Storage, asset.getLong("id"), asset.getLong("size"), asset.optString("digest"), it) }
                                    single = dest
                                } catch (e: Exception) { Destinations.delete(context, dest); throw e }
                            }
                        }
                        if (items.size == 1) single?.let { dest ->
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Destinations.shareable(context, dest), "application/octet-stream").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                        }
                        "Saved ${items.size} file(s) in processing/$id."
                    }
                    assets.forEach { asset -> OutlinedButton(enabled = !busy, onClick = { save(listOf(asset)) }) { Text("Save ${asset.optString("name")}") } }
                    if (assets.size > 1) OutlinedButton(enabled = !busy, onClick = { save(assets) }) { Text("Save all available files") }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (notice.isNotBlank()) Text(notice)
        }
    }
}
