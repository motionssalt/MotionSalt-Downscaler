package com.motionsalt.downscaler

import android.app.NotificationManager
import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.motionsalt.core.DownloadItem
import com.motionsalt.core.DownloadItemState
import com.motionsalt.downscaler.data.ActionsRepository
import com.motionsalt.downscaler.dl.DownloadNotifications
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationInstrumentedTest {
    @get:Rule
    val perm: GrantPermissionRule = GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)

    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val nm: NotificationManager get() = ctx.getSystemService(NotificationManager::class.java)

    private fun activeProgress() = nm.activeNotifications
        .firstOrNull { it.id == DownloadNotifications.NOTIF_ID_PROGRESS }

    private fun waitFor(ms: Long = 8000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(100)
        }
        return cond()
    }

    @After
    fun cleanup() {
        listOf("ins:1", "ins:2", "done:1", "fail:1").forEach {
            runCatching { ActionsRepository.removeDownload(it) }
        }
        runCatching { nm.cancelAll() }
    }

    @Test
    fun notificationAppearsAndEachButtonWorks() {
        ActionsRepository.init(ctx)
        val item1 = DownloadItem(
            id = "ins:1",
            jobId = "ins",
            assetId = 1,
            assetName = "movie.mkv",
            saveName = "movie.mkv",
            sizeBytes = 1000,
            state = DownloadItemState.Downloading,
            downloadedBytes = 400,
            speedBps = 4096,
            etaSeconds = 12,
            queueOrder = 0L,
        )
        val item2 = DownloadItem(
            id = "ins:2",
            jobId = "ins",
            assetId = 2,
            assetName = "episode2.mkv",
            saveName = "episode2.mkv",
            sizeBytes = 2000,
            state = DownloadItemState.Queued,
            queueOrder = 1L,
        )
        ActionsRepository.seedDownloadsForTest(listOf(item1, item2))
        assertTrue("progress notification must appear", waitFor { activeProgress() != null })

        val n = activeProgress()!!.notification
        val title = n.extras.getString("android.title").orEmpty()
        val text = n.extras.getCharSequence("android.text")?.toString().orEmpty()
        assertTrue("Title '$title' should mention movie.mkv", title.startsWith("movie.mkv"))
        assertTrue("Text '$text' should contain 40%", text.contains("40%"))
        assertTrue("Text '$text' should contain speed", text.contains("/s"))
        assertTrue("Text '$text' should contain ETA", text.contains("ETA"))
        assertTrue("Text '$text' should contain queue pos 1 of 2", text.contains("1 of 2"))
        assertEquals(40, n.extras.getInt("android.progress"))
        assertEquals(listOf("Pause", "Cancel"), n.actions.map { it.title.toString() })

        // Pause button must pause even without UI open
        n.actions[0].actionIntent.send()
        assertTrue("Pause button must pause", waitFor {
            ActionsRepository.state.value.downloads.first { it.id == "ins:1" }.state == DownloadItemState.Paused
        })
        assertTrue("notification now offers Resume", waitFor {
            activeProgress()?.notification?.actions?.firstOrNull()?.title?.toString() == "Resume"
        })

        // Resume button must leave Paused state
        activeProgress()!!.notification.actions[0].actionIntent.send()
        assertTrue("Resume button must leave Paused", waitFor {
            ActionsRepository.state.value.downloads.firstOrNull { it.id == "ins:1" }?.state != DownloadItemState.Paused
        })

        // Remove ins:2 so ins:1 is the sole live item, re-seed as Paused, then verify Cancel removes it & clears notification
        ActionsRepository.removeDownload("ins:2")
        ActionsRepository.seedDownloadsForTest(listOf(item1.copy(state = DownloadItemState.Paused)))
        assertTrue("notification present before Cancel", waitFor { activeProgress() != null })
        activeProgress()!!.notification.actions.last().actionIntent.send()
        assertTrue("Cancel button must cancel", waitFor {
            ActionsRepository.state.value.downloads.first { it.id == "ins:1" }.state == DownloadItemState.Cancelled
        })
        assertTrue("notification removed after cancel", waitFor { activeProgress() == null })
    }

    @Test
    fun separateFinishedAndFailedNotificationsPostOnExpectedChannels() {
        DownloadNotifications.ensureChannels(ctx)
        assertNotNull(nm.getNotificationChannel(DownloadNotifications.CHANNEL_PROGRESS))
        assertNotNull(nm.getNotificationChannel(DownloadNotifications.CHANNEL_DONE))
        assertNotNull(nm.getNotificationChannel(DownloadNotifications.CHANNEL_FAILED))

        val doneItem = DownloadItem(
            id = "done:1",
            jobId = "j",
            assetId = 10,
            assetName = "finished.mkv",
            saveName = "finished.mkv",
            sizeBytes = 1000,
            state = DownloadItemState.Done,
        )
        val failedItem = DownloadItem(
            id = "fail:1",
            jobId = "j",
            assetId = 11,
            assetName = "broken.mkv",
            saveName = "broken.mkv",
            sizeBytes = 1000,
            state = DownloadItemState.Failed,
            error = "HTTP 503",
        )
        DownloadNotifications.notifyDone(ctx, doneItem)
        DownloadNotifications.notifyFailed(ctx, failedItem)

        val doneId = DownloadNotifications.idFor("done", doneItem.id)
        val failId = DownloadNotifications.idFor("failed", failedItem.id)
        assertNotEquals(doneId, failId)
        assertTrue("Finished notification must appear", waitFor { nm.activeNotifications.any { it.id == doneId } })
        assertTrue("Failed notification must appear", waitFor { nm.activeNotifications.any { it.id == failId } })
        assertEquals(
            DownloadNotifications.CHANNEL_DONE,
            nm.activeNotifications.first { it.id == doneId }.notification.channelId,
        )
        assertEquals(
            DownloadNotifications.CHANNEL_FAILED,
            nm.activeNotifications.first { it.id == failId }.notification.channelId,
        )
    }
}
