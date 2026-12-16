package com.motionsalt.downscaler.dl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import com.motionsalt.core.dl.*
import com.motionsalt.downscaler.MainActivity
import com.motionsalt.downscaler.R
import com.motionsalt.downscaler.SessionService
import com.motionsalt.downscaler.data.SessionRepository
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Queue state shared with the UI. The persisted [DlStore] is the source of truth. */
object Downloads {
    private var storeRef: DlStore? = null
    private val _items = MutableStateFlow<List<DlRecord>>(emptyList())
    val items: StateFlow<List<DlRecord>> = _items
    private val _live = MutableStateFlow<DlSnapshot?>(null)
    val live: StateFlow<DlSnapshot?> = _live

    @Synchronized fun store(c: Context): DlStore =
        storeRef ?: DlStore(File(c.filesDir, "dl/queue.json")).also { storeRef = it; _items.value = it.all() }

    fun publish(c: Context, snapshot: DlSnapshot? = _live.value) { _items.value = store(c).all(); _live.value = snapshot }

    fun newRecord(batch: String, name: String, relPath: String, jobId: String?, directUrl: String?, size: Long?, sha: String?) =
        DlRecord(UUID.randomUUID().toString().take(12), batch, name, relPath, jobId, directUrl, size, sha)

    fun enqueue(c: Context, records: List<DlRecord>) {
        records.forEach { store(c).put(it) }
        publish(c)
        DownloadService.send(c, DownloadService.ACTION_RUN)
    }
}

/** Reads the live pairing on every request, so reconnects and new tunnel URLs need no special handling. */
private class JobSource(private val record: DlRecord) : DlSource {
    @Volatile private var used: String? = null
    override fun url(): String {
        record.directUrl?.let { return it }
        val pair = SessionRepository.state.value.pairing ?: return ""
        used = pair.url
        val rel = record.relPath.split('/').joinToString("/") { Uri.encode(it) }
        return "${pair.url}/api/v1/files/${Uri.encode(record.jobId)}/$rel"
    }
    override fun headers(): Map<String, String> {
        if (record.directUrl != null) return emptyMap()
        val pair = SessionRepository.state.value.pairing ?: return emptyMap()
        return mapOf("Authorization" to "Bearer ${pair.token}")
    }
    override fun refresh(): Boolean {
        if (record.directUrl != null) return false
        SessionRepository.tryReconnect()
        val now = SessionRepository.state.value.pairing?.url
        return now != null && now != used
    }
}

