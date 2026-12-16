package com.motionsalt.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ActionsModelsTest {
    @Test fun `job config normalizes mp4 embed to external srt and round-trips json`() {
        val cfg = JobConfig(
            mode = CompressionMode.Lossless,
            targetHeight = 720,
            container = OutputContainer.Mp4,
            aiSubtitles = AiSubtitleOutput.Embed,
            packageZip = true,
        ).normalized()
        assertEquals(AiSubtitleOutput.Srt, cfg.aiSubtitles)
        val restored = JobConfig.fromJsonString(cfg.toJsonString())
        assertEquals(cfg, restored)

        val manifest = cfg.applyToManifest(JSONObject())
        assertEquals("lossless", manifest.getString("mode"))
        assertEquals(720, manifest.getInt("height"))
        assertEquals("srt", manifest.getString("subtitles"))
        assertEquals("zip", manifest.getString("package"))
    }

    @Test fun `job record parses private release timeline, savings and display names`() {
        val events = JSONArray()
            .put(JSONObject().put("file", "job").put("stage", "running").put("title", "Season 1"))
            .put(JSONObject().put("file", "file1").put("stage", "downloading").put("percent", 50.0))
            .put(
                JSONObject().put("file", "file1-1").put("stage", "done")
                    .put("asset_name", "file1-1.mkv")
                    .put("srt_asset", "file1-1.srt")
                    .put("display_name", "Episode 01.mkv")
                    .put("original_bytes", 1000L)
                    .put("final_bytes", 250L)
                    .put("reduction_pct", 75.0),
            )
            .put(JSONObject().put("file", "job").put("stage", "done").put("failed_count", 0))
        val release = JSONObject()
            .put("id", 55L)
            .put("body", events.toString())
            .put(
                "assets",
                JSONArray()
                    .put(JSONObject().put("id", 1L).put("name", "file1-1.mkv").put("size", 250L).put("state", "uploaded"))
                    .put(JSONObject().put("id", 2L).put("name", "file1-1.srt").put("size", 80L).put("state", "uploaded"))
                    .put(JSONObject().put("id", 3L).put("name", "outputs.zip").put("size", 400L).put("state", "uploaded")),
            )
        val rec = JobRecord(jobId = "abc").withRelease(release)
        assertTrue(rec.isComplete)
        assertEquals("Season 1", rec.displayTitle)
        assertEquals(1, rec.files.size) // parent `file1` collapsed into `file1-1`
        assertEquals("Episode 01.mkv", rec.displayNameForAsset("file1-1.mkv"))
        assertEquals("Episode 01.srt", rec.displayNameForAsset("file1-1.srt"))
        assertEquals("Season 1.zip", rec.displayNameForAsset("outputs.zip"))
        assertEquals(75.0, rec.totalReductionPct!!, 0.01)
        assertEquals(2, rec.outputAssets.size)
        assertNotNull(rec.zipAsset)
    }

    @Test fun `formatters handle bytes, eta, savings and source validation`() {
        assertEquals("1.0 MB", ActionsFormat.formatBytes(1_048_576L))
        assertEquals("1.00 GB", ActionsFormat.formatBytes(1_073_741_824L))
        assertEquals("1h 2m", ActionsFormat.formatEta(3720))
        assertEquals("42.5% saved", ActionsFormat.formatSavings(42.5))
        assertEquals("12.0% larger", ActionsFormat.formatSavings(-12.0))
        assertTrue(ActionsFormat.isValidSource("https://example.com/v.mp4"))
        assertTrue(ActionsFormat.isValidSource("magnet:?xt=urn:btih:abcdef"))
        assertFalse(ActionsFormat.isValidSource("file:///etc/passwd"))
        assertFalse(ActionsFormat.isValidSource("not a url"))
    }

    @Test fun `job record tracks handover generation, lease, needs_attention, split packages and uuid ids`() {
        val uuid = ActionsFormat.generateJobId()
        assertTrue(ActionsDefaults.UUID_TAG_REGEX.matches("job-$uuid"))
        val compactCfg = JobConfig(mode = CompressionMode.Compact, targetHeight = 480, downloadOnly = true)
        assertEquals("compact", compactCfg.applyToManifest(JSONObject()).getString("mode"))

        val state = JSONObject()
            .put("run_id", 9001L)
            .put("handover_generation", 2)
            .put("lease_owner", "runner-2")
            .put("last_heartbeat", 1700000100.0)
            .put("status", "needs_attention")
            .put("reason", "Handover failed after 3 attempts")
        val rec = JobRecord(
            jobId = uuid,
            assets = listOf(
                ReleaseAsset(1L, "file1-1.mkv.manifest.json", 512L, "uploaded"),
                ReleaseAsset(2L, "file1-1.mkv.part001", 1000L, "uploaded"),
                ReleaseAsset(3L, "file1-1.mkv.part002", 500L, "uploaded"),
            ),
        ).withState(state)
        assertTrue(rec.isNeedsAttention)
        assertEquals(2, rec.effectiveGeneration)
        assertEquals("runner-2", rec.leaseOwner)
        assertEquals(9001L, rec.runId)
        assertEquals(1, rec.splitPackages.size)
        assertTrue(rec.splitPackages.first().isComplete)
        assertEquals(1500L, rec.splitPackages.first().totalBytes)
    }
}
