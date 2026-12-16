package com.motionsalt.core

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

data class PersistedSessionState(
    val pairingCode: String? = null,
    val sessionActive: Boolean = false,
    val selectedJobId: String? = null,
    val jobs: List<Job> = emptyList(),
    val updatedAtMs: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("pairing_code", pairingCode)
        .put("session_active", sessionActive)
        .put("selected_job_id", selectedJobId)
        .put("jobs", JSONArray(jobs.map { it.toJson() }))
        .put("updated_at_ms", updatedAtMs)

    companion object {
        fun fromJson(o: JSONObject): PersistedSessionState {
            val jobs = o.a("jobs").map { Job.parse(it) }
            return PersistedSessionState(
                pairingCode = o.s("pairing_code"),
                sessionActive = o.optBoolean("session_active", false),
                selectedJobId = o.s("selected_job_id"),
                jobs = jobs,
                updatedAtMs = o.optLong("updated_at_ms", 0L),
            )
        }
    }
}

class SessionStateStore(private val file: File) {
    @Synchronized
    fun save(state: PersistedSessionState) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(state.toJson().toString(), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    @Synchronized
    fun load(): PersistedSessionState {
        if (!file.isFile) return PersistedSessionState()
        return runCatching {
            PersistedSessionState.fromJson(JSONObject(file.readText(Charsets.UTF_8)))
        }.getOrDefault(PersistedSessionState())
    }

    @Synchronized
    fun clear() {
        file.delete()
    }
}
