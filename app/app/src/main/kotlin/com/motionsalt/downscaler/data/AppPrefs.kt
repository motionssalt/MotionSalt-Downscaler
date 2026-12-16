package com.motionsalt.downscaler.data

import android.content.Context
import android.content.SharedPreferences
import com.motionsalt.downscaler.ui.theme.NavStyle
import com.motionsalt.downscaler.ui.theme.ThemeChoice

class AppPrefs(ctx: Context) {
    val sp: SharedPreferences = ctx.applicationContext.getSharedPreferences("msd_prefs_v1", Context.MODE_PRIVATE)

    var onboardingDone: Boolean
        get() = sp.getBoolean("onboarding_done", false)
        set(v) { sp.edit().putBoolean("onboarding_done", v).apply() }

    var lastCode: String?
        get() = sp.getString("last_code", null)
        set(v) { sp.edit().putString("last_code", v).apply() }

    var sessionActive: Boolean
        get() = sp.getBoolean("session_active", false)
        set(v) { sp.edit().putBoolean("session_active", v).apply() }

    var theme: ThemeChoice
        get() = runCatching { ThemeChoice.valueOf(sp.getString("theme", "Dark") ?: "Dark") }.getOrDefault(ThemeChoice.Dark)
        set(v) { sp.edit().putString("theme", v.name).apply() }

    var dynamicColor: Boolean
        get() = sp.getBoolean("dynamic_color", false)
        set(v) { sp.edit().putBoolean("dynamic_color", v).apply() }

    var navStyle: NavStyle
        get() = runCatching { NavStyle.valueOf(sp.getString("nav_style", "Docked") ?: "Docked") }.getOrDefault(NavStyle.Docked)
        set(v) { sp.edit().putString("nav_style", v.name).apply() }

    var showHeartbeats: Boolean
        get() = sp.getBoolean("show_heartbeats", false)
        set(v) { sp.edit().putBoolean("show_heartbeats", v).apply() }

    var notifyLedger: String?
        get() = sp.getString("notify_ledger", null)
        set(v) { sp.edit().putString("notify_ledger", v).apply() }

    var colabPrivacyAccepted: Boolean
        get() = sp.getBoolean("colab_privacy_accepted", false)
        set(v) { sp.edit().putBoolean("colab_privacy_accepted", v).apply() }

    var torrentRiskAccepted: Boolean
        get() = sp.getBoolean("torrent_risk_accepted", false)
        set(v) { sp.edit().putBoolean("torrent_risk_accepted", v).apply() }

    /** The processing plan chosen before downloading; applied to every file of a batch. */
    var plan: com.motionsalt.core.ProcessPlan
        get() = com.motionsalt.core.ProcessPlan.fromStoredJson(sp.getString("process_plan", null))
        set(v) { sp.edit().putString("process_plan", v.toStoredJson()).apply() }

    var downloadTreeUri: String?
        get() = sp.getString("download_tree_uri", null)
        set(v) { sp.edit().putString("download_tree_uri", v).apply() }

    var selectedColabAccountId: String?
        get() = sp.getString("selected_colab_account_id", null)
        set(v) { sp.edit().putString("selected_colab_account_id", v).apply() }

    var partSizeMb: Int
        get() = sp.getInt("part_size_mb", 900)
        set(v) { sp.edit().putInt("part_size_mb", v).apply() }

    var downloadConnections: Int
        get() = sp.getInt("download_connections", 4).coerceIn(1, 16)
        set(v) { sp.edit().putInt("download_connections", v.coerceIn(1, 16)).apply() }

    var downloadBackend: com.motionsalt.core.DownloadBackend
        get() = com.motionsalt.core.DownloadBackend.fromId(sp.getString("download_backend", "colab"))
        set(v) { sp.edit().putString("download_backend", v.id).apply() }

    var githubRepoName: String
        get() = sp.getString("gh_repo_name", com.motionsalt.core.GitHubConnectionSummary.DEFAULT_REPO_NAME)
            ?.ifBlank { com.motionsalt.core.GitHubConnectionSummary.DEFAULT_REPO_NAME }
            ?: com.motionsalt.core.GitHubConnectionSummary.DEFAULT_REPO_NAME
        set(v) { sp.edit().putString("gh_repo_name", v.trim()).apply() }

    var githubConnectionJson: String?
        get() = sp.getString("gh_connection_json", null)
        set(v) { sp.edit().putString("gh_connection_json", v).apply() }

    var remoteJobsJson: String?
        get() = sp.getString("gh_remote_jobs_json", null)
        set(v) { sp.edit().putString("gh_remote_jobs_json", v).apply() }

    fun selectedJob(session: String): String? = sp.getString("job:$session", null)
    fun selectJob(session: String, id: String?) { sp.edit().putString("job:$session", id).apply() }
}
