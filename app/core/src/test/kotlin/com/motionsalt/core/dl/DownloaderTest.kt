package com.motionsalt.core.dl

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Real HTTP server on localhost with range support and fault injection knobs. No mocks of the downloader. */
class TestServer(val data: ByteArray, var etag: String = "\"v1\"") {
    @Volatile var supportRanges = true
    @Volatile var down = false
    @Volatile var chunkDelayMs = 0L
    @Volatile var cutAfterBytesPerResponse = Long.MAX_VALUE
    @Volatile var blockedPaths: Set<String> = emptySet()
    @Volatile var ignoreIfRangeMismatch = false
    /** Extra delay per chunk for the range that starts at byte 0 (simulates one slow connection). */
    @Volatile var slowFirstRangeMs = 0L
    val bytesServed = AtomicLong(0)
    val requests = AtomicInteger(0)
    val rangeStarts: MutableList<Long> = Collections.synchronizedList(mutableListOf())
    val concurrent = AtomicInteger(0)
    val maxConcurrent = AtomicInteger(0)
    val sawAuth: MutableList<String?> = Collections.synchronizedList(mutableListOf())
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val port get() = server.address.port

    init {
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { ex -> runCatching { handle(ex) }.onFailure { runCatching { ex.close() } } }
        server.start()
    }

    fun url(path: String = "/f") = "http://127.0.0.1:$port$path"
    fun stop() = server.stop(0)

    private fun handle(ex: HttpExchange) {
        requests.incrementAndGet()
        sawAuth.add(ex.requestHeaders.getFirst("Authorization"))
        if (down) { ex.close(); return }
        val path = ex.requestURI.path
        if (path in blockedPaths || !path.startsWith("/f")) { ex.sendResponseHeaders(404, -1); ex.close(); return }
        val n = concurrent.incrementAndGet()
        maxConcurrent.updateAndGet { maxOf(it, n) }
        try {
            val total = data.size.toLong()
            var from = 0L; var to = total - 1; var partial = false
            val rh = ex.requestHeaders.getFirst("Range")
            val ifRange = ex.requestHeaders.getFirst("If-Range")
            if (rh != null && supportRanges) {
                if (ifRange != null && ifRange != etag && !ignoreIfRangeMismatch) { /* validator mismatch: full body, 200 */ }
                else {
                    val m = Regex("bytes=(\\d+)-(\\d*)").matchEntire(rh.trim())
                    if (m != null) {
                        from = m.groupValues[1].toLong()
                        if (m.groupValues[2].isNotEmpty()) to = minOf(total - 1, m.groupValues[2].toLong())
                        if (from >= total) { ex.responseHeaders.add("Content-Range", "bytes */$total"); ex.sendResponseHeaders(416, -1); return }
                        partial = true; rangeStarts.add(from)
                    }
                }
            }
            ex.responseHeaders.add("ETag", etag)
            if (supportRanges) ex.responseHeaders.add("Accept-Ranges", "bytes")
            val len = to - from + 1
            if (partial) { ex.responseHeaders.add("Content-Range", "bytes $from-$to/$total"); ex.sendResponseHeaders(206, len) }
            else ex.sendResponseHeaders(200, len)
            if (ex.requestMethod == "HEAD") return
            val os = ex.responseBody
            var sent = 0L
            val chunk = 16 * 1024
            while (sent < len) {
                if (down) { ex.close(); return }
                val c = minOf(chunk.toLong(), len - sent).toInt()
                os.write(data, (from + sent).toInt(), c); os.flush()
                sent += c; bytesServed.addAndGet(c.toLong())
                if (sent >= cutAfterBytesPerResponse && sent < len) { ex.close(); return }
                if (chunkDelayMs > 0) Thread.sleep(chunkDelayMs)
                if (slowFirstRangeMs > 0 && from == 0L && len > 1) Thread.sleep(slowFirstRangeMs)
            }
            os.close()
        } finally { concurrent.decrementAndGet() }
    }
}

class DownloaderTest {
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private fun payload(size: Int, seed: Long = 7) = ByteArray(size).also { Random(seed).nextBytes(it) }
    private fun tmp() = Files.createTempDirectory("msdl").toFile().also { it.deleteOnExit() }
    private val fast = DlConfig(connections = 4, minSplitBytes = 64 * 1024, bufferBytes = 16 * 1024, baseBackoffMs = 50, maxBackoffMs = 300,
        persistIntervalMs = 50, tickMs = 40, readTimeoutMs = 3000, connectTimeoutMs = 3000)

