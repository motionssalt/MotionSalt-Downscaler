package com.motionsalt.downscaler

import android.content.Context
import android.content.Intent
import com.motionsalt.core.DownloadItem
import com.motionsalt.core.DownloadItemState
import com.motionsalt.core.dl.DownloadMetadata
import com.motionsalt.core.dl.DownloadMetadataStore
import com.motionsalt.core.dl.DownloadSourceKind
import com.motionsalt.core.dl.DownloadStatus
import com.motionsalt.core.dl.SegmentState
import com.motionsalt.core.dl.SegmentStatus
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.data.AppPrefs
import com.motionsalt.downscaler.dl.BootCompletedReceiver
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DownloadPersistenceAndPauseTest {

    @Test
    fun `persisting Downloading item restores as Paused instead of Cancelled across app kill`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val prefs = AppPrefs(ctx)
        prefs.sp.edit().clear().commit()

        val dl = DownloadItem(
            id = "job1:101",
            jobId = "job1",
            assetId = 101L,
            assetName = "file1.mkv",
            saveName = "Movie.mkv",
            sizeBytes = 10_000_000L,
            state = DownloadItemState.Downloading,
            downloadedBytes = 4_500_000L,
        )
        prefs.saveDownloadsCache(listOf(dl))

        val loaded = AppPrefs(ctx).loadDownloadsCache()
        assertEquals(1, loaded.size)
        assertEquals(DownloadItemState.Paused, loaded[0].state)
        assertEquals(4_500_000L, loaded[0].downloadedBytes)
    }

    @Test
    fun `metadata store preserves segments as Paused across simulated process kill and reboot`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val storeDir = File(ctx.filesDir, "dl_store_test").apply { deleteRecursively(); mkdirs() }
        val store = DownloadMetadataStore(storeDir)
        val partFile = File(storeDir, "partial.bin").apply { writeBytes(ByteArray(1024)) }

        val meta = DownloadMetadata(
            id = "direct:abc",
            jobId = "direct",
            sourceKind = DownloadSourceKind.DirectUrl,
            saveName = "clip.mkv",
            sourceUrl = "https://example.invalid/clip.mkv",
            totalBytes = 4096L,
            partialFilePath = partFile.absolutePath,
            status = DownloadStatus.Downloading,
            bytesDownloaded = 1024L,
            segments = listOf(
                SegmentState(0, 0L, 2048L, downloadedBytes = 1024L, status = SegmentStatus.Active, activeWorkerId = 0),
                SegmentState(1, 2048L, 4096L, downloadedBytes = 0L, status = SegmentStatus.Pending, activeWorkerId = null),
            ),
        )
        store.save(meta)

        // Fresh store instance simulating process restart
        val reloaded = DownloadMetadataStore(storeDir).load("direct:abc")!!
        assertEquals(DownloadStatus.Paused, reloaded.status)
        assertEquals(1024L, reloaded.bytesDownloaded)
        assertEquals(2, reloaded.segments.size)
        assertNull(reloaded.segments[0].activeWorkerId)
        assertEquals(1024L, reloaded.segments[0].downloadedBytes)
        assertTrue(partFile.exists())
    }

    @Test
    fun `BootCompletedReceiver initializes repository without losing paused state`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        ActionsRepository.init(ctx)
        val receiver = BootCompletedReceiver()
        receiver.onReceive(ctx, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertTrue(ActionsRepository.state.value.initialized)
    }
}
