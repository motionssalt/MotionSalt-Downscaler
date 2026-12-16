package com.motionsalt.colabhost

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager

/**
 * Holds PARTIAL_WAKE_LOCK and WifiLock while a Colab Host session is active in background.
 * Adapted from EverBrowse BrowserKeepAliveService with clean explicit stop release.
 */
class ColabKeepAliveLocks(context: Context) {
    private val appContext = context.applicationContext
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    val isWakeLockHeld: Boolean
        get() = wakeLock?.isHeld == true

    val isWifiLockHeld: Boolean
        get() = wifiLock?.isHeld == true

    @Synchronized
    fun acquire() {
        if (wakeLock?.isHeld != true) {
            runCatching {
                val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_TAG).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
        if (wifiLock?.isHeld != true) {
            runCatching {
                val wm = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, WIFI_TAG).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    @Synchronized
    fun release() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    companion object {
        const val WAKE_TAG = "motionsalt:colabhost_wake"
        const val WIFI_TAG = "motionsalt:colabhost_wifi"
    }
}