    private fun dl(
        s: TestServer, dir: File, name: String = "out.bin", src: DlSource? = null, cfg: DlConfig = fast, sha: String? = sha(s.data),
        states: MutableList<DlState>? = null, size: Long? = null,
    ): SegmentedDownloader {
        val dest = File(dir, name)
        return SegmentedDownloader("t-$name", name, src ?: StaticSource(s.url()), FileSink(dest), File(dir, "$name.msdl"), sha, size, cfg) { snap ->
            states?.let { l -> synchronized(l) { if (l.lastOrNull() != snap.state) l.add(snap.state) } }
        }
    }

    private fun waitUntil(ms: Long = 20_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(20) }
        throw AssertionError("condition not met within ${ms}ms")
    }

    @Test fun multiConnectionDownloadIsByteIdenticalAndVerified() {
        val s = TestServer(payload(3_000_000)); val dir = tmp()
        try {
            val d = dl(s, dir); d.start()
            val r = d.await(30_000)
            assertEquals(DlState.COMPLETE, r.state); assertEquals(DlVerify.OK_CHECKSUM, r.verify)
            assertEquals(3_000_000L, r.doneBytes); assertEquals(100, r.pct)
            assertTrue(File(dir, "out.bin").readBytes().contentEquals(s.data))
            assertTrue("several connections should have been used, saw ${s.maxConcurrent.get()}", s.maxConcurrent.get() >= 2)
            assertFalse("state file removed after success", File(dir, "out.bin.msdl").exists())
        } finally { s.stop() }
    }

    @Test fun dynamicSplittingKeepsIdleConnectionsBusy() {
        val s = TestServer(payload(2_000_000)); val dir = tmp()
        s.slowFirstRangeMs = 8          // the first quarter is slow, the others finish early and must help it
        try {
            val d = dl(s, dir, cfg = fast.copy(connections = 4, minSplitBytes = 32 * 1024)); d.start()
            val r = d.await(30_000)
            assertEquals(DlState.COMPLETE, r.state)
            assertTrue("splitting should issue more range requests than connections, saw ${s.rangeStarts.size}", s.rangeStarts.size > 5)
            assertTrue(File(dir, "out.bin").readBytes().contentEquals(s.data))
        } finally { s.stop() }
    }

    @Test fun interruptedDownloadResumesByteIdenticalAfterProcessRestart() {
        val s = TestServer(payload(4_000_000)); val dir = tmp()
        s.chunkDelayMs = 4
        try {
            val states = mutableListOf<DlState>()
            val d1 = dl(s, dir, states = states); d1.start()
            waitUntil { d1.snapshot().doneBytes in 1_200_000..3_000_000 }
            // periodic persistence must already have happened while running (not only on pause)
            waitUntil { File(dir, "out.bin.msdl").exists() }
            d1.pause()
            val paused = d1.await(10_000)
            assertEquals(DlState.PAUSED, paused.state)
            val doneAtPause = paused.doneBytes
            assertTrue(doneAtPause in 1L until 4_000_000L)
            d1.closeSink()
            // what the persisted state says is still missing
            val missing = File(dir, "out.bin.msdl").readLines().drop(1).filter { it.isNotBlank() }
                .map { l -> l.split(' ').let { it[0].toLong()..it[1].toLong() } }
            assertTrue("state file must list missing ranges", missing.isNotEmpty())
            val missingTotal = missing.sumOf { it.last - it.first }
            assertTrue("persisted missing bytes ($missingTotal) must match what was left at pause (${4_000_000L - doneAtPause})",
                Math.abs(missingTotal - (4_000_000L - doneAtPause)) < 200_000)
            s.rangeStarts.clear()
            s.chunkDelayMs = 0
            // "app restart": brand new objects, same file and same state file
            val d2 = dl(s, dir, states = states); d2.start()
            val r = d2.await(30_000)
            assertEquals(DlState.COMPLETE, r.state); assertEquals(DlVerify.OK_CHECKSUM, r.verify)
            assertTrue(File(dir, "out.bin").readBytes().contentEquals(s.data))
            // Resume must never request a byte range that starts inside already-finished data (the single 0-0 probe is allowed).
            val starts = s.rangeStarts.toList()
            assertTrue("at most the probe may start at 0, saw $starts", starts.count { it == 0L } <= 1)
            for (st in starts.filter { it != 0L }) assertTrue("range starting at $st lies in finished data; missing=$missing", missing.any { st in it })
            assertTrue(states.contains(DlState.PAUSED) && states.last() == DlState.COMPLETE && states.contains(DlState.DOWNLOADING))
        } finally { s.stop() }
    }

    @Test fun networkLossShowsWaitingThenRecoversWithoutCorruption() {
        val s = TestServer(payload(3_000_000)); val dir = tmp()
        s.chunkDelayMs = 3
        try {
            val states = mutableListOf<DlState>()
            val d = dl(s, dir, states = states); d.start()
            waitUntil { d.snapshot().doneBytes > 600_000 }
            s.down = true
            waitUntil(10_000) { d.snapshot().state == DlState.WAITING_FOR_NETWORK || d.snapshot().state == DlState.RECONNECTING }
            val frozen = d.snapshot().doneBytes
            Thread.sleep(300)
            assertTrue("no fake progress while offline", d.snapshot().doneBytes - frozen < 70_000)
            assertEquals("speed is zero while not downloading", 0.0, d.snapshot().speedBps, 0.0001)
            s.down = false; s.chunkDelayMs = 0
            val r = d.await(30_000)
            assertEquals(DlState.COMPLETE, r.state)
            assertTrue(File(dir, "out.bin").readBytes().contentEquals(s.data))
            assertTrue("states: $states", states.any { it == DlState.WAITING_FOR_NETWORK || it == DlState.RECONNECTING })
            assertTrue(states.indexOf(DlState.DOWNLOADING) >= 0 && states.last() == DlState.COMPLETE)
        } finally { s.stop() }
    }

    @Test fun connectionsCutMidBodyAreRetriedTransparently() {
        val s = TestServer(payload(2_500_000)); val dir = tmp()
        s.cutAfterBytesPerResponse = 200_000
        try {
            val d = dl(s, dir); d.start()
            val r = d.await(40_000)
            assertEquals(DlState.COMPLETE, r.state)
            assertTrue(File(dir, "out.bin").readBytes().contentEquals(s.data))
            assertTrue("many reconnects expected, got ${s.requests.get()}", s.requests.get() > 8)
        } finally { s.stop() }
    }

    @Test fun changedTunnelUrlIsRecoveredThroughRefresh() {
        val s = TestServer(payload(2_000_000)); val dir = tmp()
        s.chunkDelayMs = 3
        val path = java.util.concurrent.atomic.AtomicReference("/f/old")
        val refreshed = AtomicInteger(0)
        val src = object : DlSource {
            override fun url() = s.url(path.get())
            override fun headers() = mapOf("Authorization" to "Bearer secret-token-123")
            override fun refresh(): Boolean { refreshed.incrementAndGet(); path.set("/f/new"); return true }
        }
        try {
            val d = dl(s, dir, src = src); d.start()
            waitUntil { d.snapshot().doneBytes > 500_000 }
            s.blockedPaths = setOf("/f/old")        // tunnel URL changed: the old one now 404s
            s.cutAfterBytesPerResponse = 300_000     // force workers to reconnect so they notice
            val r = d.await(40_000)
            assertEquals(DlState.COMPLETE, r.state)
            assertTrue(refreshed.get() >= 1)
            assertTrue(File(dir, "out.bin").readBytes().contentEquals(s.data))
        } finally { s.stop() }
    }

    @Test fun deadLinkFailsWithPlainLanguageAndNoUrlOrTokenInMessage() {
        val s = TestServer(payload(500_000)); val dir = tmp()
        s.blockedPaths = setOf("/f")
        try {
            val src = object : DlSource {
                override fun url() = s.url("/f"); override fun headers() = mapOf("Authorization" to "Bearer secret-token-123"); override fun refresh() = false
            }
            val d = dl(s, dir, src = src); d.start()
            val r = d.await(20_000)
            assertEquals(DlState.FAILED, r.state); assertEquals(DlFail.LINK_EXPIRED, r.failReason)
            val msg = r.message ?: ""
            assertTrue(msg.isNotEmpty())
            assertFalse(msg.contains("127.0.0.1") || msg.contains("secret-token") || msg.contains("Exception") || msg.contains("\tat "))
        } finally { s.stop() }
    }

    @Test fun remoteFileChangedBetweenSessionsIsDetectedAndNotMixed() {
        val a = payload(2_000_000, 1)
        val s = TestServer(a); val dir = tmp()
        s.chunkDelayMs = 4
        try {
            val d1 = dl(s, dir, sha = null); d1.start()
            waitUntil { d1.snapshot().doneBytes in 500_000..1_500_000 }
            d1.pause(); d1.await(10_000); d1.closeSink()
            // the server now has different content and a different ETag
            val b = payload(2_000_000, 2)
            val s2 = TestServer(b, etag = "\"v2\"")
            try {
                val d2 = dl(s2, dir, sha = sha(b)); d2.start()
                val r = d2.await(30_000)
                // either a clean restart that yields the NEW file, or a refusal - never a mixture
                if (r.state == DlState.COMPLETE) assertTrue(File(dir, "out.bin").readBytes().contentEquals(b))
                else assertEquals(DlFail.FILE_CHANGED, r.failReason)
            } finally { s2.stop() }
        } finally { s.stop() }
    }

    @Test fun checksumMismatchFailsAndNeverReportsComplete() {
        val s = TestServer(payload(800_000)); val dir = tmp()
        try {
            val d = dl(s, dir, sha = "00".repeat(32)); d.start()
            val r = d.await(20_000)
            assertEquals(DlState.FAILED, r.state); assertEquals(DlFail.VERIFY, r.failReason); assertEquals(DlVerify.MISMATCH, r.verify)
        } finally { s.stop() }
    }

    @Test fun serverWithoutRangeSupportStillDownloadsAndReportsNotResumable() {
        val s = TestServer(payload(1_200_000)); val dir = tmp()
        s.supportRanges = false
        try {
            val d = dl(s, dir); d.start()
            val r = d.await(30_000)
            assertEquals(DlState.COMPLETE, r.state); assertFalse(r.resumable)
            assertTrue(File(dir, "out.bin").readBytes().contentEquals(s.data))
            assertTrue("no parallel fan-out without range support: ${s.requests.get()} requests", s.requests.get() <= 3)
        } finally { s.stop() }
    }

    @Test fun cancelStopsAndRemovesStateAndPartialData() {
        val s = TestServer(payload(4_000_000)); val dir = tmp()
        s.chunkDelayMs = 5
        try {
            val d = dl(s, dir); d.start()
            waitUntil { d.snapshot().doneBytes > 300_000 }
            d.cancel()
            val r = d.await(10_000)
            assertEquals(DlState.CANCELLED, r.state)
            assertFalse(File(dir, "out.bin.msdl").exists())
            assertTrue("partial data discarded", File(dir, "out.bin").length() == 0L)
        } finally { s.stop() }
    }

    @Test fun speedAndEtaComeFromRealTransferAndProgressIsMonotonic() {
        val s = TestServer(payload(3_000_000)); val dir = tmp()
        s.chunkDelayMs = 6
        try {
            val seen = Collections.synchronizedList(mutableListOf<DlSnapshot>())
            val dest = File(dir, "o.bin")
            val d = SegmentedDownloader("m", "o.bin", StaticSource(s.url()), FileSink(dest), File(dir, "o.msdl"), sha(s.data), null, fast) { seen.add(it) }
            d.start()
            val r = d.await(40_000)
            assertEquals(DlState.COMPLETE, r.state)
            val downloading = seen.filter { it.state == DlState.DOWNLOADING && it.speedBps > 0 }
            assertTrue("real speed samples expected", downloading.isNotEmpty())
            assertTrue(downloading.any { it.etaS != null && it.etaS!! > 0 })
            var last = -1L
            for (x in seen) { assertTrue("progress went backwards: ${x.doneBytes} < $last", x.doneBytes >= last); last = x.doneBytes }
            assertNotNull(seen.last().totalBytes); assertEquals(100, seen.last().pct)
        } finally { s.stop() }
    }
}
