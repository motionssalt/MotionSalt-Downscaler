package com.motionsalt.downscaler.dl

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.motionsalt.downscaler.data.ActionsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Foreground service (Android 8 to 13, and fallback on 14+). Stops itself when nothing is running. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ActionsRepository.init(applicationContext)
        val items = ActionsRepository.state.value.downloads
        val live = DownloadNotifications.buildProgress(this, items)
        val n = live ?: DownloadNotifications.placeholder(this) // must still call startForeground in time
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        runCatching { ServiceCompat.startForeground(this, DownloadNotifications.NOTIF_ID_PROGRESS, n, type) }
            .onFailure {
                DownloadHost.releaseLocks()
                stopSelf()
                return START_NOT_STICKY
            }
        if (live == null) {
            DownloadHost.releaseLocks()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        DownloadHost.acquireLocks(applicationContext)
        scope.launch {
            try {
                ActionsRepository.state.first { !DownloadNotifications.needsHost(it.downloads) }
            } finally {
                DownloadHost.releaseLocks()
                ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_DETACH)
                ActionsRepository.refreshDownloadNotification()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        DownloadHost.releaseLocks()
        scope.cancel()
        super.onDestroy()
    }
}
