package com.motionsalt.core.dl

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Crash-safe atomic persistence for active/paused/expired/queued download metadata and segment maps.
 */
class DownloadMetadataStore(private val rootDir: File) {
    private val lock = Any()
    private val metaDir = File(rootDir, "meta").apply { mkdirs() }

    private fun fileFor(id: String): File {
        val safe = id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(metaDir, "$safe.json")
    }

    fun save(meta: DownloadMetadata) = synchronized(lock) {
        metaDir.mkdirs()
        val dest = fileFor(meta.id)
        val tmp = File(metaDir, "${dest.name}.tmp")
        tmp.writeText(meta.toJson().toString(), Charsets.UTF_8)
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    fun load(id: String): DownloadMetadata? = synchronized(lock) {
        val f = fileFor(id)
        if (!f.isFile) return@synchronized null
        runCatching { DownloadMetadata.fromJson(JSONObject(f.readText(Charsets.UTF_8))) }.getOrNull()
    }

    fun loadAll(): List<DownloadMetadata> = synchronized(lock) {
        if (!metaDir.isDirectory) return@synchronized emptyList()
        metaDir.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.endsWith(".tmp") }
            ?.mapNotNull { f -> runCatching { DownloadMetadata.fromJson(JSONObject(f.readText(Charsets.UTF_8))) }.getOrNull() }
            ?.sortedWith(compareBy<DownloadMetadata> { it.queueOrder }.thenByDescending { it.updatedAtMs })
            ?: emptyList()
    }

    fun delete(id: String) = synchronized(lock) {
        fileFor(id).delete()
        File(metaDir, "${fileFor(id).name}.tmp").delete()
    }

    fun saveQueueOrder(orderedIds: List<String>) = synchronized(lock) {
        val idxFile = File(rootDir, "queue_order.json")
        val tmp = File(rootDir, "queue_order.json.tmp")
        tmp.writeText(JSONArray(orderedIds).toString(), Charsets.UTF_8)
        if (!tmp.renameTo(idxFile)) {
            tmp.copyTo(idxFile, overwrite = true)
            tmp.delete()
        }
    }
}
