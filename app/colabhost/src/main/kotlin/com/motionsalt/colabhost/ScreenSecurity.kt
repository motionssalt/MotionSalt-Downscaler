package com.motionsalt.colabhost

import android.app.Activity
import android.view.WindowManager

/**
 * Per-screen FLAG_SECURE control extracted from EverBrowse (ForgeBuild ScreenSecurity.kt).
 * Blocks screenshots, screen recordings, and recent-apps thumbnails while the Colab Host browser view is shown.
 */
object ScreenSecurity {
    fun apply(activity: Activity) {
        activity.window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE,
        )
    }

    fun clear(activity: Activity) {
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun setSecure(activity: Activity, secure: Boolean) {
        if (secure) apply(activity) else clear(activity)
    }
}
