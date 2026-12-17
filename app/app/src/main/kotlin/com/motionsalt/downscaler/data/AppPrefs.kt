package com.motionsalt.downscaler.data

import android.content.Context
import android.content.SharedPreferences
import com.motionsalt.core.ActionsConnection
import com.motionsalt.core.ActionsDefaults
import com.motionsalt.core.DownloadItem
import com.motionsalt.core.JobConfig
import com.motionsalt.core.JobRecord
import com.motionsalt.core.dl.DownloadMetadata
import com.motionsalt.downscaler.ui.theme.NavStyle
import com.motionsalt.downscaler.ui.theme.ThemeChoice
import org.json.JSONArray

class AppPrefs(ctx: Context) {
    val sp: SharedPreferences = ctx.applicationContext.getSharedPreferences("msd_prefs_v2", Context.MODE_PRIVATE)

    var theme: ThemeChoice
        get() = runCatching { ThemeChoice.valueOf(sp.getString("theme", "Dark") ?: "Dark") }.getOrDefault(ThemeChoice.Dark)
        set(v) { sp.edit().putString("theme", v.name).apply() }

    var dynamicColor: Boolean
        get() = sp.getBoolean("dynamic_color", false)
        set(v) { sp.edit().putBoolean("dynamic_color", v).apply() }

    var navStyle: NavStyle
        get() = runCatching { NavStyle.valueOf(sp.getString("nav_style", "Docked") ?: "Docked") }.getOrDefault(NavStyle.Docked)
        set(v) { sp.edit().putString("nav_style", v.name).apply() }

    var processorOwner: String
        get() = sp.getString("processor_owner", "") ?: ""
        set(v) { sp.edit().putString("processor_owner", v.trim()).apply() }

    var processorRepo: String
        get() = sp.getString("processor_repo", ActionsDefaults.PROCESSOR_REPO)?.ifBlank { ActionsDefaults.PROCESSOR_REPO }
            ?: ActionsDefaults.PROCESSOR_REPO
        set(v) { sp.edit().putString("processor_repo", v.trim()).apply() }

    var storageOwner: String
        get() = sp.getString("storage_owner", "") ?: ""
        set(v) { sp.edit().putString("storage_owner", v.trim()).apply() }

    var storageRepo: String
        get() = sp.getString("storage_repo", ActionsDefaults.STORAGE_REPO)?.ifBlank { ActionsDefaults.STORAGE_REPO }
            ?: ActionsDefaults.STORAGE_REPO
        set(v) { sp.edit().putString("storage_repo", v.trim()).apply() }

    var connection: ActionsConnection?
        get() = ActionsConnection.fromJsonString(sp.getString("actions_connection", null))
        set(v) {
            if (v == null) sp.edit().remove("actions_connection").apply()
            else sp.edit().putString("actions_connection", v.toJsonString()).apply()
        }

    var jobConfig: JobConfig
        get() = JobConfig.fromJsonString(sp.getString("job_config", null))
        set(v) { sp.edit().putString("job_config", v.toJsonString()).apply() }

    var autoDownloadFinished: Boolean
        get() = sp.getBoolean("auto_download_finished", false)
        set(v) { sp.edit().putBoolean("auto_download_finished", v).apply() }
    var downloadConnections: Int
        get() = sp.getInt("download_connections", DownloadMetadata.DEFAULT_CONNECTIONS).coerceIn(1, DownloadMetadata.MAX_CONNECTIONS)
        set(v) { sp.edit().putInt("download_connections", v.coerceIn(1, DownloadMetadata.MAX_CONNECTIONS)).apply() }

    var storageWarnGb: Int
        get() = sp.getInt("storage_warn_gb", ActionsDefaults.DEFAULT_STORAGE_WARN_GB).coerceIn(1, 5000)
        set(v) { sp.edit().putInt("storage_warn_gb", v.coerceIn(1, 5000)).apply() }

    fun loadJobsCache(): List<JobRecord> {
        val raw = sp.getString("jobs_cache", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(JobRecord::fromCacheJson) }
        }.getOrDefault(emptyList())
    }

    fun saveJobsCache(jobs: List<JobRecord>) {
        val arr = JSONArray()
        jobs.take(80).forEach { arr.put(it.toCacheJson()) }
        sp.edit().putString("jobs_cache", arr.toString()).apply()
    }

    fun loadDownloadsCache(): List<DownloadItem> {
        val raw = sp.getString("downloads_cache", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(DownloadItem::fromJson) }
        }.getOrDefault(emptyList())
    }

    fun saveDownloadsCache(items: List<DownloadItem>) {
        val arr = JSONArray()
        items.take(150).forEach { arr.put(it.toJson()) }
        sp.edit().putString("downloads_cache", arr.toString()).apply()
    }
}
