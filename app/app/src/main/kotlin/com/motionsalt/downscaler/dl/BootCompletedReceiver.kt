package com.motionsalt.downscaler.dl

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.motionsalt.downscaler.data.ActionsRepository

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            ActionsRepository.init(context)
            ActionsRepository.handleBootCompleted(context)
        }
    }
}
