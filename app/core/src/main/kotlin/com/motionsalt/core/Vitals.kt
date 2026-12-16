package com.motionsalt.core

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** The job part of a one-second sample. */
data class VitalsJob(val id: String, val stage: String, val pct: Double)

/**
 * One second of Colab vitals as received over the event stream (`{"kind":"vitals","vseq":n,"d":{...}}`).
 * [rxMs] is the phone's clock when it arrived; every other time is Colab's.
 */
data class VitalsSample(
    val vseq: Long, val rxMs: Long, val t: Long, val upS: Long, val busy: Boolean, val job: VitalsJob?,
    val ramUsedMb: Long, val ramTotalMb: Long, val gpuUsedMb: Long?, val gpuTotalMb: Long?,
    val diskGb: Double?, val load: Double?, val mem: String?, val tunnelAlive: Boolean, val restarts: Int, val exitCode: Int?,
    val hbAgeS: Double?, val lagMs: Long?, val exc: String?, val log: List<String>,
) {
    val ramFrac: Double get() = if (ramTotalMb > 0) ramUsedMb.toDouble() / ramTotalMb else 0.0
    val gpuFrac: Double? get() = if (gpuTotalMb != null && gpuTotalMb > 0 && gpuUsedMb != null) gpuUsedMb.toDouble() / gpuTotalMb else null

    /** The same shape as the wire frame's `d`, so storage and the network share one parser. */
    fun toWire(): JSONObject = JSONObject().apply {
        put("t", t); put("up", upS); put("busy", if (busy) 1 else 0)
        job?.let { put("job", JSONObject().put("id", it.id).put("st", it.stage).put("p", it.pct)) }
        put("ram", JSONArray().put(ramUsedMb).put(ramTotalMb))
        if (gpuTotalMb != null) put("gpu", JSONArray().put(gpuUsedMb ?: 0).put(gpuTotalMb))
        diskGb?.let { put("disk", it) }; load?.let { put("load", it) }; mem?.let { put("mem", it) }
        put("cf", JSONArray().put(if (tunnelAlive) 1 else 0).put(restarts))
        exitCode?.let { put("cfx", it) }; hbAgeS?.let { put("hb", it) }; lagMs?.let { put("lag", it) }
        exc?.let { put("exc", it) }
        if (log.isNotEmpty()) put("log", JSONArray(log))
    }

    companion object {
        /** From a stream frame; null for anything that is not a vitals frame. */
        fun fromFrame(frame: JSONObject, rxMs: Long): VitalsSample? {
            if (frame.optString("kind") != "vitals") return null
            val d = frame.optJSONObject("d") ?: return null
            return fromWire(d, frame.optLong("vseq", 0), rxMs)
        }

        fun fromWire(d: JSONObject, vseq: Long, rxMs: Long): VitalsSample {
            val ram = d.optJSONArray("ram"); val gpu = d.optJSONArray("gpu"); val cf = d.optJSONArray("cf"); val job = d.o("job")
            val log = d.optJSONArray("log")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
            return VitalsSample(
                vseq, rxMs, d.optLong("t", 0), d.optLong("up", 0), d.optInt("busy", 0) == 1 || job != null,
                job?.let { VitalsJob(it.s("id").orEmpty(), it.s("st").orEmpty(), it.d("p") ?: 0.0) },
                ram?.optLong(0, 0) ?: 0, ram?.optLong(1, 0) ?: 0,
                gpu?.let { if (it.isNull(0)) null else it.optLong(0) }, gpu?.let { if (it.isNull(1)) null else it.optLong(1) },
                d.d("disk"), d.d("load"), d.s("mem"), cf?.optInt(0, 1) != 0, cf?.optInt(1, 0) ?: 0, d.i("cfx"),
                d.d("hb"), d.l("lag"), d.s("exc"), log,
            )
        }
    }
}

/** The last [capacity] samples (900 = 15 minutes at one per second). Duplicates and replays are ignored. */
class VitalsRing(val capacity: Int = 900) {
    private val items = ArrayDeque<VitalsSample>()

    @Synchronized fun add(s: VitalsSample): Boolean {
        val last = items.lastOrNull()
        // A replayed or older frame is a duplicate; a much smaller vseq means the Colab restarted its counter.
        if (last != null && s.vseq in 1..last.vseq && last.vseq - s.vseq < 600) return false
        items.addLast(s)
        while (items.size > capacity) items.removeFirst()
        return true
    }

    @Synchronized fun samples(): List<VitalsSample> = items.toList()
    @Synchronized fun last(): VitalsSample? = items.lastOrNull()
    val size: Int @Synchronized get() = items.size
    @Synchronized fun clear() = items.clear()
    @Synchronized fun lastSince(nowMs: Long, windowMs: Long): List<VitalsSample> = items.filter { nowMs - it.rxMs <= windowMs }
}

/**
 * The ring on disk: one JSON line per sample, appended as they arrive, compacted when the file grows past
 * twice the capacity. It is read back on start, so the last minutes survive the app process being killed.
 * Holds only the current session; a different session id replaces the file.
 */
class VitalsStore(val dir: File, val capacity: Int = 900) {
    private val ring = VitalsRing(capacity)
    private var session: String? = null
    private var lines = 0
    private var out: java.io.Writer? = null

    private fun file(id: String) = File(dir, "vitals-" + id.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.take(64) + ".jsonl")

    @Synchronized fun open(id: String): VitalsStore {
        if (session == id) return this
        closeQuietly(); ring.clear(); lines = 0; session = id
        dir.mkdirs()
        dir.listFiles { f -> f.name.startsWith("vitals-") && f.name != file(id).name }?.forEach { it.delete() }
        val f = file(id)
        if (f.exists()) runCatching {
            f.forEachLine { line ->
                val j = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
                val d = j.optJSONObject("d") ?: return@forEachLine
                ring.add(VitalsSample.fromWire(d, j.optLong("v", 0), j.optLong("rx", 0))); lines++
            }
        }
        return this
    }

    @Synchronized fun append(s: VitalsSample) {
        val id = session ?: return
        if (!ring.add(s)) return
        runCatching {
            val w = out ?: java.io.FileWriter(file(id), true).also { out = it }
            w.write(JSONObject().put("v", s.vseq).put("rx", s.rxMs).put("d", s.toWire()).toString() + "\n"); w.flush(); lines++
            if (lines > capacity * 2) compact(id)
        }
    }

    private fun compact(id: String) {
        closeQuietly()
        val tmp = File(dir, file(id).name + ".tmp")
        tmp.bufferedWriter().use { w -> ring.samples().forEach { w.write(JSONObject().put("v", it.vseq).put("rx", it.rxMs).put("d", it.toWire()).toString() + "\n") } }
        if (!tmp.renameTo(file(id))) { file(id).delete(); tmp.renameTo(file(id)) }
        lines = ring.size
    }

    @Synchronized fun samples(): List<VitalsSample> = ring.samples()
    @Synchronized fun last(): VitalsSample? = ring.last()
    @Synchronized fun close() = closeQuietly()
    private fun closeQuietly() { runCatching { out?.close() }; out = null }
}
