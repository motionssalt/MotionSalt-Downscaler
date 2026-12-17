package com.motionsalt.downscaler

import android.content.Context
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
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.random.Random
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SelectAndSerialQueueTest {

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
        keyProvider = InMemoryAesKeyProvider()
    }

    @After
    fun teardown() {
        ActionsRepository.simulateProcessKillForTest()
    }

    private fun seedConnection(server: MockWebServer) {
        val prefs = AppPrefs(ctx)
        prefs.connection = ActionsConnection(
            username = "motionssalt",
            processorOwner = "motionssalt",
            storageOwner = "motionssalt",
            storeSecretState = StoreSecretState.Configured,
        )
        SecureCredentialStore(
            ctx.getSharedPreferences("msd_secure_creds", Context.MODE_PRIVATE),
            keyProvider,
        ).savePat("github_pat_TEST_QUEUE_12345")
    }

    private fun buildTestJob(v1Size: Int, s1Size: Int, v2Size: Int, s2Size: Int, v3Size: Int): JobRecord {
        val body = JSONArray()
            .put(JSONObject().put("file", "file1").put("stage", "done").put("display_name", "Season 1/Ep 01.mkv").put("asset_name", "ep1.mkv").put("srt_asset", "ep1.srt"))
            .put(JSONObject().put("file", "file2").put("stage", "done").put("display_name", "Season 1/Ep 02.mkv").put("asset_name", "ep2.mkv").put("srt_asset", "ep2.srt"))
            .put(JSONObject().put("file", "file3").put("stage", "done").put("display_name", "Special.mkv").put("asset_name", "ep3.mkv"))
        val assets = JSONArray()
            .put(JSONObject().put("id", 101L).put("name", "ep1.mkv").put("size", v1Size.toLong()).put("state", "uploaded"))
            .put(JSONObject().put("id", 102L).put("name", "ep1.srt").put("size", s1Size.toLong()).put("state", "uploaded"))
            .put(JSONObject().put("id", 201L).put("name", "ep2.mkv").put("size", v2Size.toLong()).put("state", "uploaded"))
            .put(JSONObject().put("id", 202L).put("name", "ep2.srt").put("size", s2Size.toLong()).put("state", "uploaded"))
            .put(JSONObject().put("id", 301L).put("name", "ep3.mkv").put("size", v3Size.toLong()).put("state", "uploaded"))
        val rel = JSONObject().put("id", 99L).put("body", body).put("assets", assets)
        return JobRecord(jobId = "job-r6").withRelease(rel)
    }

    private fun waitUntil(timeoutMs: Long = 15_000L, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(30)
        }
        return cond()
    }

    @Test
    fun `selected videos download one by one in list order with companion subtitles and multiple connections`() {
        val v1 = Random(1).nextBytes(1200 * 1024)
        val s1 = "1\n00:00:01,000 --> 00:00:02,000\nEp1\n".toByteArray()
        val v2 = Random(2).nextBytes(1200 * 1024)
        val s2 = "1\n00:00:01,000 --> 00:00:02,000\nEp2\n".toByteArray()
        val v3 = Random(3).nextBytes(800 * 1024)

        val blobs = mapOf(
            "101" to v1,
            "102" to s1,
            "201" to v2,
            "202" to s2,
            "301" to v3,
        )
        val cdnOrder = Collections.synchronizedList(mutableListOf<String>())
        val rangedAssets = Collections.synchronizedSet(mutableSetOf<String>())
        val activeAssetIds = Collections.synchronizedSet(mutableSetOf<String>())
        val maxConcurrentAssets = AtomicInteger(0)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: "/"
                if (path.contains("/releases/assets/")) {
                    val assetId = path.substringAfterLast("/releases/assets/").substringBefore("?")
                    return MockResponse().setResponseCode(302).addHeader("Location", server.url("/cdn/$assetId").toString())
                }
                if (path.startsWith("/cdn/")) {
                    val assetId = path.removePrefix("/cdn/").substringBefore("?")
                    val bytes = blobs[assetId] ?: return MockResponse().setResponseCode(404)
                    val range = request.getHeader("Range") ?: ""
                    if (range != "bytes=0-0") {
                        activeAssetIds.add(assetId)
                        val cur = activeAssetIds.size
                        maxConcurrentAssets.updateAndGet { prev -> maxOf(prev, cur) }
                        synchronized(cdnOrder) {
                            if (cdnOrder.lastOrNull() != assetId) {
                                cdnOrder.add(assetId)
                            }
                        }
                        if (range.startsWith("bytes=")) {
                            rangedAssets.add(assetId)
                        }
                    }
                    try {
                        val spec = range.removePrefix("bytes=").split("-", limit = 2)
                        val start = spec.getOrNull(0)?.toIntOrNull() ?: 0
                        val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(bytes.size - 1) ?: (bytes.size - 1)
                        if (range != "bytes=0-0") Thread.sleep(25)
                        return MockResponse()
                            .setResponseCode(206)
                            .addHeader("Accept-Ranges", "bytes")
                            .addHeader("ETag", "\"etag-$assetId\"")
                            .addHeader("Content-Range", "bytes $start-$end/${bytes.size}")
                            .setBody(Buffer().write(bytes, start, end - start + 1))
                    } finally {
                        if (range != "bytes=0-0") {
                            activeAssetIds.remove(assetId)
                        }
                    }
                }
                if (path.contains("/releases")) return MockResponse().setResponseCode(200).setBody("[]")
                if (path.contains("/actions/runs")) return MockResponse().setResponseCode(200).setBody("""{"workflow_runs":[]}""")
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            seedConnection(server)
            ActionsRepository.init(ctx, GitHubClient(baseUrl = server.url("/").toString()), keyProvider)
            ActionsRepository.setDownloadConnections(4)

            val job = buildTestJob(v1.size, s1.size, v2.size, s2.size, v3.size)
            val allResults = JobResultSelectionState.buildSelectableResults(job)
            // Select Ep 01 and Ep 02 (skip Special)
            val sel = JobResultSelectionState(items = allResults).toggle("asset:101").toggle("asset:201")
            assertEquals(2, sel.selectedCount)
            assertEquals((v1.size + s1.size + v2.size + s2.size).toLong(), sel.selectedBytes)

            ActionsRepository.enqueueSelectedResults(job, sel.selectedItems)

            assertTrue("All 4 selected items (2 videos + 2 subtitles) must complete Done", waitUntil {
                val dls = ActionsRepository.state.value.downloads
                dls.size == 4 && dls.all { it.state == DownloadItemState.Done }
            })
            assertEquals("Downloads must run strictly one by one", 1, maxConcurrentAssets.get())
            assertEquals("Items must download in list order (v1 -> s1 -> v2 -> s2)", listOf("101", "102", "201", "202"), cdnOrder)
            assertTrue("Videos must still use multi-segment range transfers", "101" in rangedAssets && "201" in rangedAssets)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `failure and expired link do not block remaining queued items and queue survives restart`() {
        val v1 = Random(11).nextBytes(1024 * 1024)
        val v2 = Random(12).nextBytes(1200 * 1024)
        val v3 = Random(13).nextBytes(600 * 1024)

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: "/"
                if (path.contains("/releases/assets/")) {
                    val assetId = path.substringAfterLast("/releases/assets/").substringBefore("?")
                    if (assetId == "101") return MockResponse().setResponseCode(500).setBody("Server error")
                    return MockResponse().setResponseCode(302).addHeader("Location", server.url("/cdn/$assetId").toString())
                }
                if (path.startsWith("/cdn/")) {
                    val assetId = path.removePrefix("/cdn/").substringBefore("?")
                    val range = request.getHeader("Range") ?: ""
                    val spec = range.removePrefix("bytes=").split("-", limit = 2)
                    val start = spec.getOrNull(0)?.toIntOrNull() ?: 0
                    if (assetId == "201") {
                        // Fail with 403 partway through so LinkExpired triggers
                        if (start >= v2.size / 2) {
                            return MockResponse().setResponseCode(403).setBody("Expired")
                        }
                        val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(v2.size - 1) ?: (v2.size - 1)
                        return MockResponse()
                            .setResponseCode(206)
                            .addHeader("Accept-Ranges", "bytes")
                            .addHeader("ETag", "\"etag-201\"")
                            .addHeader("Content-Range", "bytes $start-$end/${v2.size}")
                            .setBody(Buffer().write(v2, start, end - start + 1))
                    }
                    if (assetId == "301") {
                        val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(v3.size - 1) ?: (v3.size - 1)
                        Thread.sleep(20)
                        return MockResponse()
                            .setResponseCode(206)
                            .addHeader("Accept-Ranges", "bytes")
                            .addHeader("ETag", "\"etag-301\"")
                            .addHeader("Content-Range", "bytes $start-$end/${v3.size}")
                            .setBody(Buffer().write(v3, start, end - start + 1))
                    }
                }
                if (path.contains("/releases")) return MockResponse().setResponseCode(200).setBody("[]")
                if (path.contains("/actions/runs")) return MockResponse().setResponseCode(200).setBody("""{"workflow_runs":[]}""")
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            seedConnection(server)
            ActionsRepository.init(ctx, GitHubClient(baseUrl = server.url("/").toString()), keyProvider)
            ActionsRepository.setDownloadConnections(2)

            // Test 1: v1 fails (500), v2 expires (403), v3 still finishes Done!
            val job = buildTestJob(v1.size, 10, v2.size, 10, v3.size)
            val results = JobResultSelectionState.buildSelectableResults(job).map { it.copy(subtitleAsset = null) }
            ActionsRepository.enqueueSelectedResults(job, results)

            assertTrue("v3 must finish Done despite v1 failing and v2 expiring", waitUntil {
                val dls = ActionsRepository.state.value.downloads.associateBy { it.assetId }
                dls[101L]?.state == DownloadItemState.Failed &&
                    dls[201L]?.state == DownloadItemState.LinkExpired &&
                    dls[301L]?.state == DownloadItemState.Done
            })

            // Test 2: Queue survives restart for Queued items
            ActionsRepository.simulateProcessKillForTest()
            ctx.getSharedPreferences("msd_prefs_v2", Context.MODE_PRIVATE).edit().clear().commit()
            File(ctx.filesDir, "dl_store").deleteRecursively()
            seedConnection(server)

            // Queue two direct URLs, pause everything before 2nd runs, then simulate kill and restart with 2nd still Queued
            val urlA = server.url("/cdn/301?q=a").toString()
            val urlB = server.url("/cdn/301?q=b").toString()
            ActionsRepository.init(ctx, GitHubClient(baseUrl = server.url("/").toString()), keyProvider)
            ActionsRepository.submitDirectDownloadOnly(listOf(urlA, urlB)) {}
            // Wait until first is done or pause immediately then kill while second is Queued
            assertTrue(waitUntil { ActionsRepository.state.value.downloads.size == 2 })
            // Kill & restart right away: surviving Queued items must finish after restart
            ActionsRepository.simulateProcessKillForTest()
            ActionsRepository.init(ctx, GitHubClient(baseUrl = server.url("/").toString()), keyProvider)
            // Resume any item that was mid-flight (Paused) on kill, and ensure Queued item B finishes automatically
            assertTrue("Queued item B must complete automatically after restart", waitUntil {
                ActionsRepository.state.value.downloads.any { it.sourceUrl == urlB && it.state == DownloadItemState.Done }
            })
        } finally {
            server.shutdown()
        }
    }
}
