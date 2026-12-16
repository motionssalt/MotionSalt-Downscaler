package com.motionsalt.core

import org.json.JSONObject

data class PackPart(val name: String, val sizeBytes: Long, val status: String, val link: String?, val error: String?)

/** Q7 packaging / temp-link task as reported by the backend. */
data class PackTask(
    val id: String,
    val jobId: String,
    val state: String,
    val stage: String,
    val pct: Double,
    val speedBps: Double?,
    val doneBytes: Long,
    val totalBytes: Long,
    val fileCount: Int,
    val sourceBytes: Long?,
    val parts: List<PackPart>,
    val links: List<String>,
    val error: String?,
) {
    val active get() = state == "queued" || state == "running"
    val failedParts get() = parts.filter { it.status == "failed" }
    val title get() = when (stage) {
        "zipping" -> "Creating ZIP"
        "splitting" -> "Splitting into parts"
        "uploading" -> "Uploading to GoFile"
        else -> "Packaging"
    }

    /** Shown through the existing session notification, so there is no second progress system. */
    fun asJob() = Job(
        id = PREFIX + id, state = "running", title = title,
        pct = pct.takeIf { totalBytes > 0 && stage != "splitting" && stage != "queued" },
        speedBps = speedBps,
        etaS = speedBps?.takeIf { it > 1 && totalBytes > doneBytes }?.let { (totalBytes - doneBytes) / it },
    )

    fun doneMessage(): Pair<String, String> {
        val uploaded = parts.count { it.status == "uploaded" }
        return when {
            state == "cancelled" -> "Packaging cancelled" to "Local files are kept."
            state == "completed" && links.isNotEmpty() -> "Temp link ready" to "$uploaded of ${parts.size} uploaded"
            state == "completed" -> "ZIP ready" to "$fileCount file(s) packaged"
            links.isNotEmpty() -> "Upload partly failed" to "$uploaded of ${parts.size} uploaded, ${failedParts.size} failed"
            else -> "Packaging failed" to (error ?: "Local files are kept. Open the app to retry.")
        }
    }

    companion object {
        const val PREFIX = "pack:"

        fun parse(j: JSONObject): PackTask {
            fun JSONObject.str(k: String) = if (isNull(k)) null else optString(k)
            val parts = j.optJSONArray("parts")
            val links = j.optJSONArray("links")
            return PackTask(
                id = j.getString("id"), jobId = j.getString("job_id"), state = j.getString("state"),
                stage = j.optString("stage"), pct = j.optDouble("pct", 0.0),
                speedBps = if (j.isNull("speed_bps")) null else j.optDouble("speed_bps"),
                doneBytes = j.optLong("done_bytes"), totalBytes = j.optLong("total_bytes"), fileCount = j.optInt("file_count"),
                sourceBytes = if (j.isNull("source_bytes")) null else j.optLong("source_bytes"),
                parts = (0 until (parts?.length() ?: 0)).map { i ->
                    val p = parts!!.getJSONObject(i)
                    PackPart(p.getString("name"), p.optLong("size_bytes"), p.optString("status"), p.str("link"), p.str("error"))
                },
                links = (0 until (links?.length() ?: 0)).map { links!!.getString(it) },
                error = j.str("error"),
            )
        }
    }
}
