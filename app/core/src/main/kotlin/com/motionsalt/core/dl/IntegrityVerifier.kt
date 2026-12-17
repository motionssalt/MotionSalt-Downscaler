package com.motionsalt.core.dl

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import okhttp3.OkHttpClient
import okhttp3.Request

object IntegrityVerifier {
    private const val SAMPLE_BYTES = 4096L

    /**
     * Checks whether a refreshed/updated link points to the exact same remote file before resuming a
     * partial file: verifies total size, ETag (when available), and up to 3 sample byte ranges against
     * bytes already persisted on disk. Never deletes the partial file on mismatch.
     */
    fun verifyLinkMatchesPartialFile(
        transferClient: OkHttpClient,
        newProbe: RemoteProbeResult,
        partialFile: File,
        oldMetadata: DownloadMetadata,
        newExpectedSha256: String? = null,
    ) {
        val oldSha = oldMetadata.expectedSha256?.removePrefix("sha256:")?.lowercase()?.takeIf { it.length == 64 }
        val newSha = newExpectedSha256?.removePrefix("sha256:")?.lowercase()?.takeIf { it.length == 64 }
        if (oldSha != null && newSha != null && oldSha != newSha) {
            throw LinkChangedException("File SHA-256 checksum changed ($oldSha vs $newSha).")
        }
        if (oldMetadata.totalBytes > 0L && newProbe.totalBytes > 0L && oldMetadata.totalBytes != newProbe.totalBytes) {
            throw LinkChangedException(
                "File size changed (${oldMetadata.totalBytes} B vs ${newProbe.totalBytes} B).",
            )
        }
        val oldEtag = oldMetadata.etag
        val newEtag = newProbe.etag
        if (!oldEtag.isNullOrBlank() && !newEtag.isNullOrBlank() &&
            !oldEtag.startsWith("W/") && !newEtag.startsWith("W/") &&
            oldEtag != newEtag
        ) {
            throw LinkChangedException("Remote ETag changed ($oldEtag vs $newEtag).")
        }
        if (!partialFile.isFile || !newProbe.supportsRanges) return

        val windows = selectSampleWindows(oldMetadata.segments)
        if (windows.isEmpty()) return

        FileChannel.open(partialFile.toPath(), StandardOpenOption.READ).use { ch ->
            for ((start, endInclusive) in windows) {
                val len = (endInclusive - start + 1L).toInt()
                if (start + len > ch.size()) {
                    throw LinkChangedException("Partial file is smaller than recorded segment state.")
                }
                val localBuf = ByteArray(len)
                val bb = ByteBuffer.wrap(localBuf)
                var readTotal = 0
                while (readTotal < len) {
                    val n = ch.read(bb, start + readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                if (readTotal != len) {
                    throw LinkChangedException("Could not read local partial bytes for verification.")
                }
                val remoteBuf = fetchRangeBytes(transferClient, newProbe.resolvedUrl, start, endInclusive)
                if (!localBuf.contentEquals(remoteBuf)) {
                    throw LinkChangedException("Sample byte range $start..$endInclusive does not match the partial file.")
                }
            }
        }
    }

    internal fun selectSampleWindows(segments: List<SegmentState>): List<Pair<Long, Long>> {
        val completedWindows = segments
            .filter { it.downloadedBytes > 0L }
            .sortedBy { it.startByte }
        if (completedWindows.isEmpty()) return emptyList()

        val candidates = linkedSetOf<Pair<Long, Long>>()
        // 1. Start of first completed segment
        val first = completedWindows.first()
        candidates += first.startByte to (first.startByte + minOf(SAMPLE_BYTES, first.downloadedBytes) - 1L)
        // 2. Middle completed segment (if any)
        if (completedWindows.size >= 3) {
            val mid = completedWindows[completedWindows.size / 2]
            candidates += mid.startByte to (mid.startByte + minOf(SAMPLE_BYTES, mid.downloadedBytes) - 1L)
        }
        // 3. Tail of last completed segment
        val last = completedWindows.last()
        val tailLen = minOf(SAMPLE_BYTES, last.downloadedBytes)
        val tailStart = (last.startByte + last.downloadedBytes - tailLen).coerceAtLeast(last.startByte)
        candidates += tailStart to (tailStart + tailLen - 1L)

        return candidates.take(3)
    }

    private fun fetchRangeBytes(client: OkHttpClient, url: String, start: Long, endInclusive: Long): ByteArray {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "MotionSalt-Downscaler-Android/2.0")
            .header("Range", "bytes=$start-$endInclusive")
            .get()
            .build()
        client.newCall(req).execute().use { res ->
            if (res.code == 401 || res.code == 403 || res.code == 404 || res.code == 410) {
                throw LinkExpiredException(res.code, "Updated link returned HTTP ${res.code}")
            }
            if (res.code != 206 && res.code != 200) {
                throw IOException("Range verification failed with HTTP ${res.code}")
            }
            val bytes = res.body?.bytes() ?: throw IOException("Empty verification response")
            val expectedLen = (endInclusive - start + 1L).toInt()
            return if (res.code == 200 && bytes.size >= (endInclusive + 1L).toInt()) {
                bytes.copyOfRange(start.toInt(), (endInclusive + 1L).toInt())
            } else if (bytes.size != expectedLen) {
                throw LinkChangedException("Verification range length mismatch (expected $expectedLen, got ${bytes.size})")
            } else {
                bytes
            }
        }
    }

    fun sha256Hex(file: File, bufferSize: Int = DownloadMetadata.DEFAULT_BUFFER_SIZE): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(bufferSize)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
