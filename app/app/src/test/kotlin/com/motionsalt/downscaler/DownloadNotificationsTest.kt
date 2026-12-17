package com.motionsalt.downscaler

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import com.motionsalt.core.DownloadItem
import com.motionsalt.core.DownloadItemState
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.dl.DownloadActionReceiver
import com.motionsalt.downscaler.dl.DownloadNotifications
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DownloadNotificationsTest {
    private fun item(id: String, state: DownloadItemState, done: Long = 500, size: Long = 1000, speed: Long = 2048, order: Long = 0) =
        DownloadItem(id = id, jobId = "j", assetId = 1, assetName = "$id.mkv", saveName = "$id.mkv", sizeBytes = size,
            state = state, downloadedBytes = done, speedBps = speed, etaSeconds = 30, queueOrder = order)

    @Test fun `summary shows name percent speed eta and queue position`() {
        val s = DownloadNotifications.summarize(listOf(item("a", DownloadItemState.Downloading, order = 0), item("b", DownloadItemState.Queued, order = 1)))!!
        assertTrue(s.title.startsWith("a.mkv"))
        assertTrue(s.text, s.text.contains("50%"))
        assertTrue(s.text, s.text.contains("/s"))
        assertTrue(s.text, s.text.contains("ETA"))
        assertTrue(s.text, s.text.contains("1 of 2"))
    }

    @Test fun `no live downloads gives no notification`() {
        assertNull(DownloadNotifications.summarize(listOf(item("a", DownloadItemState.Done), item("b", DownloadItemState.Failed))))
    }

    @Test fun `running notification has Pause and Cancel, paused has Resume and Cancel`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val running = DownloadNotifications.buildProgress(ctx, listOf(item("a", DownloadItemState.Downloading)))!!
        assertEquals(listOf("Pause", "Cancel"), running.actions.map { it.title.toString() })
        assertEquals(100, running.extras.getInt("android.progressMax"))
        assertEquals(50, running.extras.getInt("android.progress"))
        val paused = DownloadNotifications.buildProgress(ctx, listOf(item("a", DownloadItemState.Paused)))!!
        assertEquals(listOf("Resume", "Cancel"), paused.actions.map { it.title.toString() })
    }

    @Test fun `channels are created with expected importance`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        DownloadNotifications.ensureChannels(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        assertEquals(NotificationManager.IMPORTANCE_LOW, nm.getNotificationChannel(DownloadNotifications.CHANNEL_PROGRESS).importance)
        assertNotNull(nm.getNotificationChannel(DownloadNotifications.CHANNEL_DONE))
        assertNotNull(nm.getNotificationChannel(DownloadNotifications.CHANNEL_FAILED))
    }

    @Test fun `receiver buttons pause resume and cancel without any UI`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        ActionsRepository.init(ctx)
        ActionsRepository.seedDownloadsForTest(listOf(item("r1", DownloadItemState.Downloading)))
        val r = DownloadActionReceiver()
        r.onReceive(ctx, Intent(DownloadNotifications.ACTION_PAUSE))
        assertEquals(DownloadItemState.Paused, ActionsRepository.state.value.downloads.first { it.id == "r1" }.state)
        r.onReceive(ctx, Intent(DownloadNotifications.ACTION_CANCEL).putExtra(DownloadNotifications.EXTRA_ID, "r1"))
        assertEquals(DownloadItemState.Cancelled, ActionsRepository.state.value.downloads.first { it.id == "r1" }.state)
    }
}
