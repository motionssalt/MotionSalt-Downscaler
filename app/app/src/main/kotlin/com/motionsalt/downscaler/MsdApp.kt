package com.motionsalt.downscaler

import android.app.Application
import com.motionsalt.downscaler.data.ActionsRepository

class MsdApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ActionsRepository.init(this)
    }
}
