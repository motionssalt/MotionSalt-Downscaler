package com.motionsalt.downscaler.dl

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.motionsalt.core.ActionsFormat
import com.motionsalt.core.DownloadItem
import com.motionsalt.core.DownloadItemState
import com.motionsalt.downscaler.MainActivity
import com.motionsalt.downscaler.R
import com.motionsalt.downscaler.data.ActionsRepository

/** Builds every download notification. Pure builders are separated so they can be unit tested. */
object DownloadNotifications {
    const val CHANNEL_PROGRESS = "msd_downloads"
    const val CHANNEL_DONE = "msd_download_done"
    const val CHANNEL_FAILED = "msd_download_failed"
    const val NOTIF_ID_PROGRESS = 4201

    const val ACTION_PAUSE = "com.motionsalt.downscaler.action.DL_PAUSE"
    const val ACTION_RESUME = "com.motionsalt.downscaler.action.DL_RESUME"
    const val ACTION_CANCEL = "com.motionsalt.downscaler.action.DL_CANCEL"
    const val EXTRA_ID = "download_id"

    data class Summary(
        val lead: DownloadItem,
        val activeCount: Int,
        val position: Int,
        val anyRunning: Boolean,
        val title: String,
        val text: String,
        val percent: Int,
    )

    fun isLive(item: DownloadItem): Boolean = item.state == DownloadItemState.Downloading ||
        item.state == DownloadItemState.Queued ||
        item.state == DownloadItemState.Paused ||
        item.state == DownloadItemState.WaitingForNetwork

    /** True when a host (foreground service or user-initiated job) must keep the process alive. */
    fun needsHost(items: List<DownloadItem>): Boolean = items.any {
        it.state == DownloadItemState.Downloading || it.state == DownloadItemState.Queued
    }

    fun summarize(items: List<DownloadItem>): Summary? {
        val live = items.filter(::isLive).sortedBy { it.queueOrder }
        if (live.isEmpty()) return null
        val lead = live.firstOrNull { it.state == DownloadItemState.Downloading }
            ?: live.firstOrNull { it.state == DownloadItemState.Queued }
            ?: live.first()
        val pct = (lead.progress * 100f).toInt().coerceIn(0, 100)
        val running = live.any { it.state == DownloadItemState.Downloading }
        val title = if (live.size > 1) "${lead.saveName} (+${live.size - 1} more)" else lead.saveName
        val text = buildString {
            when (lead.state) {
                DownloadItemState.Paused -> append("Paused · $pct%")
                DownloadItemState.WaitingForNetwork -> append("Waiting for network · $pct%")
                DownloadItemState.Queued -> append("Queued · $pct%")
                else -> {
                    append("$pct%")
                    if (lead.speedBps > 0L) append(" · ${ActionsFormat.formatSpeed(lead.speedBps)}")
                    lead.etaSeconds?.let { append(" · ETA ${ActionsFormat.formatEta(it)}") }
                }
            }
            append(" · ${live.indexOf(lead) + 1} of ${live.size}")
        }
        return Summary(lead, live.size, live.indexOf(lead) + 1, running, title, text, pct)
    }

    fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(CHANNEL_PROGRESS, "Active downloads", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Progress of downloads in progress"
            setShowBadge(false)
        })
        nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_FAILED, "Failed downloads", NotificationManager.IMPORTANCE_HIGH))
    }

    fun actionIntent(ctx: Context, action: String, id: String?): PendingIntent {
        val intent = Intent(ctx, DownloadActionReceiver::class.java).setAction(action)
        if (id != null) intent.putExtra(EXTRA_ID, id)
        val req = (action.hashCode() * 31) xor (id?.hashCode() ?: 0)
        return PendingIntent.getBroadcast(ctx, req, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun openApp(ctx: Context): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java)
            .putExtra(ActionsRepository.EXTRA_OPEN_DOWNLOADS, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(ctx, 77, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun buildProgress(ctx: Context, items: List<DownloadItem>): Notification? {
        ensureChannels(ctx)
        val s = summarize(items) ?: return null
        val b = NotificationCompat.Builder(ctx, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_brand)
            .setContentTitle(s.title)
            .setContentText(s.text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(openApp(ctx))
            .setProgress(100, s.percent, s.lead.sizeBytes <= 0L && s.anyRunning)
        if (s.anyRunning) b.addAction(0, "Pause", actionIntent(ctx, ACTION_PAUSE, null))
        else b.addAction(0, "Resume", actionIntent(ctx, ACTION_RESUME, null))
        b.addAction(0, "Cancel", actionIntent(ctx, ACTION_CANCEL, s.lead.id))
        return b.build()
    }

    fun placeholder(ctx: Context): Notification {
        ensureChannels(ctx)
        return NotificationCompat.Builder(ctx, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_brand).setContentTitle("Downloads").setContentText("Finishing up").setSilent(true).build()
    }

    fun notifyDone(ctx: Context, item: DownloadItem) {
        ensureChannels(ctx)
        post(ctx, NotificationCompat.Builder(ctx, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_stat_brand)
            .setContentTitle("Download finished")
            .setContentText(item.saveName)
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx))
            .build(), idFor("done", item.id))
    }

    fun notifyFailed(ctx: Context, item: DownloadItem) {
        ensureChannels(ctx)
        post(ctx, NotificationCompat.Builder(ctx, CHANNEL_FAILED)
            .setSmallIcon(R.drawable.ic_stat_brand)
            .setContentTitle("Download failed")
            .setContentText("${item.saveName}: ${item.error ?: "tap to retry"}")
            .setStyle(NotificationCompat.BigTextStyle().bigText("${item.saveName}: ${item.error ?: "tap to retry"}"))
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx))
            .build(), idFor("failed", item.id))
    }

    fun idFor(kind: String, id: String): Int = 5000 + ((kind + id).hashCode() and 0xFFFFF)

    private fun post(ctx: Context, n: Notification, id: Int) {
        val nmc = NotificationManagerCompat.from(ctx)
        if (!nmc.areNotificationsEnabled()) return
        runCatching { nmc.notify(id, n) } // SecurityException when permission denied on 13+
    }

    /** Posts or updates the persistent progress notification (through the job host when one is attached). */
    fun postProgress(ctx: Context, n: Notification) {
        val updater = DownloadHost.jobUpdater
        if (updater != null) { runCatching { updater(n) }; return }
        post(ctx, n, NOTIF_ID_PROGRESS)
    }

    fun clearProgress(ctx: Context) {
        runCatching { NotificationManagerCompat.from(ctx).cancel(NOTIF_ID_PROGRESS) }
    }

    fun clearForDownloadIds(ctx: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val nmc = NotificationManagerCompat.from(ctx)
        ids.forEach { id ->
            runCatching { nmc.cancel(idFor("done", id)) }
            runCatching { nmc.cancel(idFor("failed", id)) }
        }
    }
}
