package com.motionsalt.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessPlanTest {
    @Test
    fun `plan survives a save and load round trip`() {
        val p = ProcessPlan(true, "480p", "fast", 20, false, "mkv", "missing_only", "small", "ja", "embed_mkv", true, 3)
        assertEquals(p, ProcessPlan.fromStoredJson(p.toStoredJson()))
    }

    @Test
    fun `damaged or missing saved value falls back to defaults`() {
        assertEquals(ProcessPlan(), ProcessPlan.fromStoredJson(null))
        assertEquals(ProcessPlan(), ProcessPlan.fromStoredJson("{not json"))
        val odd = ProcessPlan.fromStoredJson("""{"height":"4k","preset":"warp","crf":99,"parallel":50,"format":"avi"}""")
        assertEquals("720p", odd.targetHeight)
        assertEquals("medium", odd.preset)
        assertEquals(32, odd.crf)
        assertEquals(4, odd.parallelDownloads)
        assertEquals("mkv", odd.outputFormat)
    }

    @Test
    fun `mp4 never embeds generated subtitles and nvenc needs a gpu`() {
        val p = ProcessPlan(outputFormat = "mp4", aiMode = "all", aiOutputMode = "embed_mkv", useNvenc = true)
        val cfg = p.toJobConfig("b1", nvencAvailable = false)
        assertEquals("external_srt", cfg.aiSubtitles.outputMode)
        assertFalse(cfg.useNvenc)
    }

    @Test
    fun `auto process payload matches the backend job fields and has no batch id`() {
        val j: JSONObject = ProcessPlan(targetHeight = "360p", crf = 28, preset = "ultrafast").toAutoProcessJson()
        assertFalse(j.has("batch_id"))
        assertEquals("360p", j.getString("target_height"))
        assertEquals(28, j.getInt("crf"))
        assertEquals("ultrafast", j.getString("preset"))
        assertTrue(j.getBoolean("downscale_enabled"))
        assertEquals("off", j.getJSONObject("ai_subtitles").getString("mode"))
    }

    @Test
    fun `per file transfer rows parse from the batch progress`() {
        val raw = JSONObject("""{"done_links":1,"total_links":2,"pct":40.0,"files":[
            {"key":"#1","filename":"a.mkv","state":"downloaded","pct":100.0,"bytes":10,"total_bytes":10,"speed_bps":0.0},
            {"key":"#2","filename":"b.mkv","state":"downloading","pct":25.5,"bytes":5,"total_bytes":null,"speed_bps":1000.0}]}""")
        val p = BatchProgress.parse(raw)
        assertEquals(2, p.files.size)
        assertTrue(p.files[0].finished)
        assertFalse(p.files[1].finished)
        assertNull(p.files[1].totalBytes)
        assertEquals(25.5, p.files[1].pct, 0.001)
        assertTrue(BatchProgress.parse(null).files.isEmpty())
    }
}
