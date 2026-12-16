package com.motionsalt.core.dl

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * One queued file. Never holds a token: job files are addressed by [jobId] + [relPath] and the URL and
 * Authorization header are built from the live pairing each time, so a changed tunnel URL is picked up.
 * [directUrl] is only for plain links that carry no secret.
 */
data class DlRecord(
    val id: String,
    val batchId: String,
    val name: String,
    val relPath: String,
    val jobId: String?,
    val directUrl: String?,
    val size: Long?,
    val sha256: String?,
    /** content:// or file:// of the destination, filled in once it has been created. */
    val dest: String? = null,
    val state: DlState = DlState.QUEUED,
    val doneBytes: Long = 0,
    val message: String? = null,
)

/** Persisted queue: the single source of truth after a kill or reboot. */
class DlStore(private val file: File) {
    private val items = LinkedHashMap<String, DlRecord>()

    init { load() }

    @Synchronized fun all(): List<DlRecord> = items.values.toList()
    @Synchronized fun get(id: String) = items[id]
    @Synchronized fun put(r: DlRecord) { items[r.id] = r; save() }
    @Synchronized fun update(id: String, f: (DlRecord) -> DlRecord) { items[id]?.let { put(f(it)) } }
    @Synchronized fun remove(id: String) { items.remove(id); save() }
    @Synchronized fun batch(batchId: String) = items.values.filter { it.batchId == batchId }

    /** Next file to run. Anything that was mid-flight when the process died counts as runnable. */
    @Synchronized fun next(): DlRecord? = items.values.firstOrNull { !it.state.terminal && it.state != DlState.PAUSED }

    private fun load() {
        if (!file.exists()) return
        runCatching {
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val j = arr.getJSONObject(i)
                fun s(k: String) = if (j.has(k)) j.getString(k) else null
                val r = DlRecord(
                    j.getString("id"), j.getString("batch"), j.getString("name"), j.getString("rel"),
                    s("job"), s("url"), if (j.has("size")) j.getLong("size") else null, s("sha"), s("dest"),
                    DlState.valueOf(j.getString("state")), j.optLong("done"), s("msg"),
                )
                items[r.id] = r
            }
        }
    }

    private fun save() {
        val arr = JSONArray()
        for (r in items.values) arr.put(
            JSONObject().put("id", r.id).put("batch", r.batchId).put("name", r.name).put("rel", r.relPath)
                .putOpt("job", r.jobId).putOpt("url", r.directUrl).putOpt("size", r.size).putOpt("sha", r.sha256)
                .putOpt("dest", r.dest).put("state", r.state.name).put("done", r.doneBytes).putOpt("msg", r.message),
        )
        file.absoluteFile.parentFile?.mkdirs()
        val tmp = File(file.absoluteFile.parentFile, file.name + ".tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }
}