class DownloadService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var manager: NotificationManager
    private val throttle = DlNotifThrottle()
    private var engine: SegmentedDownloader? = null
    private var currentId: String? = null
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null
    private var foreground = false

    private val tick = object : Runnable {
        override fun run() {
            step()
            if (engine != null) main.postDelayed(this, 500)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        SessionRepository.init(application)
        manager = getSystemService(NotificationManager::class.java)
        ensureChannels(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android requires startForeground promptly after startForegroundService, whatever the action is.
        goForeground(placeholder())
        val store = Downloads.store(this)
        val id = intent?.getStringExtra(EXTRA_ID)
        when (intent?.action) {
            ACTION_PAUSE -> id?.let { pause(it) }
            ACTION_CANCEL -> id?.let { cancel(it) }
            ACTION_RESUME, ACTION_RETRY -> id?.let { i ->
                store.update(i) { it.copy(state = DlState.QUEUED, message = null) }
                manager.cancel("dl-fail:$i", ID_RESULT)
            }
        }
        startNext()
        return START_STICKY
    }

    private fun pause(id: String) {
        val store = Downloads.store(this)
        val e = engine
        if (e != null && currentId == id) {
            e.pause()
            val s = e.await(5_000)
            store.update(id) { it.copy(state = DlState.PAUSED, doneBytes = s.doneBytes) }
            post(DlNotifications.progress(s.copy(state = DlState.PAUSED)), ID_PAUSED, "paused:$id")
            release()
        } else store.update(id) { it.copy(state = DlState.PAUSED) }
    }

    private fun cancel(id: String) {
        val store = Downloads.store(this)
        val r = store.get(id) ?: return
        if (currentId == id) { engine?.cancel(); engine?.await(5_000); release() }
        r.dest?.let { Destinations.delete(this, Uri.parse(it)) }
        stateFile(id).delete()
        store.update(id) { it.copy(state = DlState.CANCELLED, dest = null) }
        manager.cancel("paused:$id", ID_PAUSED)
        val snap = snapshotOf(r.copy(state = DlState.CANCELLED))
        post(DlNotifications.cancelled(snap), ID_RESULT)
        summarise(r.batchId)
    }

    private fun startNext() {
        if (engine != null) { step(); return }
        val store = Downloads.store(this)
        val r = store.next()
        if (r == null) { finish(); return }
        try {
            val existing = r.dest?.let(Uri::parse)?.takeIf { Destinations.exists(this, it) }
            val dest = existing ?: run { stateFile(r.id).delete(); Destinations.create(this, r.relPath) }
            val dir = if (Destinations.tree(this) == null) getExternalFilesDir(null) ?: filesDir else null
            val free = dir?.usableSpace
            if (existing == null && r.size != null && free != null && free < r.size!!) {
                Destinations.delete(this, dest)
                throw java.io.IOException("Permission or space: not enough free space on the phone for this file.")
            }
            store.update(r.id) { it.copy(dest = dest.toString(), state = DlState.CONNECTING) }
            manager.cancel("paused:${r.id}", ID_PAUSED)
            val d = SegmentedDownloader(
                r.id, r.name, JobSource(r), Destinations.sink(this, dest), stateFile(r.id).also { it.parentFile?.mkdirs() },
                r.sha256, r.size, DlConfig(connections = SessionRepository.prefs.downloadConnections.coerceIn(1, 16)),
            )
            engine = d
            currentId = r.id
            acquire()
            d.start()
            main.removeCallbacks(tick)
            main.post(tick)
        } catch (e: Exception) {
            val why = e.message?.takeIf { it.startsWith("Permission") }?.removePrefix("Permission or space: ") ?: "Could not create the file in the save folder."
            store.update(r.id) { it.copy(state = DlState.FAILED, message = why) }
            post(DlNotifications.failed(snapshotOf(store.get(r.id)!!)), ID_RESULT)
            summarise(r.batchId)
            main.post { startNext() }
        }
    }

    private fun step() {
        val e = engine ?: return
        val id = currentId ?: return
        val s = e.snapshot()
        val store = Downloads.store(this)
        val r = store.get(id) ?: return
        store.update(id) { it.copy(state = s.state, doneBytes = s.doneBytes, message = s.message) }
        Downloads.publish(this, s)
        if (!s.state.terminal) {
            val batch = store.batch(r.batchId)
            val n = DlNotifications.progress(s, batch.count { it.state == DlState.COMPLETE }, batch.size, SessionRepository.state.value.latestLine)
            if (throttle.admit(n)) goForeground(build(n, id))
            throttle.due().forEach { goForeground(build(it, id)) }
            return
        }
        e.closeSink()
        release()
        var openDest = r.dest
        if (s.state == DlState.COMPLETE) {
            val cur = r.dest?.let(Uri::parse)
            if (cur != null && cur.scheme == "file" && Destinations.tree(this) == null) {
                // Verified in app storage; now move it into Movies/MotionSalt Downscaler (or Download/... for non-video).
                runCatching {
                    val f = java.io.File(cur.path!!)
                    val ext = r.name.substringAfterLast('.', "").lowercase()
                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: if (ext == "mkv") "video/x-matroska" else "application/octet-stream"
                    val saved = SavedFolder.save(this, f, r.relPath, mime)
                    f.delete()
                    store.update(id) { it.copy(dest = saved.toString()) }
                    openDest = saved.toString()
                }.onFailure { err ->
                    store.update(id) { it.copy(message = "Kept in app storage: " + (err.message ?: "could not copy to the MotionSalt Downscaler folder")) }
                }
            }
        }
        when (s.state) {
            DlState.COMPLETE -> post(DlNotifications.complete(s, r.batchId), ID_RESULT, open = openDest)
            DlState.FAILED -> post(DlNotifications.failed(s, r.batchId), ID_RESULT)
            else -> {}
        }
        summarise(r.batchId)
        startNext()
    }

    private fun summarise(batchId: String) {
        val items = Downloads.store(this).batch(batchId)
        if (items.size < 2) return
        DlNotifications.batchSummary(batchId, items.map { snapshotOf(it) })?.let { post(it, ID_BATCH) }
    }

    private fun snapshotOf(r: DlRecord) = DlSnapshot(
        r.id, r.name, r.state, r.size, if (r.state == DlState.COMPLETE) r.size ?: r.doneBytes else r.doneBytes,
        0.0, null, 0, true, message = r.message,
    )

    private fun release() {
        main.removeCallbacks(tick)
        currentId?.let { throttle.forget("dl:$it") }
        engine = null
        currentId = null
        runCatching { wake?.takeIf { it.isHeld }?.release() }
        runCatching { wifi?.takeIf { it.isHeld }?.release() }
        Downloads.publish(this, null)
    }

    @Suppress("DEPRECATION")
    private fun acquire() {
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motionsalt:dl")
            .apply { acquire(6 * 60 * 60 * 1000L) }
        wifi = getSystemService(WifiManager::class.java)?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "motionsalt:dl")
            ?.apply { acquire() }
    }

    private fun finish() {
        Downloads.publish(this, null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        stopSelf()
    }

    private fun goForeground(n: Notification) {
        if (foreground) { manager.notify(ID_PROGRESS, n); return }
        // specialUse, not dataSync: dataSync services are stopped after 6 h per day from Android 15.
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID_PROGRESS, n)
        foreground = true
    }

    private fun placeholder(): Notification = currentId?.let { id ->
        engine?.snapshot()?.let { build(DlNotifications.progress(it), id) }
    } ?: Notification.Builder(this, DlChannels.DOWNLOADS).setSmallIcon(R.drawable.ic_stat_brand)
        .setContentTitle("Preparing download").setProgress(0, 0, true).setOngoing(true).setOnlyAlertOnce(true).build()

    private fun service(action: String, id: String) = PendingIntent.getService(
        this, (action + id).hashCode(),
        Intent(this, DownloadService::class.java).setAction(action).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun appIntent() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).putExtra(EXTRA_SHOW_DOWNLOADS, true)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openIntent(dest: String): PendingIntent {
        val uri = Uri.parse(dest)
        val ext = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: if (ext == "mkv") "video/x-matroska" else "*/*"
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Destinations.shareable(this, uri), mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(this, dest.hashCode(), view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun build(n: DlNotification, id: String, open: String? = null): Notification {
        val public = Notification.Builder(this, n.channelId).setSmallIcon(R.drawable.ic_stat_brand).setContentTitle(n.publicTitle)
        if (n.indeterminate) public.setProgress(0, 0, true) else n.progress?.let { public.setProgress(100, it, false) }
        val b = Notification.Builder(this, n.channelId)
            .setSmallIcon(R.drawable.ic_stat_brand)
            .setContentTitle(n.title)
            .setContentText(n.text)
            .setOnlyAlertOnce(true)
            .setOngoing(n.ongoing)
            .setAutoCancel(!n.ongoing)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(public.build())
            .setContentIntent(open?.let { openIntent(it) } ?: appIntent())
        n.bigText?.let { b.setStyle(Notification.BigTextStyle().bigText(it)) }
        if (n.indeterminate) b.setProgress(0, 0, true) else n.progress?.let { b.setProgress(100, it, false) }
        n.group?.let { b.setGroup(it); if (n.kind == DlNotifKind.BATCH_SUMMARY) b.setGroupSummary(true) }
        for (a in n.actions) {
            val (label, pi) = when (a) {
                DlNotifAction.PAUSE -> "Pause" to service(ACTION_PAUSE, id)
                DlNotifAction.RESUME -> "Resume" to service(ACTION_RESUME, id)
                DlNotifAction.CANCEL -> "Cancel" to service(ACTION_CANCEL, id)
                DlNotifAction.RETRY -> "Retry" to if (n.kind == DlNotifKind.BATCH_SUMMARY) appIntent() else service(ACTION_RETRY, id)
                DlNotifAction.OPEN -> "Open" to (open?.let { openIntent(it) } ?: appIntent())
            }
            b.addAction(Notification.Action.Builder(null, label, pi).build())
        }
        return b.build()
    }

    private fun post(n: DlNotification, notifId: Int, tag: String = n.tag, open: String? = null) =
        manager.notify(tag, notifId, build(n, n.tag.substringAfter(':'), open))

    override fun onTimeout(startId: Int, fgsType: Int) {
        currentId?.let { pause(it) }
        finish()
    }

    override fun onDestroy() {
        main.removeCallbacks(tick)
        engine?.pause()
        super.onDestroy()
    }

    companion object {
        const val ID_PROGRESS = 700
        const val ID_RESULT = 701
        const val ID_BATCH = 702
        const val ID_PAUSED = 703
        const val EXTRA_ID = "dl_id"
        const val EXTRA_SHOW_DOWNLOADS = "show_downloads"
        const val ACTION_RUN = "com.motionsalt.downscaler.dl.RUN"
        const val ACTION_PAUSE = "com.motionsalt.downscaler.dl.PAUSE"
        const val ACTION_RESUME = "com.motionsalt.downscaler.dl.RESUME"
        const val ACTION_CANCEL = "com.motionsalt.downscaler.dl.CANCEL"
        const val ACTION_RETRY = "com.motionsalt.downscaler.dl.RETRY"

        fun ensureChannels(c: Context) {
            SessionService.ensureChannels(c)
            c.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(DlChannels.DOWNLOADS, "Downloads", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            )
        }

        fun stateFile(c: Context, id: String) = File(c.filesDir, "dl/$id.state")

        fun send(c: Context, action: String, id: String? = null) {
            val i = Intent(c, DownloadService::class.java).setAction(action).putExtra(EXTRA_ID, id)
            runCatching { ContextCompat.startForegroundService(c, i) }
        }
    }

    private fun stateFile(id: String) = stateFile(this, id)
}
