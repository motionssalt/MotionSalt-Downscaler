package com.motionsalt.downscaler.dl

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.motionsalt.core.OutputFileEntry
import com.motionsalt.core.PackTask
import com.motionsalt.core.dl.DlChannels
import com.motionsalt.downscaler.Api
import com.motionsalt.downscaler.ApiFailure
import com.motionsalt.downscaler.MainActivity
import com.motionsalt.downscaler.R
import com.motionsalt.downscaler.data.SessionRepository
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/** Starts and follows the backend packaging task, surviving app restarts through the saved task id. */
object Packaging {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _task = MutableStateFlow<PackTask?>(null)
    val task: StateFlow<PackTask?> = _task
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message
    private var watching = false

    private fun prefs(c: Context) = c.getSharedPreferences("packaging", 0)

    fun start(c: Context, jobId: String, zip: Boolean, gofile: Boolean, partMb: Int, downloadZip: Boolean, selectedRelPaths: List<String>? = null) {
        val pair = SessionRepository.state.value.pairing ?: return
        _message.value = null
        scope.launch {
            try {
                val body = JSONObject().put("job_id", jobId).put("zip", zip).put("gofile", gofile).put("part_size_mb", partMb).apply {
                    if (selectedRelPaths != null) put("selected_rel_paths", org.json.JSONArray(selectedRelPaths))
                }
                val t = PackTask.parse(Api.call(pair, "/package", "POST", body))
                prefs(c).edit().putString("id", t.id).putBoolean("download", downloadZip).apply()
                publish(t)
                watch(c)
            } catch (e: ApiFailure) {
                _message.value = if (e.offline) "No connection to Colab. Try again." else e.message
            }
        }
    }

    fun watch(c: Context) {
        val app = c.applicationContext
        val id = prefs(app).getString("id", null) ?: return
        if (watching) return
        watching = true
        scope.launch {
            try {
                while (true) {
                    val pair = SessionRepository.state.value.pairing
                    if (pair != null) {
                        try {
                            val t = PackTask.parse(Api.call(pair, "/package/$id"))
                            publish(t)
                            if (!t.active) { finished(app, t); break }
                        } catch (e: ApiFailure) {
                            if (e.http == 404) {
                                _message.value = "The Colab runtime was restarted, so that package no longer exists."
                                publish(null)
                                prefs(app).edit().remove("id").apply()
                                break
                            }
                        }
                    }
                    delay(1000)
                }
            } finally {
                watching = false
            }
        }
    }

    fun cancel() = post("cancel")
    fun retry(c: Context) = post("retry") { watch(c) }

    private fun post(verb: String, after: () -> Unit = {}) {
        val pair = SessionRepository.state.value.pairing ?: return
        val id = _task.value?.id ?: return
        scope.launch {
            try { publish(PackTask.parse(Api.call(pair, "/package/$id/$verb", "POST"))); after() }
            catch (e: ApiFailure) { _message.value = e.message }
        }
    }

    private fun publish(t: PackTask?) {
        _task.value = t
        SessionRepository.setPackaging(t?.takeIf { it.active })
    }

    private suspend fun finished(c: Context, t: PackTask) {
        val (title, text) = t.doneMessage()
        val open = PendingIntent.getActivity(
            c, 705,
            Intent(c, MainActivity::class.java).putExtra(DownloadService.EXTRA_SHOW_DOWNLOADS, true)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        DownloadService.ensureChannels(c)
        c.getSystemService(NotificationManager::class.java).notify(
            "pack", 705,
            Notification.Builder(c, DlChannels.RESULTS).setSmallIcon(R.drawable.ic_stat_brand)
                .setContentTitle(title).setContentText(text).setAutoCancel(true).setContentIntent(open).build(),
        )
        if (t.state == "completed" && prefs(c).getBoolean("download", false)) {
            prefs(c).edit().putBoolean("download", false).apply()
            runCatching { enqueueFiles(c, t.jobId, packaged = true) }.onFailure { _message.value = "Could not fetch the ZIP. Try Download ZIP again." }
        }
    }

    /** Queues a job's outputs (or its ZIP) on the phone downloader. Returns the number of files. */
    suspend fun enqueueFiles(c: Context, jobId: String, packaged: Boolean = false): Int {
        val pair = SessionRepository.state.value.pairing ?: error("not connected")
        val files = Api.call(pair, "/files/$jobId" + if (packaged) "?package=true" else "").getJSONArray("files")
        val batch = UUID.randomUUID().toString().take(8)
        Downloads.enqueue(c, (0 until files.length()).map { i ->
            val f = files.getJSONObject(i)
            Downloads.newRecord(
                batch, f.getString("filename"), f.getString("rel_path"), jobId, null,
                f.getLong("size_bytes"), f.optString("sha256").takeIf { it.length == 64 },
            )
        })
        return files.length()
    }

    /** Queues ONLY the explicitly selected output files individually into the device download queue. */
    fun enqueueSelectedFiles(c: Context, jobId: String, selected: List<OutputFileEntry>): Int {
        if (selected.isEmpty()) return 0
        val batch = UUID.randomUUID().toString().take(8)
        Downloads.enqueue(c, selected.map { f ->
            Downloads.newRecord(
                batch,
                f.filename,
                f.relPath,
                jobId,
                null,
                f.sizeBytes,
                f.sha256,
            )
        })
        return selected.size
    }
}
