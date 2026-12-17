package com.motionsalt.downscaler

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.motionsalt.core.FileProgress
import com.motionsalt.core.JobConfig
import com.motionsalt.core.JobRecord
import com.motionsalt.core.ReleaseAsset
import com.motionsalt.core.SplitManifest
import com.motionsalt.core.SplitPart
import com.motionsalt.core.SplitStorage
import com.motionsalt.downscaler.dl.Destinations
import java.io.File
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NoZipIndividualDeliveryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `job config never emits zip packaging even if legacy json has zip true`() {
        val legacyJson = JSONObject().put("mode", "balanced").put("zip", true).toString()
        val cfg = JobConfig.fromJsonString(legacyJson)
        val manifest = cfg.applyToManifest(JSONObject())
        assertFalse("Manifest must never contain package=zip", manifest.has("package"))
        assertFalse("Serialized config must not contain zip", JSONObject(cfg.toJsonString()).has("zip"))
    }

    @Test
    fun `videos and external srt preserve folder paths and outputs zip is ignored`() {
        val events = JSONArray()
            .put(JSONObject().put("file", "job").put("stage", "done").put("failed_count", 0))
            .put(
                JSONObject().put("file", "file1-1").put("stage", "done")
                    .put("asset_name", "file1-1.mkv")
                    .put("srt_asset", "file1-1.srt")
                    .put("display_name", "Show/Season 01/Episode 01.mkv"),
            )
        val release = JSONObject()
            .put("id", 77L)
            .put("body", events.toString())
            .put(
                "assets",
                JSONArray()
                    .put(JSONObject().put("id", 10L).put("name", "file1-1.mkv").put("size", 200L).put("state", "uploaded"))
                    .put(JSONObject().put("id", 11L).put("name", "file1-1.srt").put("size", 40L).put("state", "uploaded"))
                    .put(JSONObject().put("id", 12L).put("name", "outputs.zip").put("size", 250L).put("state", "uploaded")),
            )
        val job = JobRecord(jobId = "j-r5").withRelease(release)
        assertEquals(listOf("file1-1.mkv", "file1-1.srt"), job.outputAssets.map { it.name })
        assertEquals("Show/Season 01/Episode 01.mkv", job.savePathForAsset("file1-1.mkv"))
        assertEquals("Show/Season 01/Episode 01.srt", job.savePathForAsset("file1-1.srt"))
        assertEquals("Episode 01.mkv", job.displayNameForAsset("file1-1.mkv"))
        assertEquals("Episode 01.srt", job.displayNameForAsset("file1-1.srt"))
        assertEquals(11L, job.subtitleAssetFor("file1-1.mkv")?.id)
    }

    @Test
    fun `split single video reassembles transparently and destinations preserve subfolders`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val pDir = tmp.newFolder("split")
        val part1 = byteArrayOf(1, 2, 3, 4, 5)
        val part2 = byteArrayOf(6, 7, 8, 9)
        File(pDir, "movie.mkv.part001").writeBytes(part1)
        File(pDir, "movie.mkv.part002").writeBytes(part2)
        val full = part1 + part2
        fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
        val manifest = SplitManifest(
            version = 1,
            originalName = "Movie.mkv",
            totalBytes = full.size.toLong(),
            totalSha256 = sha(full),
            partSizeBytes = 5L,
            parts = listOf(
                SplitPart(1, "movie.mkv.part001", part1.size.toLong(), sha(part1)),
                SplitPart(2, "movie.mkv.part002", part2.size.toLong(), sha(part2)),
            ),
        )
        val out = File(tmp.newFolder("out"), "Movie.mkv")
        SplitStorage.reassembleParts(manifest, pDir, out, removeParts = true)
        assertArrayEquals(full, out.readBytes())
        assertFalse(File(pDir, "movie.mkv.part001").exists())

        val fallback = Destinations.createFallbackAppFile(ctx, "Series/S01/Ep01.srt")
        val savedFile = File(fallback.path!!)
        assertTrue(savedFile.parentFile!!.absolutePath.endsWith("downloads/Series/S01"))
    }
}
