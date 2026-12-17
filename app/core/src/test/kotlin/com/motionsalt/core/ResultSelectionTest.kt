package com.motionsalt.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResultSelectionTest {

    @Test
    fun `buildSelectableResults pairs companion subtitles in list order and computes counts and sizes`() {
        val releaseJson = JSONObject()
            .put("id", 77L)
            .put(
                "body",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("file", "file1")
                            .put("stage", "done")
                            .put("display_name", "Season 1/Ep 01.mkv")
                            .put("asset_name", "file1.mkv")
                            .put("srt_asset", "file1.srt"),
                    )
                    .put(
                        JSONObject()
                            .put("file", "file2")
                            .put("stage", "done")
                            .put("display_name", "Season 1/Ep 02.mkv")
                            .put("asset_name", "file2.mkv")
                            .put("srt_asset", "file2.srt"),
                    )
                    .put(
                        JSONObject()
                            .put("file", "file3")
                            .put("stage", "done")
                            .put("display_name", "Special.mkv")
                            .put("manifest_asset", "file3.mkv.manifest.json")
                            .put("part_assets", JSONArray().put("file3.mkv.part001").put("file3.mkv.part002")),
                    ),
            )
            .put(
                "assets",
                JSONArray()
                    .put(JSONObject().put("id", 10L).put("name", "file1.mkv").put("size", 1000L).put("state", "uploaded"))
                    .put(JSONObject().put("id", 11L).put("name", "file1.srt").put("size", 100L).put("state", "uploaded"))
                    .put(JSONObject().put("id", 20L).put("name", "file2.mkv").put("size", 2000L).put("state", "uploaded"))
                    .put(JSONObject().put("id", 21L).put("name", "file2.srt").put("size", 200L).put("state", "uploaded"))
                    .put(JSONObject().put("id", 30L).put("name", "file3.mkv.manifest.json").put("size", 300L).put("state", "uploaded"))
                    .put(JSONObject().put("id", 31L).put("name", "file3.mkv.part001").put("size", 1500L).put("state", "uploaded"))
                    .put(JSONObject().put("id", 32L).put("name", "file3.mkv.part002").put("size", 1500L).put("state", "uploaded")),
            )
        val job = JobRecord(jobId = "j-sel").withRelease(releaseJson)
        val results = JobResultSelectionState.buildSelectableResults(job)
        assertEquals(3, results.size)
        assertEquals(listOf("asset:10", "asset:20", "split:file3.mkv"), results.map { it.key })
        assertEquals(11L, results[0].subtitleAsset?.id)
        assertEquals(1100L, results[0].totalBytes)
        assertEquals("Season 1/Ep 01.mkv", results[0].savePath)
        assertEquals(21L, results[1].subtitleAsset?.id)
        assertEquals(2200L, results[1].totalBytes)
        assertTrue(results[2].target is ResultTarget.SplitVideo)
        assertEquals(3000L, results[2].totalBytes)

        var sel = JobResultSelectionState(items = results)
        assertTrue(sel.noneSelected)
        assertEquals(0, sel.selectedCount)
        assertEquals(0L, sel.selectedBytes)

        sel = sel.toggle("asset:10").toggle("split:file3.mkv")
        assertEquals(2, sel.selectedCount)
        assertEquals(4100L, sel.selectedBytes)
        assertFalse(sel.allSelected)

        sel = sel.selectAll()
        assertTrue(sel.allSelected)
        assertEquals(3, sel.selectedCount)
        assertEquals(6300L, sel.selectedBytes)

        sel = sel.deselectAll()
        assertTrue(sel.noneSelected)
        assertEquals(0, sel.selectedCount)
        assertEquals(0L, sel.selectedBytes)
    }
}
