package com.motionsalt.downscaler

import android.content.Context
import android.os.Looper
import org.robolectric.Shadows
import com.motionsalt.core.DownloadItemState
import com.motionsalt.core.GitHubClient
import com.motionsalt.core.dl.DownloadMetadataStore
import com.motionsalt.downscaler.data.ActionsRepository
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LinkExpiryAndUpdateTest {
    private fun awaitMainLatch(latch: CountDownLatch, timeoutMs: Long = 5_000L): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (latch.count > 0 && System.currentTimeMillis() < end) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        return latch.count == 0L
    }

    @Test
    fun `link expiry preserves partial file, rejects mismatch without deleting, and resumes matching update`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val size = 1024 * 1024
        val data = Random(2026).nextBytes(size)
        val wrongData = Random(9090).nextBytes(size)
        val v2Ranges = Collections.synchronizedList(mutableListOf<String>())

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: "/"
                val range = request.getHeader("Range") ?: ""
                val spec = range.removePrefix("bytes=").split("-", limit = 2)
                val start = spec.getOrNull(0)?.toIntOrNull() ?: 0
                val end = spec.getOrNull(1)?.toIntOrNull()?.coerceAtMost(size - 1) ?: (size - 1)

                if (path.startsWith("/v1")) {
                    if (start >= size / 2) {
                        Thread.sleep(150)
                        return MockResponse().setResponseCode(403).setBody("Expired link")
                    }
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("ETag", "\"etag-r3\"")
                        .addHeader("Content-Range", "bytes $start-$end/$size")
                        .setBody(Buffer().write(data, start, end - start + 1))
                }
                if (path.startsWith("/wrong")) {
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("ETag", "\"etag-other\"")
                        .addHeader("Content-Range", "bytes $start-$end/$size")
                        .setBody(Buffer().write(wrongData, start, end - start + 1))
                }
                if (path.startsWith("/v2")) {
                    v2Ranges.add(range)
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("ETag", "\"etag-r3\"")
                        .addHeader("Content-Range", "bytes $start-$end/$size")
                        .setBody(Buffer().write(data, start, end - start + 1))
                }
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            ActionsRepository.init(ctx, GitHubClient(baseUrl = server.url("/").toString()))
            ActionsRepository.setDownloadConnections(4)

            val v1Url = server.url("/v1/video.mkv").toString()
            val qLatch = CountDownLatch(1)
            ActionsRepository.submitDirectDownloadOnly(listOf(v1Url)) { qLatch.countDown() }
            assertTrue(qLatch.await(5, TimeUnit.SECONDS))

            // Wait for LinkExpired state
            var itemId: String? = null
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline) {
                val found = ActionsRepository.state.value.downloads.firstOrNull { it.sourceUrl == v1Url }
                if (found != null && found.state == DownloadItemState.LinkExpired) {
                    itemId = found.id
                    break
                }
                Thread.sleep(50)
            }
            assertNotNull("Expected download to enter LinkExpired", itemId)
            val expiredItem = ActionsRepository.state.value.downloads.first { it.id == itemId }
            assertTrue(expiredItem.needsUserLinkUpdate)
            assertTrue(expiredItem.downloadedBytes > 0L)

            val store = DownloadMetadataStore(File(ctx.filesDir, "dl_store"))
            val partialFile = File(store.load(itemId!!)!!.partialFilePath)
            assertTrue("Partial file must exist after expiry", partialFile.exists())

            // Try updating with mismatching file -> must fail and NEVER delete partial file
            val wrongLatch = CountDownLatch(1)
            var wrongOk = true
            ActionsRepository.updateDownloadLinkWithUrl(itemId, server.url("/wrong/video.mkv").toString()) { ok, _ ->
                wrongOk = ok
                wrongLatch.countDown()
            }
            assertTrue(awaitMainLatch(wrongLatch))
            assertFalse(wrongOk)
            assertTrue("Partial file MUST NOT be deleted without user confirmation", partialFile.exists())
            assertNotNull(ActionsRepository.state.value.downloads.first { it.id == itemId }.linkMismatchMessage)

            // Now update with matching link -> resumes and finishes Done without re-fetching completed segments
            val okLatch = CountDownLatch(1)
            var updateOk = false
            ActionsRepository.updateDownloadLinkWithUrl(itemId, server.url("/v2/video.mkv").toString()) { ok, _ ->
                updateOk = ok
                okLatch.countDown()
            }
            assertTrue(awaitMainLatch(okLatch))
            assertTrue(updateOk)

            val doneDeadline = System.currentTimeMillis() + 10_000L
            var done = false
            while (System.currentTimeMillis() < doneDeadline) {
                val cur = ActionsRepository.state.value.downloads.firstOrNull { it.id == itemId }
                if (cur?.state == DownloadItemState.Done) {
                    done = true
                    break
                }
                Thread.sleep(50)
            }
            assertTrue("Expected download to reach Done after Update link", done)
            // Verify /v2 did not re-fetch full [0..262143] segment
            val refetchedCompleted = v2Ranges.any { r ->
                val parts = r.removePrefix("bytes=").split("-")
                val s = parts[0].toLongOrNull() ?: -1L
                val e = parts.getOrNull(1)?.toLongOrNull() ?: -1L
                s == 0L && e >= 200_000L
            }
            assertFalse("Completed segment must not be re-fetched on resume; v2Ranges=$v2Ranges", refetchedCompleted)
        } finally {
            server.shutdown()
        }
    }
}
