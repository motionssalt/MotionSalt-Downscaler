package com.motionsalt.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Q5ModelsTest {
    @Test
    fun `serializes Q5 JobConfigRequest including AI subtitle defaults and custom options`() {
        val req = JobConfigRequest(
            batchId = "batch-1",
            downscaleEnabled = true,
            targetHeight = "480p",
            preset = "fast",
            crf = 21,
            useNvenc = true,
            outputFormat = "mkv",
            aiSubtitles = AiSubtitleRequest(
                mode = "missing_only",
                model = "medium",
                language = "ja",
                outputMode = "embed_mkv",
            ),
        )
        val json = req.toJson()
        assertEquals("batch-1", json.getString("batch_id"))
        assertEquals("480p", json.getString("target_height"))
        assertEquals(21, json.getInt("crf"))
        assertTrue(json.getBoolean("use_nvenc"))
        val ai = json.getJSONObject("ai_subtitles")
        assertEquals("missing_only", ai.getString("mode"))
        assertEquals("medium", ai.getString("model"))
        assertEquals("ja", ai.getString("language"))
        assertEquals("embed_mkv", ai.getString("output_mode"))
    }

    @Test
    fun `parses Q5 job with FFprobe verification diffs, DTS fallback, AI subtitle metadata, and partial failure`() {
        val raw = JSONObject("""
            {
              "id": "job-42",
              "state": "completed",
              "title": "2 video(s) · 480p · AI subs (missing_only)",
              "current_file": "Ep02.mkv",
              "progress": {"pct": 100.0, "elapsed_s": 14.2},
              "counts": {"done": 1, "total": 2, "failed": 1, "remaining": 0},
              "summary": {"total_source_bytes": 120000000, "total_output_bytes": 42000000},
              "results": [
                {
                  "status": "ok",
                  "item_id": "v1",
                  "source_filename": "Ep01.mkv",
                  "output_filename": "Ep01.mkv",
                  "output_rel_path": "Ep01.mkv",
                  "downscaled": true,
                  "container_fallback_reason": "Audio codec (dts) cannot be muxed into MP4; kept MKV container.",
                  "verification": {
                    "verified": true,
                    "source_resolution": "1920x1080",
                    "output_resolution": "854x480",
                    "source_size_bytes": 80000000,
                    "output_size_bytes": 42000000,
                    "audio_preserved": true,
                    "subtitles_preserved": true,
                    "chapters_preserved": true,
                    "attachments_preserved": true,
                    "differences": ["Resolution 1920x1080 -> 854x480", "Added 1 AI-generated subtitle stream"]
                  },
                  "ai_subtitle": {
                    "skipped": false,
                    "filename": "Ep01.srt",
                    "language": "ja",
                    "language_name": "Japanese",
                    "cues": 124,
                    "model": "medium",
                    "device": "cuda"
                  }
                },
                {
                  "status": "failed",
                  "item_id": "v2",
                  "source_filename": "Ep02_corrupt.mkv",
                  "error": "FFmpeg failed (1): Invalid data found"
                }
              ]
            }
        """.trimIndent())

        val parsed = Job.parse(raw)
        assertEquals("completed", parsed.state)
        assertEquals(1, parsed.doneCount)
        assertEquals(1, parsed.failedCount)
        assertEquals(0, parsed.remainingCount)
        assertEquals(120000000L, parsed.sourceTotalBytes)
        assertEquals(42000000L, parsed.outputTotalBytes)
        assertEquals(2, parsed.results.size)

        val ok = parsed.results[0]
        assertTrue(ok.verification!!.verified)
        assertTrue(ok.verification!!.audioPreserved)
        assertTrue(ok.verification!!.attachmentsPreserved)
        assertEquals(2, ok.verification!!.differences.size)
        assertEquals("Japanese", ok.aiSubtitle!!.languageName)
        assertEquals(124, ok.aiSubtitle!!.cues)
        assertFalse(ok.aiSubtitle!!.skipped)

        val fail = parsed.results[1]
        assertEquals("failed", fail.status)
        assertTrue(fail.error!!.contains("Invalid data"))

        val roundTrip = Job.parse(parsed.toJson())
        assertEquals(2, roundTrip.results.size)
        assertEquals("Ep01.mkv", roundTrip.results[0].outputFilename)
    }
}
