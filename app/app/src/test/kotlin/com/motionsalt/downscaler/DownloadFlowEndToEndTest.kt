package com.motionsalt.downscaler

import android.content.Context
import android.net.Uri
import android.os.Looper
import com.motionsalt.core.ActionsConnection
import com.motionsalt.core.DownloadItemState
import com.motionsalt.core.GitHubClient
import com.motionsalt.core.JobRecord
import com.motionsalt.core.JobResultSelectionState
import com.motionsalt.core.StoreSecretState
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.data.AppPrefs
import com.motionsalt.downscaler.data.KeyProvider
import com.motionsalt.downscaler.data.SecureCredentialStore
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.random.Random
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DownloadFlowEndToEndTest {

    private class InMemoryAesKeyProvider : KeyProvider {
        private var key: SecretKey? = null
        override fun getOrCreateKey(): SecretKey {
            key?.let { return it }
            val gen = KeyGenerator.getInstance("AES")
            gen.init(256)
            return gen.generateKey().also { key = it }
        }
        override fun deleteKey() { key = null }
    }

    private lateinit var ctx: Context
    private lateinit var keyProvider: KeyProvider

    @Before
    fun setup() {
        ctx = RuntimeEnvironment.getApplication()
        ActionsRepository.simulateProcessKillForTest()
        ctx.getSharedPreferences("msd_prefs_v2", Context.MODE_PRIVATE).edit().clear().commit()
        ctx.getSharedPreferences("msd_secure_creds", Context.MODE_PRIVATE).edit().clear().commit()
        File(ctx.filesDir, "dl_store").deleteRecursively()
        File(ctx.filesDir, "downloads").deleteRecursively()
        ctx.getExternalFilesDir(null)?.let { File(it, "downloads").deleteRecursively() }
        keyProvider = InMemoryAesKeyProvider()
    }

    @After
    fun teardown() {
        ActionsRepository.simulateProcessKillForTest()
    }

    private fun seedConnection() {
        AppPrefs(ctx).connection = ActionsConnection(
            username = "motionssalt",
            processorOwner = "motionssalt",
            storageOwner = "motionssalt",
            storeSecretState = StoreSecretState.Configured,
        )
        SecureCredentialStore(
            ctx.getSharedPreferences("msd_secure_creds", Context.MODE_PRIVATE),
            keyProvider,
        ).savePat("github_pat_TEST_E2E_12345")
    }

    private fun waitUntil(timeoutMs: Long = 30_000L, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return true
            Thread.sleep(25)
        }
        return cond()
    }

    private fun awaitMainLatch(latch: CountDownLatch, timeoutMs: Long = 8_000L): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (latch.count > 0 && System.currentTimeMillis() < end) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        return latch.count == 0L
    }

    @Test
    fun `end to end multi video selection survives pause, network drop, expired link and app kill byte-identically`() {
        val v1Bytes = Random(101).nextBytes(1600 * 1024)
        val s1Bytes = "1\n00:00:00,000 --> 00:00:01,000\nVideo 1\n".toByteArray()
        val v2Bytes = Random(202).nextBytes(1400 * 1024)
        val s2Bytes = "1\n00:00:00,000 --> 00:00:01,000\nVideo 2\n".toByteArray()
        val v3Bytes = Random(303).nextBytes(1600 * 1024)
        val s3Bytes = "1\n00:00:00,000 --> 00:00:01,000\nVideo 3\n".toByteArray()

        val v1Slow = AtomicBoolean(true)
        val v2DropNetwork = AtomicBoolean(true)
        val v3Expired = AtomicBoolean(true)
        val v3FreshSlow = AtomicBoolean(true)

        val blobs = mapOf(
            "101" to v1Bytes,
            "102" to s1Bytes,
            "201" to v2Bytes,
            "202" to s2Bytes,
            "301" to v3Bytes,
            "399" to v3Bytes, // fresh replacement asset for v3
            "302" to s3Bytes,
        )

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: "/"
                if (path.contains("/releases/assets/")) {
                    val id = path.substringAfterLast("/releases/assets/").substringBefore("?")
                    if (id == "301" && v3Expired.get()) {
                        // Allow initial probe/first chunk, expire once >= 1 segment downloaded
                        return MockResponse().setResponseCode(302).addHeader("Location", server.url("/cdn/$id").toString())
                    }
                    return MockResponse().setResponseCode(302).addHeader("Location", server.url("/cdn/$id").toString())
                }
                if (path.startsWith("/cdn/")) {
                    val id = path.removePrefix("/cdn/").substringBefore("?")
                    val bytes = blobs[id] ?: return MockResponse().setResponseCode(404)
                    val range = request.getHeader("Range") ?: ""
                    val spec = range.removePrefix("bytes=").split("-", limit = 2)
                    val start = spec.getOrNull(0)?.toIntOrNull() ?: 0
                    val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(bytes.size - 1) ?: (bytes.size - 1)

                    if (id == "201" && v2DropNetwork.get() && start >= bytes.size / 3) {
                        return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    }
                    if (id == "301" && v3Expired.get() && start >= bytes.size / 3) {
                        return MockResponse().setResponseCode(403).setBody("Expired SAS token")
                    }
                    val resp = MockResponse()
                        .setResponseCode(206)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("ETag", "\"etag-e2e-${if (id == "399") "301" else id}\"")
                        .addHeader("Content-Range", "bytes $start-$end/${bytes.size}")
                        .setBody(Buffer().write(bytes, start, end - start + 1))
                    if (id == "101" && v1Slow.get() && start > 0) {
                        resp.throttleBody(32L * 1024L, 120L, TimeUnit.MILLISECONDS)
                    }
                    if (id == "399" && v3FreshSlow.get() && start > 0) {
                        resp.throttleBody(32L * 1024L, 150L, TimeUnit.MILLISECONDS)
                    }
                    return resp
                }
                if (path.contains("/releases")) return MockResponse().setResponseCode(200).setBody("[]")
                if (path.contains("/actions/runs")) return MockResponse().setResponseCode(200).setBody("""{"workflow_runs":[]}""")
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            seedConnection()
            val ghClient = GitHubClient(baseUrl = server.url("/").toString())
            ActionsRepository.init(ctx, ghClient, keyProvider)
            ActionsRepository.setDownloadConnections(4)

            val relJson = JSONObject()
                .put("id", 500L)
                .put(
                    "body",
                    JSONArray()
                        .put(JSONObject().put("file", "file1").put("stage", "done").put("display_name", "Season 1/Ep 01.mkv").put("asset_name", "ep1.mkv").put("srt_asset", "ep1.srt"))
                        .put(JSONObject().put("file", "file2").put("stage", "done").put("display_name", "Season 1/Ep 02.mkv").put("asset_name", "ep2.mkv").put("srt_asset", "ep2.srt"))
                        .put(JSONObject().put("file", "file3").put("stage", "done").put("display_name", "Season 1/Ep 03.mkv").put("asset_name", "ep3.mkv").put("srt_asset", "ep3.srt")),
                )
                .put(
                    "assets",
                    JSONArray()
                        .put(JSONObject().put("id", 101L).put("name", "ep1.mkv").put("size", v1Bytes.size.toLong()).put("state", "uploaded"))
                        .put(JSONObject().put("id", 102L).put("name", "ep1.srt").put("size", s1Bytes.size.toLong()).put("state", "uploaded"))
                        .put(JSONObject().put("id", 201L).put("name", "ep2.mkv").put("size", v2Bytes.size.toLong()).put("state", "uploaded"))
                        .put(JSONObject().put("id", 202L).put("name", "ep2.srt").put("size", s2Bytes.size.toLong()).put("state", "uploaded"))
                        .put(JSONObject().put("id", 301L).put("name", "ep3.mkv").put("size", v3Bytes.size.toLong()).put("state", "uploaded"))
                        .put(JSONObject().put("id", 302L).put("name", "ep3.srt").put("size", s3Bytes.size.toLong()).put("state", "uploaded")),
                )
            val job = JobRecord(jobId = "job-e2e").withRelease(relJson)
            val results = JobResultSelectionState.buildSelectableResults(job)
            val selection = JobResultSelectionState(items = results).selectAll()
            assertEquals(3, selection.selectedCount)

            // 1. Enqueue all 3 videos + subtitles
            ActionsRepository.enqueueSelectedResults(job, selection.selectedItems)
            val v1Id = "job-e2e:101"
            val v2Id = "job-e2e:201"
            val v3Id = "job-e2e:301"

            // Wait until v1 is actively downloading with segment map populated
            assertTrue("v1 should be Downloading with segments", waitUntil {
                val item = ActionsRepository.state.value.downloads.firstOrNull { it.id == v1Id }
                item != null && item.state == DownloadItemState.Downloading && item.segments.isNotEmpty() && item.downloadedBytes > 0L
            })

            // 2. Fault 1: Pause queue mid-download of v1, verify partial kept, then resume
            ActionsRepository.pauseAllDownloads()
            assertTrue("v1 should enter Paused keeping bytes", waitUntil {
                val item = ActionsRepository.state.value.downloads.firstOrNull { it.id == v1Id }
                item?.state == DownloadItemState.Paused && item.downloadedBytes > 0L && item.segments.isNotEmpty()
            })
            v1Slow.set(false)
            ActionsRepository.resumeAllDownloads()
            assertTrue(
                "v1 and s1 should finish Done; states=" + ActionsRepository.state.value.downloads.map { "${it.id}:${it.state}:${it.error}" },
                waitUntil {
                    val dls = ActionsRepository.state.value.downloads.associateBy { it.id }
                    dls[v1Id]?.state == DownloadItemState.Done && dls["job-e2e:102"]?.state == DownloadItemState.Done
                },
            )

            // 3. Fault 2: Network drop on v2 -> WaitingForNetwork, then network returns -> Done
            assertTrue("v2 should enter WaitingForNetwork on socket drop", waitUntil {
                ActionsRepository.state.value.downloads.firstOrNull { it.id == v2Id }?.state == DownloadItemState.WaitingForNetwork
            })
            v2DropNetwork.set(false)
            ActionsRepository.resumeWaitingForNetwork()
            assertTrue("v2 and s2 should finish Done after network returns", waitUntil {
                val dls = ActionsRepository.state.value.downloads.associateBy { it.id }
                dls[v2Id]?.state == DownloadItemState.Done && dls["job-e2e:202"]?.state == DownloadItemState.Done
            })

            // 4. Fault 3: Link expiry on v3 -> LinkExpired, then Update link with fresh matching asset
            assertTrue("v3 should enter LinkExpired on 403", waitUntil {
                val item = ActionsRepository.state.value.downloads.firstOrNull { it.id == v3Id }
                item?.state == DownloadItemState.LinkExpired && item.needsUserLinkUpdate && item.downloadedBytes > 0L
            })
            val freshAsset = com.motionsalt.core.ReleaseAsset(
                id = 399L,
                name = "ep3.mkv",
                sizeBytes = v3Bytes.size.toLong(),
                state = "uploaded",
            )
            val updateLatch = CountDownLatch(1)
            var updateOk = false
            var updateMsg = ""
            ActionsRepository.updateDownloadLinkWithAsset(v3Id, job, freshAsset) { ok, msg ->
                updateOk = ok
                updateMsg = msg
                updateLatch.countDown()
            }
            assertTrue(awaitMainLatch(updateLatch))
            assertTrue("Fresh matching asset update should succeed (msg=$updateMsg)", updateOk)

            // Wait until v3 is actively downloading again, then simulate app kill!
            assertTrue("v3 should resume Downloading after link update", waitUntil {
                val item = ActionsRepository.state.value.downloads.firstOrNull { it.id == v3Id }
                item?.state == DownloadItemState.Downloading && item.downloadedBytes > 0L
            })

            // 5. Fault 4: App kill mid-v3 while s3 is Queued -> restart -> resumeAllDownloads -> all Done & byte-identical
            ActionsRepository.simulateProcessKillForTest()
            v3FreshSlow.set(false)
            ActionsRepository.init(ctx, GitHubClient(baseUrl = server.url("/").toString()), keyProvider)

            val restoredV3 = ActionsRepository.state.value.downloads.firstOrNull { it.id == v3Id }
            assertNotNull("v3 must survive app kill", restoredV3)
            assertEquals(DownloadItemState.Paused, restoredV3!!.state)
            assertTrue("v3 partial bytes must survive app kill", restoredV3.downloadedBytes > 0L)
            assertTrue("v3 segment map must survive app kill", restoredV3.segments.isNotEmpty())

            ActionsRepository.resumeAllDownloads()
            assertTrue("All 6 items (3 videos + 3 subtitles) must complete Done", waitUntil {
                val dls = ActionsRepository.state.value.downloads
                dls.size == 6 && dls.all { it.state == DownloadItemState.Done }
            })

            // Verify every saved file on disk is 100% byte-identical and kept its subfolder path!
            val doneById = ActionsRepository.state.value.downloads.associateBy { it.id }
            fun readSavedBytes(id: String, expectedSuffix: String): ByteArray {
                val dlItem = doneById[id] ?: error("Missing download $id")
                val uriStr = dlItem.savedUri ?: error("Missing savedUri for $id")
                val uri = Uri.parse(uriStr)
                if (uri.scheme == "file") {
                    val file = File(uri.path!!)
                    assertTrue("Expected subfolder suffix $expectedSuffix in ${file.absolutePath}", file.absolutePath.endsWith(expectedSuffix))
                    return file.readBytes()
                }
                return ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Cannot open savedUri $uriStr for $id")
            }
            assertArrayEquals(v1Bytes, readSavedBytes(v1Id, "Season 1/Ep 01.mkv"))
            assertArrayEquals(s1Bytes, readSavedBytes("job-e2e:102", "Season 1/Ep 01.srt"))
            assertArrayEquals(v2Bytes, readSavedBytes(v2Id, "Season 1/Ep 02.mkv"))
            assertArrayEquals(s2Bytes, readSavedBytes("job-e2e:202", "Season 1/Ep 02.srt"))
            assertArrayEquals(v3Bytes, readSavedBytes(v3Id, "Season 1/Ep 03.mkv"))
            assertArrayEquals(s3Bytes, readSavedBytes("job-e2e:302", "Season 1/Ep 03.srt"))
        } finally {
            server.shutdown()
        }
    }
}
