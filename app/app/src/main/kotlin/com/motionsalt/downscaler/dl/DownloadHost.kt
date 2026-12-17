package com.motionsalt.downscaler.dl

import android.app.Notification
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.motionsalt.downscaler.data.ActionsRepository

/**
 * Keeps the process alive while downloads run: a user-initiated data transfer job on Android 14+,
 * a foreground service (dataSync) below. Also holds PARTIAL_WAKE_LOCK and high-perf WifiLock only
 * while downloads are actively running, releasing them as soon as all active downloads pause/finish.
 */
object DownloadHost {
    const val JOB_ID = 4202
    @Volatile var jobUpdater: ((Notification) -> Unit)? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Synchronized
    fun acquireLocks(ctx: Context) {
        val app = ctx.applicationContext
        runCatching {
            val pm = app.getSystemService(PowerManager::class.java)
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotionSalt:DownloadWake").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.let { wl ->
                if (!wl.isHeld) wl.acquire(60 * 60 * 1000L)
            }
        }
        runCatching {
            val wm = app.getSystemService(WifiManager::class.java)
            if (wm != null && wifiLock == null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(mode, "MotionSalt:DownloadWifi").apply {
                    setReferenceCounted(false)
                }
            }
            wifiLock?.let { wl ->
                if (!wl.isHeld) wl.acquire()
            }
        }
    }

    @Synchronized
    fun releaseLocks() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
    }

    fun ensureRunning(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 34) {
            val scheduled = runCatching {
                val js = ctx.getSystemService(JobScheduler::class.java)
                if (js.getPendingJob(JOB_ID) != null || jobUpdater != null) true else {
                    val estDown = ActionsRepository.state.value.downloads
                        .filter { it.isActiveOrPaused }
                        .sumOf { (it.sizeBytes - it.downloadedBytes).coerceAtLeast(0L) }
                        .let { if (it > 0L) it else -1L }
                    val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, DownloadJobService::class.java))
                        .setUserInitiated(true)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setEstimatedNetworkBytes(estDown, 0L)
                        .build()
                    js.schedule(info) == JobScheduler.RESULT_SUCCESS
                }
            }.getOrDefault(false)
            if (scheduled) return
        }
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java)) }
    }
}
