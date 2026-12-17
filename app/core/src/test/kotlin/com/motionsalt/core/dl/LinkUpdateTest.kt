package com.motionsalt.core.dl

import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LinkUpdateTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun base() = DownloadMetadata(
        id = "x", jobId = "j", sourceKind = DownloadSourceKind.DirectUrl, saveName = "a.mkv",
        partialFilePath = "/tmp/a.part", status = DownloadStatus.LinkExpired, needsUserLinkUpdate = true,
        expiryReason = "expired", segments = listOf(SegmentState(0, 0, 100, 50, SegmentStatus.Failed)), bytesDownloaded = 50,
    )

    @Test fun `normalize accepts http and https only`() {
        assertNotNull(LinkUpdate.normalizeUserLink("  https://a.example/f.mkv?sig=1 "))
        assertNotNull(LinkUpdate.normalizeUserLink("http://a.example/f.mkv"))
        assertNull(LinkUpdate.normalizeUserLink("ftp://a.example/f"))
        assertNull(LinkUpdate.normalizeUserLink("not a link"))
        assertNull(LinkUpdate.normalizeUserLink(""))
    }

    @Test fun `apply link keeps segments and clears expiry flags`() {
        val m = LinkUpdate.applyUserLink(base(), "https://n.example/f", 5L)
        assertEquals(50L, m.bytesDownloaded)
        assertEquals(1, m.segments.size)
        assertFalse(m.needsUserLinkUpdate)
        assertNull(m.expiryReason)
        assertEquals("https://n.example/f", m.resolvedUrl)
        assertEquals(5L, m.resolvedUrlFetchedAtMs)
    }

    @Test fun `fresh asset keeps segments and drops stale url`() {
        val m = LinkUpdate.applyFreshAsset(base().copy(resolvedUrl = "https://old"), 99L, "new.mkv", 7L)
        assertEquals(99L, m.assetId)
        assertNull(m.resolvedUrl)
        assertEquals(50L, m.bytesDownloaded)
    }

    @Test fun `confirmed restart clears progress`() {
        val m = LinkUpdate.resetForConfirmedRestart(base().copy(etag = "\"e\"", totalBytes = 100), 9L)
        assertTrue(m.segments.isEmpty())
        assertEquals(0L, m.bytesDownloaded)
        assertNull(m.etag)
        assertEquals(DownloadStatus.Queued, m.status)
    }

    @Test fun `link expires mid-download, user updates link, finishes without re-fetching completed bytes`() = runBlocking {
        val size = 2 * 1024 * 1024
        val data = Random(77).nextBytes(size)
        val phase2 = AtomicInteger(0)
        val ranges = CopyOnWriteArrayList<Pair<Int, Int>>() // recorded only in phase 2
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: "/"
                val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(200).setBody(Buffer().write(data))
                val spec = range.removePrefix("bytes=").split("-", limit = 2)
                val start = spec[0].toInt()
                val end = spec[1].toInt().coerceAtMost(size - 1)
                if (path.startsWith("/dying") && start >= size / 2) {
                    return MockResponse().setResponseCode(403).setBody("expired").setHeadersDelay(1500, TimeUnit.MILLISECONDS)
                }
                if (path.startsWith("/fresh") && phase2.get() == 1 && end - start + 1 > 8192) ranges.add(start to end)
                return MockResponse().setResponseCode(206)
                    .addHeader("Accept-Ranges", "bytes").addHeader("ETag", "\"same\"")
                    .addHeader("Content-Range", "bytes $start-$end/$size")
                    .setBody(Buffer().write(data, start, end - start + 1))
                    .throttleBody(256 * 1024L, 40, TimeUnit.MILLISECONDS)
            }
        }
        server.start()
        try {
            val client = HttpClientFactory.createTransferClient(maxConnections = 4)
            val prober = LinkProber(HttpClientFactory.createApiClient(), client, allowLocalhostForTests = true)
            val dir = tmp.newFolder("lu")
            val store = DownloadMetadataStore(dir)
            val out = File(dir, "a.part")
            val dl = SegmentedDownloader(client, prober, store, minSplitBytes = 128L * 1024L)
            val first = dl.download(DownloadMetadata(
                id = "lu1", jobId = "j", sourceKind = DownloadSourceKind.DirectUrl, saveName = "a.mkv",
                sourceUrl = server.url("/dying").toString(), partialFilePath = out.absolutePath, connections = 4,
            ))
            assertTrue("got $first", first is DownloadOutcome.LinkExpired)
            val saved = store.load("lu1")!!
            assertTrue(saved.needsUserLinkUpdate)
            val doneBefore = saved.segments.sumOf { it.downloadedBytes }
            assertTrue("some bytes must be saved before expiry", doneBefore > 0)
            val completedRanges = saved.segments.filter { it.isComplete }.map { it.startByte to it.endByteExclusive }

            phase2.set(1)
            val url = LinkUpdate.normalizeUserLink(server.url("/fresh").toString())!!
            val second = dl.download(LinkUpdate.applyUserLink(saved, url, System.currentTimeMillis()))
            assertTrue("got $second", second is DownloadOutcome.Completed)
            assertArrayEquals(data, out.readBytes())
            // No request in phase 2 may overlap a segment that was already complete.
            for ((s, e) in ranges) for ((cs, ce) in completedRanges) {
                assertFalse("range $s-$e re-fetched completed $cs-$ce", s < ce && e >= cs)
            }
            val fetched = ranges.sumOf { (s, e) -> (e - s + 1).toLong() }
            // Requested ranges can overstate bytes actually read when a segment is split in half mid-request,
            // so allow one split-sized slack but require clearly less than a full re-download.
            assertTrue("fetched $fetched should be <= size - saved ($doneBefore) + slack", fetched <= size - doneBefore + 256 * 1024)
            assertTrue("fetched $fetched must be well below full size $size", fetched < size - doneBefore / 2)
        } finally { server.shutdown() }
    }

    @Test fun `auto refresh replaces an expired link silently`() = runBlocking {
        val size = 1024 * 1024
        val data = Random(78).nextBytes(size)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if ((request.path ?: "").startsWith("/old")) return MockResponse().setResponseCode(410)
                val range = request.getHeader("Range") ?: return MockResponse().setResponseCode(200).setBody(Buffer().write(data))
                val spec = range.removePrefix("bytes=").split("-", limit = 2)
                val s = spec[0].toInt(); val e = spec[1].toInt().coerceAtMost(size - 1)
                return MockResponse().setResponseCode(206).addHeader("Accept-Ranges", "bytes")
                    .addHeader("Content-Range", "bytes $s-$e/$size").setBody(Buffer().write(data, s, e - s + 1))
            }
        }
        server.start()
        try {
            val client = HttpClientFactory.createTransferClient(maxConnections = 4)
            val prober = LinkProber(HttpClientFactory.createApiClient(), client, allowLocalhostForTests = true)
            val dir = tmp.newFolder("ar")
            val refreshes = AtomicInteger(0)
            val dl = SegmentedDownloader(client, prober, DownloadMetadataStore(dir),
                linkRefresher = { refreshes.incrementAndGet(); server.url("/new").toString() }, minSplitBytes = 128L * 1024L)
            val out = File(dir, "b.part")
            val r = dl.download(DownloadMetadata(
                id = "ar1", jobId = "j", sourceKind = DownloadSourceKind.DirectUrl, saveName = "b.mkv",
                sourceUrl = server.url("/old").toString(), resolvedUrl = server.url("/old").toString(),
                resolvedUrlFetchedAtMs = System.currentTimeMillis(), partialFilePath = out.absolutePath, connections = 4,
            ))
            assertTrue("got $r", r is DownloadOutcome.Completed)
            assertTrue(refreshes.get() >= 1)
            assertArrayEquals(data, out.readBytes())
        } finally { server.shutdown() }
    }
}
