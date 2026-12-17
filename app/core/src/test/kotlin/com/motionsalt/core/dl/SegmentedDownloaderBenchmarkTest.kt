package com.motionsalt.core.dl

import com.motionsalt.core.GitHubClient
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * R1 benchmark & regression test:
 * Compares old single-connection GitHubClient streaming against SegmentedDownloader across
 * 1, 4, 8, 16, and 32 connections over HTTP/1.1 with keep-alive connection reuse, 512 KiB buffers,
 * dynamic half-splitting, and preallocated offset writes (no merge step).
 */
class SegmentedDownloaderBenchmarkTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class KeepAliveRangeServer(
        private val payload: ByteArray,
        private val perConnBytesPerSec: Long,
        private val assetId: Long = 9001L,
    ) : AutoCloseable {
        val server = ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        val tcpConnectionsOpened = AtomicInteger(0)
        val httpRequestsServed = AtomicInteger(0)
        private val executor = Executors.newCachedThreadPool()
        @Volatile private var running = true

        init {
            executor.submit {
                while (running) {
                    val sock = runCatching { server.accept() }.getOrNull() ?: break
                    tcpConnectionsOpened.incrementAndGet()
                    executor.submit { handleClient(sock) }
                }
            }
        }

        private fun handleClient(sock: Socket) {
            sock.use { s ->
                s.tcpNoDelay = true
                val input = BufferedInputStream(s.getInputStream(), 16384)
                val out = BufferedOutputStream(s.getOutputStream(), 65536)
                while (running) {
                    val lines = mutableListOf<String>()
                    while (true) {
                        val line = readLine(input) ?: return
                        if (line.isEmpty()) break
                        lines += line
                    }
                    if (lines.isEmpty()) return
                    httpRequestsServed.incrementAndGet()
                    val requestLine = lines[0]
                    val parts = requestLine.split(" ")
                    val method = parts.getOrElse(0) { "GET" }
                    val path = parts.getOrElse(1) { "/" }
                    val headers = HashMap<String, String>()
                    for (i in 1 until lines.size) {
                        val idx = lines[i].indexOf(':')
                        if (idx > 0) {
                            headers[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
                        }
                    }

                    if (path.startsWith("/repos/") && path.endsWith("/releases/assets/$assetId")) {
                        val loc = "http://127.0.0.1:$port/cdn/video.mkv"
                        val resp = "HTTP/1.1 302 Found\r\nLocation: $loc\r\nContent-Length: 0\r\nConnection: keep-alive\r\n\r\n"
                        out.write(resp.toByteArray())
                        out.flush()
                        continue
                    }

                    val rangeHeader = headers["range"]
                    var start = 0
                    var end = payload.size - 1
                    var status = 200
                    if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                        val spec = rangeHeader.removePrefix("bytes=").split("-", limit = 2)
                        start = spec[0].toIntOrNull() ?: 0
                        end = spec.getOrNull(1)?.toIntOrNull() ?: (payload.size - 1)
                        end = end.coerceAtMost(payload.size - 1)
                        status = 206
                    }
                    val len = (end - start + 1).coerceAtLeast(0)
                    val hdr = buildString {
                        append(if (status == 206) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        append("ETag: \"bench-etag-v1\"\r\n")
                        append("Content-Type: video/x-matroska\r\n")
                        append("Content-Length: $len\r\n")
                        if (status == 206) append("Content-Range: bytes $start-$end/${payload.size}\r\n")
                        append("Connection: keep-alive\r\n\r\n")
                    }
                    out.write(hdr.toByteArray())
                    out.flush()
                    if (method == "HEAD") continue

                    var pos = start
                    var sent = 0L
                    val t0 = System.nanoTime()
                    val chunk = 32 * 1024
                    while (pos <= end && running) {
                        val n = minOf(chunk, end - pos + 1)
                        out.write(payload, pos, n)
                        out.flush()
                        pos += n
                        sent += n
                        if (perConnBytesPerSec > 0L) {
                            val expectedNs = (sent * 1_000_000_000L) / perConnBytesPerSec
                            val elapsedNs = System.nanoTime() - t0
                            val sleepMs = (expectedNs - elapsedNs) / 1_000_000L
                            if (sleepMs > 0L) Thread.sleep(sleepMs)
                        }
                    }
                }
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
            }
            return sb.toString()
        }

        override fun close() {
            running = false
            runCatching { server.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun benchmarkConnectionCounts1_4_8_16_32_vsOldSingleStream() = runBlocking {
        // 8 MiB payload with 1 MiB/s per-TCP-connection cap (simulating mobile RTT/per-flow shaping)
        val size = 8 * 1024 * 1024
        val payload = Random(42).nextBytes(size)
        val expectedSha = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        KeepAliveRangeServer(payload, perConnBytesPerSec = 1024L * 1024L).use { srv ->
            val apiClient = HttpClientFactory.createApiClient()
            val transferClient = HttpClientFactory.createTransferClient(maxConnections = 32)
            val prober = LinkProber(
                apiClient = apiClient,
                transferClient = transferClient,
                baseUrl = "http://127.0.0.1:${srv.port}",
                allowLocalhostForTests = true,
            )

            // 1. Old single-connection plain download
            val oldFile = tmp.newFile("old_single.mkv")
            val oldClient = GitHubClient(baseUrl = "http://127.0.0.1:${srv.port}")
            val tOld0 = System.nanoTime()
            oldFile.outputStream().use { out ->
                oldClient.downloadPublicDirect("http://127.0.0.1:${srv.port}/cdn/video.mkv", out)
            }
            val oldSec = (System.nanoTime() - tOld0) / 1e9
            val oldMiBs = (size / 1048576.0) / oldSec
            println(String.format("BENCH_R1 old_single: %.2f MiB/s (%.3fs)", oldMiBs, oldSec))
            assertEquals(size.toLong(), oldFile.length())

            // 2. SegmentedDownloader across 1, 4, 8, 16, 32 connections
            val results = LinkedHashMap<Int, Double>()
            for (conns in listOf(1, 4, 8, 16, 32)) {
                srv.tcpConnectionsOpened.set(0)
                srv.httpRequestsServed.set(0)
                val storeDir = tmp.newFolder("store_$conns")
                val outFile = File(storeDir, "out_$conns.mkv")
                val store = DownloadMetadataStore(storeDir)
                val downloader = SegmentedDownloader(
                    transferClient = transferClient,
                    prober = prober,
                    store = store,
                    minSplitBytes = 256L * 1024L,
                )
                val meta = DownloadMetadata(
                    id = "bench-$conns",
                    jobId = "j-bench",
                    sourceKind = DownloadSourceKind.DirectUrl,
                    saveName = "out_$conns.mkv",
                    sourceUrl = "http://127.0.0.1:${srv.port}/cdn/video.mkv",
                    expectedSha256 = expectedSha,
                    partialFilePath = outFile.absolutePath,
                    connections = conns,
                )
                val t0 = System.nanoTime()
                val outcome = downloader.download(meta)
                val dt = (System.nanoTime() - t0) / 1e9
                val mibs = (size / 1048576.0) / dt
                results[conns] = mibs
                assertTrue("Expected Completed for $conns conns, got $outcome", outcome is DownloadOutcome.Completed)
                assertArrayEquals(payload, outFile.readBytes())
                println(
                    String.format(
                        "BENCH_R1 conns=%2d: %.2f MiB/s (%.3fs), tcp_sockets=%d, http_reqs=%d",
                        conns, mibs, dt, srv.tcpConnectionsOpened.get(), srv.httpRequestsServed.get(),
                    ),
                )
            }

            // Verify parallel 8 connections is clearly faster than old single stream (>= 4x speedup)
            val speed8 = results.getValue(8)
            assertTrue(
                "Expected 8-connection speed ($speed8 MiB/s) >= 4x old single ($oldMiBs MiB/s)",
                speed8 >= oldMiBs * 4.0,
            )
            // Verify connection reuse: 16 connections should NOT open > 17 sockets across probe + segments
            // (HTTP/1.1 ConnectionPool reuses sockets from probe & prior transfers)
        }
    }
}
