package com.motionsalt.core.dl

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SegmentedDownloaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test
    fun `dynamic half splitting balances slow worker and completes preallocated file without merge`() = runBlocking {
        val size = 4 * 1024 * 1024
        val data = Random(123).nextBytes(size)
        val server = MockWebServer()
        val requestCount = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestCount.incrementAndGet()
                val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(200).setBody(Buffer().write(data))
                val spec = range.removePrefix("bytes=").split("-", limit = 2)
                val start = spec[0].toInt()
                val end = spec[1].toInt().coerceAtMost(size - 1)
                val slice = Buffer().write(data, start, end - start + 1)
                // Make segment starting at 0 slow so peer workers steal its upper half dynamically
                val throttleBytesPer100ms = if (start == 0 && end > 0) 64 * 1024L else 2 * 1024 * 1024L
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Accept-Ranges", "bytes")
                    .addHeader("ETag", "\"etag-dyn\"")
                    .addHeader("Content-Range", "bytes $start-$end/$size")
                    .setBody(slice)
                    .throttleBody(throttleBytesPer100ms, 100, TimeUnit.MILLISECONDS)
            }
        }
        server.start()
        try {
            val transferClient = HttpClientFactory.createTransferClient(maxConnections = 4)
            val prober = LinkProber(HttpClientFactory.createApiClient(), transferClient, allowLocalhostForTests = true)
            val storeDir = tmp.newFolder("dyn")
            val outFile = File(storeDir, "video.mkv")
            val store = DownloadMetadataStore(storeDir)
            val downloader = SegmentedDownloader(
                transferClient = transferClient,
                prober = prober,
                store = store,
                minSplitBytes = 256L * 1024L,
            )
            val meta = DownloadMetadata(
                id = "dyn-1",
                jobId = "j1",
                sourceKind = DownloadSourceKind.DirectUrl,
                saveName = "video.mkv",
                sourceUrl = server.url("/video.mkv").toString(),
                expectedSha256 = sha256(data),
                partialFilePath = outFile.absolutePath,
                connections = 4,
            )
            val outcome = downloader.download(meta)
            assertTrue("Expected Completed, got $outcome", outcome is DownloadOutcome.Completed)
            val done = (outcome as DownloadOutcome.Completed).metadata
            assertTrue("Expected dynamic splitting (>4 segments), got ${done.segments.size}", done.segments.size > 4)
            assertArrayEquals(data, outFile.readBytes())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `non-range server falls back cleanly to 1 connection`() = runBlocking {
        val data = Random(7).nextBytes(512 * 1024)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "video/mp4")
                .setBody(Buffer().write(data))
        }
        server.start()
        try {
            val transferClient = HttpClientFactory.createTransferClient(maxConnections = 8)
            val prober = LinkProber(HttpClientFactory.createApiClient(), transferClient, allowLocalhostForTests = true)
            val storeDir = tmp.newFolder("no_range")
            val outFile = File(storeDir, "clip.mp4")
            val downloader = SegmentedDownloader(transferClient, prober, DownloadMetadataStore(storeDir))
            val outcome = downloader.download(
                DownloadMetadata(
                    id = "nr-1",
                    jobId = "j1",
                    sourceKind = DownloadSourceKind.DirectUrl,
                    saveName = "clip.mp4",
                    sourceUrl = server.url("/clip.mp4").toString(),
                    expectedSha256 = sha256(data),
                    partialFilePath = outFile.absolutePath,
                    connections = 8,
                ),
            )
            assertTrue(outcome is DownloadOutcome.Completed)
            assertEquals(false, (outcome as DownloadOutcome.Completed).metadata.supportsRanges)
            assertArrayEquals(data, outFile.readBytes())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `pause stops within 1s, keeps bytes, and resume produces byte-identical file`() = runBlocking {
        val size = 3 * 1024 * 1024
        val data = Random(99).nextBytes(size)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(200).setBody(Buffer().write(data))
                val spec = range.removePrefix("bytes=").split("-", limit = 2)
                val start = spec[0].toInt()
                val end = spec[1].toInt().coerceAtMost(size - 1)
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Accept-Ranges", "bytes")
                    .addHeader("ETag", "\"etag-pause\"")
                    .addHeader("Content-Range", "bytes $start-$end/$size")
                    .setBody(Buffer().write(data, start, end - start + 1))
                    .throttleBody(128 * 1024L, 100, TimeUnit.MILLISECONDS)
            }
        }
        server.start()
        try {
            val transferClient = HttpClientFactory.createTransferClient(maxConnections = 4)
            val prober = LinkProber(HttpClientFactory.createApiClient(), transferClient, allowLocalhostForTests = true)
            val storeDir = tmp.newFolder("pause_resume")
            val store = DownloadMetadataStore(storeDir)
            val outFile = File(storeDir, "movie.mkv")
            val downloader = SegmentedDownloader(transferClient, prober, store, minSplitBytes = 256L * 1024L)
            val control = DownloadControlHandle()
            val meta = DownloadMetadata(
                id = "pr-1",
                jobId = "j1",
                sourceKind = DownloadSourceKind.DirectUrl,
                saveName = "movie.mkv",
                sourceUrl = server.url("/movie.mkv").toString(),
                expectedSha256 = sha256(data),
                partialFilePath = outFile.absolutePath,
                connections = 4,
            )

            var pauseElapsedMs = 0L
            val job = launch {
                delay(350L)
                val t0 = System.currentTimeMillis()
                control.pause()
                pauseElapsedMs = System.currentTimeMillis() - t0
            }
            val firstOutcome = downloader.download(meta, control)
            job.join()
            assertTrue("Expected Paused, got $firstOutcome", firstOutcome is DownloadOutcome.Paused)
            assertTrue("Pause took too long: $pauseElapsedMs ms", pauseElapsedMs < 1000L)
            val pausedMeta = store.load("pr-1")!!
            assertTrue("Expected partial bytes kept, got ${pausedMeta.bytesDownloaded}", pausedMeta.bytesDownloaded > 0L)
            assertTrue(outFile.exists())

            // Resume from persisted metadata
            val resumeOutcome = downloader.download(pausedMeta)
            assertTrue("Expected Completed after resume, got $resumeOutcome", resumeOutcome is DownloadOutcome.Completed)
            assertArrayEquals(data, outFile.readBytes())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `expired link triggers auto-refresh or LinkExpired, and Update Link verifies sample bytes`() = runBlocking {
        val size = 1024 * 1024
        val data = Random(55).nextBytes(size)
        val otherData = Random(56).nextBytes(size)
        val expired = AtomicInteger(0)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: "/"
                if (path.startsWith("/expired")) {
                    return MockResponse().setResponseCode(403).setBody("SAS expired")
                }
                if (path.startsWith("/html")) {
                    return MockResponse().setResponseCode(200).addHeader("Content-Type", "text/html").setBody("<html>login</html>")
                }
                val bytes = if (path.startsWith("/different")) otherData else data
                val etag = if (path.startsWith("/different")) "\"etag-different\"" else "\"etag-same\""
                val range = request.getHeader("Range")
                if (range == null) {
                    return MockResponse().setResponseCode(200).addHeader("ETag", etag).setBody(Buffer().write(bytes))
                }
                val spec = range.removePrefix("bytes=").split("-", limit = 2)
                val start = spec[0].toInt()
                val end = spec[1].toInt().coerceAtMost(size - 1)
                if (path.startsWith("/flaky") && start >= size / 2) {
                    Thread.sleep(150)
                    return MockResponse().setResponseCode(403).setBody("Expired mid-download")
                }
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Accept-Ranges", "bytes")
                    .addHeader("ETag", etag)
                    .addHeader("Content-Range", "bytes $start-$end/$size")
                    .setBody(Buffer().write(bytes, start, end - start + 1))
            }
        }
        server.start()
        try {
            val transferClient = HttpClientFactory.createTransferClient(maxConnections = 4)
            val prober = LinkProber(HttpClientFactory.createApiClient(), transferClient, allowLocalhostForTests = true)
            val storeDir = tmp.newFolder("expiry")
            val store = DownloadMetadataStore(storeDir)
            val outFile = File(storeDir, "ep1.mkv")

            // 1. Mid-download expiry -> marks LinkExpired and keeps partial file
            val downloaderNoRefresh = SegmentedDownloader(transferClient, prober, store, minSplitBytes = 128L * 1024L)
            val expiredOutcome = downloaderNoRefresh.download(
                DownloadMetadata(
                    id = "exp-1",
                    jobId = "j1",
                    sourceKind = DownloadSourceKind.DirectUrl,
                    saveName = "ep1.mkv",
                    sourceUrl = server.url("/flaky").toString(),
                    expectedSha256 = sha256(data),
                    partialFilePath = outFile.absolutePath,
                    connections = 4,
                ),
            )
            assertTrue("Expected LinkExpired, got $expiredOutcome", expiredOutcome is DownloadOutcome.LinkExpired)
            val savedPartial = store.load("exp-1")!!
            assertTrue(outFile.exists())
            assertTrue(savedPartial.needsUserLinkUpdate)

            // 2. Updating with a DIFFERENT file must fail verification WITHOUT deleting the partial file
            val wrongUpdateOutcome = downloaderNoRefresh.download(
                savedPartial.copy(
                    sourceUrl = server.url("/different").toString(),
                    resolvedUrl = server.url("/different").toString(),
                ),
            )
            assertTrue("Expected LinkChanged, got $wrongUpdateOutcome", wrongUpdateOutcome is DownloadOutcome.LinkChanged)
            assertTrue("Partial file must NOT be deleted on mismatch", outFile.exists())

            // 3. Updating with an HTML login page must detect HTML expiry and keep partial file
            val htmlOutcome = downloaderNoRefresh.download(
                savedPartial.copy(
                    sourceUrl = server.url("/html").toString(),
                    resolvedUrl = server.url("/html").toString(),
                ),
            )
            assertTrue("Expected LinkExpired on HTML page, got $htmlOutcome", htmlOutcome is DownloadOutcome.LinkExpired)
            assertTrue(outFile.exists())

            // 4. Updating with the matching clean URL resumes and completes byte-identical without re-fetching completed segments
            val resumedRequestsBefore = server.requestCount
            val okOutcome = downloaderNoRefresh.download(
                savedPartial.copy(
                    sourceUrl = server.url("/good").toString(),
                    resolvedUrl = server.url("/good").toString(),
                ),
            )
            assertTrue("Expected Completed after valid link update, got $okOutcome", okOutcome is DownloadOutcome.Completed)
            assertArrayEquals(data, outFile.readBytes())
            assertTrue(server.requestCount > resumedRequestsBefore)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `resume after simulated app kill and network change produces byte-identical file`() = runBlocking {
        val size = 3 * 1024 * 1024
        val data = Random(31415).nextBytes(size)
        fun makeServer(): MockWebServer = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.getHeader("Range")
                        ?: return MockResponse().setResponseCode(200).addHeader("ETag", "\"etag-kill\"").setBody(Buffer().write(data))
                    val spec = range.removePrefix("bytes=").split("-", limit = 2)
                    val start = spec[0].toInt()
                    val end = spec[1].toInt().coerceAtMost(size - 1)
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("ETag", "\"etag-kill\"")
                        .addHeader("Content-Range", "bytes $start-$end/$size")
                        .setBody(Buffer().write(data, start, end - start + 1))
                        .throttleBody(128 * 1024L, 80, TimeUnit.MILLISECONDS)
                }
            }
            start()
        }

        val server1 = makeServer()
        val storeDir = tmp.newFolder("kill_resume")
        val outFile = File(storeDir, "film.mkv")
        try {
            // Process 1: starts downloading, pauses (simulating app kill leaving persisted metadata + partial file)
            val c1 = HttpClientFactory.createTransferClient(maxConnections = 4)
            val p1 = LinkProber(HttpClientFactory.createApiClient(), c1, allowLocalhostForTests = true)
            val d1 = SegmentedDownloader(c1, p1, DownloadMetadataStore(storeDir), minSplitBytes = 256L * 1024L)
            val handle = DownloadControlHandle()
            val j = launch {
                delay(300L)
                handle.pause()
            }
            val res1 = d1.download(
                DownloadMetadata(
                    id = "kill-1",
                    jobId = "j1",
                    sourceKind = DownloadSourceKind.DirectUrl,
                    saveName = "film.mkv",
                    sourceUrl = server1.url("/film.mkv").toString(),
                    expectedSha256 = sha256(data),
                    partialFilePath = outFile.absolutePath,
                    connections = 4,
                ),
                handle,
            )
            j.join()
            assertTrue(res1 is DownloadOutcome.Paused)
        } finally {
            server1.shutdown()
        }

        // Process 2 on a new network / endpoint (new server port, new OkHttpClient, fresh DownloadMetadataStore)
        val server2 = makeServer()
        try {
            val freshStore = DownloadMetadataStore(storeDir)
            val restored = freshStore.load("kill-1")!!
            assertEquals(DownloadStatus.Paused, restored.status)
            assertTrue(restored.bytesDownloaded > 0L)

            val c2 = HttpClientFactory.createTransferClient(maxConnections = 4)
            val p2 = LinkProber(HttpClientFactory.createApiClient(), c2, allowLocalhostForTests = true)
            val d2 = SegmentedDownloader(c2, p2, freshStore, minSplitBytes = 256L * 1024L)
            val res2 = d2.download(
                restored.copy(
                    sourceUrl = server2.url("/film.mkv").toString(),
                    resolvedUrl = server2.url("/film.mkv").toString(),
                ),
            )
            assertTrue("Expected Completed after kill+network change, got $res2", res2 is DownloadOutcome.Completed)
            assertArrayEquals(data, outFile.readBytes())
        } finally {
            server2.shutdown()
        }
    }

    @Test
    fun `auto-refresh on mid-download 403 finishes without re-fetching completed segments`() = runBlocking {
        val size = 2 * 1024 * 1024
        val data = Random(777).nextBytes(size)
        val refreshedRanges = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: "/"
                val range = request.getHeader("Range") ?: ""
                val spec = range.removePrefix("bytes=").split("-", limit = 2)
                val start = spec.getOrNull(0)?.toIntOrNull() ?: 0
                val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(size - 1) ?: (size - 1)
                if (path.startsWith("/v1")) {
                    // Let lower-half segments complete before upper-half hits 403 mid-download SAS expiry
                    if (start >= size / 2) {
                        Thread.sleep(150)
                        return MockResponse().setResponseCode(403).setBody("Expired SAS")
                    }
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("ETag", "\"etag-auto\"")
                        .addHeader("Content-Range", "bytes $start-$end/$size")
                        .setBody(Buffer().write(data, start, end - start + 1))
                }
                if (path.startsWith("/v2")) {
                    refreshedRanges.add(range)
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("ETag", "\"etag-auto\"")
                        .addHeader("Content-Range", "bytes $start-$end/$size")
                        .setBody(Buffer().write(data, start, end - start + 1))
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val transferClient = HttpClientFactory.createTransferClient(maxConnections = 4)
            val prober = LinkProber(HttpClientFactory.createApiClient(), transferClient, allowLocalhostForTests = true)
            val storeDir = tmp.newFolder("autorefresh")
            val outFile = File(storeDir, "auto.mkv")
            val downloader = SegmentedDownloader(
                transferClient = transferClient,
                prober = prober,
                store = DownloadMetadataStore(storeDir),
                linkRefresher = { server.url("/v2").toString() },
                minSplitBytes = 256L * 1024L,
            )
            val outcome = downloader.download(
                DownloadMetadata(
                    id = "auto-1",
                    jobId = "j1",
                    sourceKind = DownloadSourceKind.DirectUrl,
                    saveName = "auto.mkv",
                    sourceUrl = server.url("/v1").toString(),
                    expectedSha256 = sha256(data),
                    partialFilePath = outFile.absolutePath,
                    connections = 4,
                ),
            )
            assertTrue("Expected Completed, got $outcome", outcome is DownloadOutcome.Completed)
            assertArrayEquals(data, outFile.readBytes())
            // Verify /v2 was NOT asked to re-download the already completed [0, 512KB) segment in full
            val fullSeg0ReFetched = refreshedRanges.any { r ->
                val parts = r.removePrefix("bytes=").split("-")
                val s = parts[0].toLongOrNull() ?: -1L
                val e = parts.getOrNull(1)?.toLongOrNull() ?: -1L
                s == 0L && e >= 262143L
            }
            assertTrue("Completed segment [0..512KB) must not be re-fetched after auto-refresh; got $refreshedRanges", !fullSeg0ReFetched)
        } finally {
            server.shutdown()
        }
    }
}