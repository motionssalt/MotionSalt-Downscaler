package com.motionsalt.downscaler.dl

import android.app.job.JobParameters
import android.app.job.JobService
import androidx.annotation.RequiresApi
import com.motionsalt.downscaler.data.ActionsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** User-initiated data transfer job (Android 14+). */
@RequiresApi(34)
class DownloadJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        ActionsRepository.init(applicationContext)
        val n = DownloadNotifications.buildProgress(this, ActionsRepository.state.value.downloads)
            ?: return false
        DownloadHost.acquireLocks(applicationContext)
        setNotification(params, DownloadNotifications.NOTIF_ID_PROGRESS, n, JOB_END_NOTIFICATION_POLICY_DETACH)
        DownloadHost.jobUpdater = { notif ->
            setNotification(params, DownloadNotifications.NOTIF_ID_PROGRESS, notif, JOB_END_NOTIFICATION_POLICY_DETACH)
        }
        watcher = scope.launch {
            try {
                ActionsRepository.state.first { !DownloadNotifications.needsHost(it.downloads) }
            } finally {
                DownloadHost.jobUpdater = null
                DownloadHost.releaseLocks()
                ActionsRepository.refreshDownloadNotification()
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        // System stopped the job (timeout, constraint change): keep every byte and offer Resume.
        DownloadHost.jobUpdater = null
        DownloadHost.releaseLocks()
        watcher?.cancel()
        ActionsRepository.pauseAllDownloads()
        ActionsRepository.refreshDownloadNotification()
        return false
    }
}
