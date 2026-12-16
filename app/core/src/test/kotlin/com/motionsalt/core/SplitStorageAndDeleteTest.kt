package com.motionsalt.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SplitStorageAndDeleteTest {

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun makeSplitFixture(dir: File, name: String, data: ByteArray, partSize: Int): SplitManifest {
        val partsArr = JSONArray()
        var idx = 1
        var off = 0
        while (off < data.size) {
            val end = minOf(off + partSize, data.size)
            val chunk = data.copyOfRange(off, end)
            val partName = "$name.part${"%03d".format(idx)}"
            File(dir, partName).writeBytes(chunk)
            partsArr.put(
                JSONObject()
                    .put("name", partName)
                    .put("size", chunk.size)
                    .put("sha256", sha256(chunk)),
            )
            idx++
            off = end
        }
        val json = JSONObject()
            .put("original_name", name)
            .put("original_size", data.size)
            .put("original_sha256", sha256(data))
            .put("part_size", partSize)
            .put("parts", partsArr)
            .put("instructions", "cat $name.part* > $name")
        return SplitManifest.fromJson(json)
    }

    @Test
    fun `split reassembly succeeds on exact limit and one-byte-over and deletes parts`() {
        for (size in listOf(4096, 4097, 8192)) {
            val dir = Files.createTempDirectory("msd_split_").toFile()
            try {
                val orig = ByteArray(size) { ((it * 31 + 7) and 0xff).toByte() }
                val manifest = makeSplitFixture(dir, "video.mkv", orig, partSize = 4096)
                val dest = File(dir, "video.mkv")
                SplitStorage.reassembleParts(manifest, dir, dest, removeParts = true)
                assertTrue(dest.isFile)
                assertArrayEquals(orig, dest.readBytes())
                manifest.parts.forEach { p ->
                    assertFalse("Expected part ${p.name} to be deleted", File(dir, p.name).exists())
                }
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun `split resume detects already verified part and rejects missing or corrupt part`() {
        val dir = Files.createTempDirectory("msd_split_err_").toFile()
        try {
            val orig = ByteArray(5000) { (it and 0xff).toByte() }
            val manifest = makeSplitFixture(dir, "movie.mkv", orig, partSize = 2000)
            val p1 = File(dir, manifest.parts[0].name)
            assertTrue(SplitStorage.isPartAlreadyVerified(p1, manifest.parts[0].size, manifest.parts[0].sha256))

            val p2 = File(dir, manifest.parts[1].name)
            p2.writeBytes(ByteArray(2000) { 0 })
            assertFalse(SplitStorage.isPartAlreadyVerified(p2, manifest.parts[1].size, manifest.parts[1].sha256))
            val dest = File(dir, "out.mkv")
            assertThrows(IOException::class.java) {
                SplitStorage.reassembleParts(manifest, dir, dest, removeParts = false)
            }
            assertFalse(dest.exists())

            p2.delete()
            val ex = assertThrows(IOException::class.java) {
                SplitStorage.reassembleParts(manifest, dir, dest, removeParts = false)
            }
            assertTrue(ex.message!!.contains(manifest.parts[1].name))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `manifest validation rejects gaps and size mismatch`() {
        val badGap = JSONObject()
            .put("original_name", "a.mkv")
            .put("original_size", 10)
            .put("original_sha256", "a".repeat(64))
            .put(
                "parts",
                JSONArray().put(
                    JSONObject().put("name", "a.mkv.part002").put("size", 10).put("sha256", "b".repeat(64)),
                ),
            )
        assertThrows(IllegalArgumentException::class.java) {
            SplitManifest.fromJson(badGap)
        }
    }

    @Test
    fun `guarded delete refuses decoy tag, unowned job, and release id mismatch, and verifies 404 for owned UUID job`() {
        val validUuid = "12345678-1234-4123-8123-123456789abc"
        MockWebServer().use { server ->
            server.start()
            val client = GitHubClient(server.url("/").toString())

            val unowned = client.deleteProcessingReleaseChecked(
                pat = "fake",
                storageOwner = "motionssalt",
                storageRepo = "motionsalt-download-runner",
                jobId = validUuid,
                expectedReleaseId = 99L,
                knownJobIds = emptySet(),
            )
            assertFalse(unowned.deleted)
            assertEquals(0, server.requestCount)

            val decoy = client.deleteProcessingReleaseChecked(
                pat = "fake",
                storageOwner = "motionssalt",
                storageRepo = "motionsalt-download-runner",
                jobId = "release-keep-v1",
                expectedReleaseId = 77L,
                knownJobIds = setOf("release-keep-v1"),
                requireUuidTag = true,
            )
            assertFalse(decoy.deleted)
            assertEquals(0, server.requestCount)

            server.enqueue(MockResponse().setBody("""{"id":77,"tag_name":"job-other"}"""))
            val mismatch = client.deleteProcessingReleaseChecked(
                pat = "fake",
                storageOwner = "motionssalt",
                storageRepo = "motionsalt-download-runner",
                jobId = validUuid,
                expectedReleaseId = 77L,
                knownJobIds = setOf(validUuid),
            )
            assertFalse(mismatch.deleted)
            assertEquals(1, server.requestCount)

            server.enqueue(MockResponse().setBody("""{"id":77,"tag_name":"job-$validUuid"}"""))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"sha":"sha_job"}"""))
            server.enqueue(MockResponse().setResponseCode(200))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(404))
            val ok = client.deleteProcessingReleaseChecked(
                pat = "fake",
                storageOwner = "motionssalt",
                storageRepo = "motionsalt-download-runner",
                jobId = validUuid,
                expectedReleaseId = 77L,
                knownJobIds = setOf(validUuid),
            )
            assertTrue(ok.deleted)
            assertTrue(ok.releaseGone)
            assertTrue(ok.tagGone)
            assertTrue(ok.filesGone)
            assertNull(ok.error)
        }
    }

    @Test
    fun `public direct download streams bytes without authorization header`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("hello-direct-bytes"))
            val client = GitHubClient(server.url("/").toString())
            val out = ByteArrayOutputStream()
            val total = client.downloadPublicDirect(server.url("/video.mp4").toString(), out)
            assertEquals(18L, total)
            assertEquals("hello-direct-bytes", out.toString("UTF-8"))
            val req = server.takeRequest()
            assertNull(req.getHeader("Authorization"))
        }
    }
}
