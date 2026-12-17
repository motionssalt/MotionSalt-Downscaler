package com.motionsalt.downscaler.dl

import android.app.Notification
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Keeps the process alive while downloads run: a user-initiated data transfer job on Android 14+,
 * a foreground service (dataSync) below. If the platform refuses, the notification still shows.
 */
object DownloadHost {
    const val JOB_ID = 4202
    @Volatile var jobUpdater: ((Notification) -> Unit)? = null

    fun ensureRunning(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 34) {
            val scheduled = runCatching {
                val js = ctx.getSystemService(JobScheduler::class.java)
                if (js.getPendingJob(JOB_ID) != null || jobUpdater != null) true else {
                    val info = JobInfo.Builder(JOB_ID, ComponentName(ctx, DownloadJobService::class.java))
                        .setUserInitiated(true)
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .setEstimatedNetworkBytes(JobInfo.NETWORK_BYTES_UNKNOWN, 0L)
                        .build()
                    js.schedule(info) == JobScheduler.RESULT_SUCCESS
                }
            }.getOrDefault(false)
            if (scheduled) return
        }
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java)) }
    }
}
