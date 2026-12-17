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
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationInstrumentedTest {
    @get:Rule val perm: GrantPermissionRule = GrantPermissionRule.grant(android.Manifest.permission.POST_NOTIFICATIONS)

    private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun active() = ctx.getSystemService(NotificationManager::class.java).activeNotifications
        .firstOrNull { it.id == DownloadNotifications.NOTIF_ID_PROGRESS }

    private fun waitFor(ms: Long = 8000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(100) }
        return cond()
    }

    @Test fun notificationAppearsAndEachButtonWorks() {
        ActionsRepository.init(ctx)
        val item = DownloadItem(id = "direct:ins1", jobId = "direct", assetId = 0, assetName = "movie.mkv", saveName = "movie.mkv", sourceUrl = "http://127.0.0.1:9/movie.mkv",
            sizeBytes = 1000, state = DownloadItemState.Downloading, downloadedBytes = 400, speedBps = 4096, etaSeconds = 12)
        ActionsRepository.seedDownloadsForTest(listOf(item))

        assertTrue("progress notification must appear", waitFor { active() != null })
        val n = active()!!.notification
        assertEquals("movie.mkv", n.extras.getString("android.title")?.substringBefore(" (+"))
        assertEquals(40, n.extras.getInt("android.progress"))
        val titles = n.actions.map { it.title.toString() }
        assertEquals(listOf("Pause", "Cancel"), titles)

        n.actions[0].actionIntent.send()
        assertTrue("Pause button must pause", waitFor { ActionsRepository.state.value.downloads.first { it.id == "direct:ins1" }.state == DownloadItemState.Paused })
        assertTrue("notification now offers Resume", waitFor { active()?.notification?.actions?.firstOrNull()?.title?.toString() == "Resume" })

        active()!!.notification.actions[0].actionIntent.send()
        assertTrue("Resume button must leave Paused", waitFor { ActionsRepository.state.value.downloads.first { it.id == "direct:ins1" }.state != DownloadItemState.Paused })

        active()?.notification?.actions?.last()?.actionIntent?.send()
        assertTrue("Cancel button must cancel", waitFor { ActionsRepository.state.value.downloads.first { it.id == "direct:ins1" }.state == DownloadItemState.Cancelled })
        assertTrue("notification removed after cancel", waitFor { active() == null })
    }
}
