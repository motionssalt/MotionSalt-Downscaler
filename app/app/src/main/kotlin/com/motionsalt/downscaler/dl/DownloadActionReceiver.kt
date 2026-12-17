package com.motionsalt.downscaler.dl

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.motionsalt.downscaler.data.ActionsRepository

/** Handles the notification buttons. Works when the app UI is closed or swiped away. */
class DownloadActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val ctx = context.applicationContext
        ActionsRepository.init(ctx)
        val id = intent.getStringExtra(DownloadNotifications.EXTRA_ID)
        when (intent.action) {
            DownloadNotifications.ACTION_PAUSE -> if (id == null) ActionsRepository.pauseAllDownloads() else ActionsRepository.pauseDownload(id)
            DownloadNotifications.ACTION_RESUME -> {
                DownloadHost.ensureRunning(ctx)
                if (id == null) ActionsRepository.resumeAllDownloads() else ActionsRepository.resumeDownload(id)
            }
            DownloadNotifications.ACTION_CANCEL -> if (id != null) ActionsRepository.cancelDownload(id)
        }
        ActionsRepository.refreshDownloadNotification()
    }
}
