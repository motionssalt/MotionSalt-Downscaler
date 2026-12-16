package com.motionsalt.core

import org.json.JSONObject

enum class ActivityLevel { INFO, PROGRESS, SUCCESS, WARNING, ERROR }

data class ActivityEntry(
    val id: Long,
    val rev: Long,
    val ts: Double,
    val time: String,
    val level: ActivityLevel,
    val scope: String,
    val message: String,
    val key: String? = null,
    val pct: Double? = null,
    val repeat: Int = 1,
) {
    fun formattedLine(): String {
        val rep = if (repeat > 1) " (x$repeat)" else ""
        val sc = if (scope.isNotBlank()) "[$scope] " else ""
        return "[$time] ${level.name} $sc$message$rep"
    }

    companion object {
        fun parse(r: JSONObject): ActivityEntry {
            val lvl = runCatching { ActivityLevel.valueOf(r.optString("level", "INFO").uppercase()) }
                .getOrDefault(ActivityLevel.INFO)
            return ActivityEntry(
                id = r.optLong("id", 0L),
                rev = r.optLong("rev", 0L),
                ts = r.optDouble("ts", 0.0),
                time = r.optString("time", "00:00:00"),
                level = lvl,
                scope = r.optString("scope", ""),
                message = r.optString("message", ""),
                key = r.s("key"),
                pct = r.d("pct"),
                repeat = r.optInt("repeat", 1),
            )
        }
    }
}
