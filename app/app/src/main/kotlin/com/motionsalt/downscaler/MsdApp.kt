package com.motionsalt.downscaler

import android.app.Application
import com.motionsalt.downscaler.colab.ColabHostManager
import com.motionsalt.downscaler.data.SessionRepository

class MsdApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SessionRepository.init(this)
        ColabHostManager.init(this)
        com.motionsalt.downscaler.dl.DownloadService.ensureChannels(this)
        if (!BuildConfig.DEBUG) SessionRepository.restoreOnStartup()
    }
}
