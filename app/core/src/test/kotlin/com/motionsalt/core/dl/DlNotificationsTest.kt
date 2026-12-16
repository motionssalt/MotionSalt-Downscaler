package com.motionsalt.core.dl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlNotificationsTest {
    private fun snap(
        state: DlState = DlState.DOWNLOADING, total: Long? = 1000, done: Long = 420, speed: Double = 2_000_000.0, eta: Double? = 90.0,
        conns: Int = 4, name: String = "Episode_08.mkv", id: String = "a", resumable: Boolean = true,
        verify: DlVerify = DlVerify.NOT_RUN, msg: String? = null, elapsed: Long = 125_000,
    ) = DlSnapshot(id, name, state, total, done, speed, eta, conns, resumable, verify, null, msg, elapsed)

    @Test fun determinateProgressShowsRealPercentSpeedEtaAndConnections() {
        val n = DlNotifications.progress(snap(), filesDone = 2, filesTotal = 6, latestLine = "Episode_08.mkv — 42%")
        assertEquals("Downloading · 42%", n.title); assertEquals("Episode_08.mkv", n.text)
        assertEquals(42, n.progress); assertFalse(n.indeterminate); assertTrue(n.ongoing)
        assertEquals(DlChannels.DOWNLOADS, n.channelId)
        val big = n.bigText!!
        assertTrue(big, big.contains("1.9 MB/s") && big.contains("ETA 2m") && big.contains("2 of 6 files") && big.contains("4 connections") && big.contains("Episode_08.mkv — 42%"))
        assertEquals(listOf(DlNotifAction.PAUSE, DlNotifAction.CANCEL), n.actions)
    }

    @Test fun unknownTotalIsIndeterminateAndNeverInventsAPercentage() {
        val n = DlNotifications.progress(snap(total = null, done = 5_000_000, eta = null))
        assertTrue(n.indeterminate); assertEquals(null, n.progress)
        assertEquals("Downloading", n.title)
        assertTrue(n.bigText!!.contains("4.8 MB so far"))
        assertFalse(n.title.contains("%"))
    }

    @Test fun etaIsOmittedWhenNotComputable() {
        assertEquals(null, DlNotifications.eta(null)); assertEquals(null, DlNotifications.eta(0.0)); assertEquals(null, DlNotifications.eta(Double.NaN))
        assertEquals("45s", DlNotifications.eta(45.0)); assertEquals("2m", DlNotifications.eta(90.0)); assertEquals("1h 1m", DlNotifications.eta(3700.0))
        assertFalse(DlNotifications.progress(snap(eta = null)).bigText!!.contains("ETA"))
    }

    @Test fun pausedWaitingAndReconnectingAreHonestStatesWithRightButtons() {
        val p = DlNotifications.progress(snap(state = DlState.PAUSED, speed = 0.0, eta = null))
        assertEquals("Paused · 42%", p.title); assertEquals(listOf(DlNotifAction.RESUME, DlNotifAction.CANCEL), p.actions); assertFalse(p.bigText!!.contains("MB/s"))
        val w = DlNotifications.progress(snap(state = DlState.WAITING_FOR_NETWORK, speed = 0.0, eta = null, conns = 0))
        assertTrue(w.title.startsWith("Waiting for network")); assertFalse(w.bigText!!.contains("ETA")); assertTrue(w.actions.contains(DlNotifAction.PAUSE))
        val r = DlNotifications.progress(snap(state = DlState.RECONNECTING, speed = 0.0, eta = null, conns = 0))
        assertTrue(r.title.startsWith("Reconnecting"))
    }

    @Test fun connectingAndVerifyingAreIndeterminate() {
        assertTrue(DlNotifications.progress(snap(state = DlState.CONNECTING, done = 0)).indeterminate)
        val v = DlNotifications.progress(snap(state = DlState.VERIFYING, done = 1000)); assertTrue(v.indeterminate); assertEquals("Verifying…", v.title)
    }

    @Test fun noPauseButtonWhenServerCannotResume() {
        val n = DlNotifications.progress(snap(resumable = false))
        assertEquals(listOf(DlNotifAction.CANCEL), n.actions); assertTrue(n.bigText!!.contains("server can't resume"))
    }

    @Test fun lockScreenPublicVersionHasOperationOnlyNoFileName() {
        val n = DlNotifications.progress(snap(name = "Private Holiday Video.mkv"))
        assertEquals("Downloading", n.publicTitle); assertFalse(n.publicTitle.contains("Private"))
        assertEquals("Download complete", DlNotifications.complete(snap(state = DlState.COMPLETE, name = "Private Holiday Video.mkv")).publicTitle)
    }

    @Test fun completionShowsSizeTimeAndVerificationAndGoesToResultsChannel() {
        val n = DlNotifications.complete(snap(state = DlState.COMPLETE, total = 8_500_000, done = 8_500_000, verify = DlVerify.OK_CHECKSUM, elapsed = 125_000))
        assertEquals(DlChannels.RESULTS, n.channelId); assertFalse(n.ongoing); assertEquals(listOf(DlNotifAction.OPEN), n.actions)
        val b = n.bigText!!
        assertTrue(b, b.contains("8.1 MB") && b.contains("2m 5s") && b.contains("checksum match"))
        assertTrue(DlNotifications.complete(snap(state = DlState.COMPLETE, verify = DlVerify.OK_SIZE_ONLY)).bigText!!.contains("no checksum available"))
    }

    @Test fun failureIsPlainLanguageWithRetryAndNoTraceback() {
        val n = DlNotifications.failed(snap(state = DlState.FAILED, msg = "Network was lost for too long. Resume to continue where it stopped."))
        assertEquals(listOf(DlNotifAction.RETRY), n.actions); assertEquals(DlChannels.RESULTS, n.channelId)
        assertTrue(n.bigText!!.contains("Network was lost")); assertTrue(n.bigText!!.contains("Finished parts are kept"))
        val leaky = DlNotifications.failed(snap(state = DlState.FAILED, msg = "java.io.IOException at https://abc.trycloudflare.com/api/v1/files/j1/x.mkv?token=SECRET123 Bearer abcdef"))
        assertFalse(leaky.bigText!!.contains("trycloudflare") || leaky.bigText!!.contains("SECRET123") || leaky.bigText!!.contains("abcdef"))
    }

    @Test fun cancelledIsShortAndHasNoProgressBar() {
        val n = DlNotifications.cancelled(snap(state = DlState.CANCELLED))
        assertEquals("Download cancelled", n.title); assertEquals(null, n.progress); assertFalse(n.ongoing); assertTrue(n.actions.isEmpty())
    }

    @Test fun batchSummaryOnlyWhenAllFinishedAndCountsFailures() {
        val items = (1..6).map { snap(state = DlState.COMPLETE, id = "f$it", name = "Ep$it.mkv", total = 1000, done = 1000) }.toMutableList()
        assertEquals("6 of 6 downloaded", DlNotifications.batchSummary("b1", items)!!.title)
        items[2] = snap(state = DlState.FAILED, id = "f3", name = "Ep3.mkv")
        val s = DlNotifications.batchSummary("b1", items)!!
        assertEquals("5 of 6 downloaded, 1 failed", s.title); assertTrue(s.actions.contains(DlNotifAction.RETRY))
        items[4] = snap(state = DlState.DOWNLOADING, id = "f5")
        assertEquals("no summary while something still runs", null, DlNotifications.batchSummary("b1", items))
    }

    @Test fun groupingKeyIsCarriedForPerFileNotifications() {
        assertEquals("batch-1", DlNotifications.progress(snap(), group = "batch-1").group)
        assertEquals("batch-1", DlNotifications.complete(snap(state = DlState.COMPLETE), group = "batch-1").group)
    }

    @Test fun fileNamesAndLogLinesAreScrubbedOfSecrets() {
        assertEquals("video.mkv", DlNotifications.safeName("video.mkv?token=abc&sig=zzz"))
        assertFalse(DlNotifications.safeName("see https://x.trycloudflare.com/a b.mkv").contains("trycloudflare"))
        assertFalse(DlNotifications.safeText("code MSD1.abcdefghijklmnop joined").contains("abcdefghijklmnop"))
        val pat = "github_pat_FAKE" + "A".repeat(40)
        assertFalse(DlNotifications.safeText("using $pat now").contains("FAKE"))
        assertEquals(80, DlNotifications.safeName("x".repeat(300)).length)
    }

    // ---- throttle ----------------------------------------------------------------------------------------------------
    @Test fun throttleLimitsToOnePerSecondAndSkipsUnchangedContent() {
        var now = 0L
        val t = DlNotifThrottle(1000) { now }
        assertTrue(t.admit(DlNotifications.progress(snap(done = 100))))
        now = 100; assertFalse("too soon", t.admit(DlNotifications.progress(snap(done = 200))))
        now = 600; assertFalse("still too soon", t.admit(DlNotifications.progress(snap(done = 300))))
        now = 1100; assertTrue("interval elapsed and content changed", t.admit(DlNotifications.progress(snap(done = 400))))
        now = 3000; assertFalse("identical content is never reposted", t.admit(DlNotifications.progress(snap(done = 400))))
    }

    @Test fun stateChangesAreNeverDelayedSoButtonsAreNeverStale() {
        var now = 0L
        val t = DlNotifThrottle(1000) { now }
        assertTrue(t.admit(DlNotifications.progress(snap())))
        now = 50; assertTrue("pause must show Resume immediately", t.admit(DlNotifications.progress(snap(state = DlState.PAUSED, speed = 0.0, eta = null))))
        now = 80; assertTrue("resume must show Pause immediately", t.admit(DlNotifications.progress(snap())))
    }

    @Test fun heldBackUpdateIsDeliveredLaterThroughDue() {
        var now = 0L
        val t = DlNotifThrottle(1000) { now }
        assertTrue(t.admit(DlNotifications.progress(snap(done = 100))))
        now = 200; assertFalse(t.admit(DlNotifications.progress(snap(done = 900))))
        assertTrue(t.due().isEmpty())
        now = 1200
        val due = t.due(); assertEquals(1, due.size); assertEquals(90, due[0].progress)
        assertTrue(t.due().isEmpty())
    }

    @Test fun terminalNotificationsBypassTheThrottle() {
        var now = 0L
        val t = DlNotifThrottle(1000) { now }
        assertTrue(t.admit(DlNotifications.progress(snap())))
        now = 10; assertTrue(t.admit(DlNotifications.complete(snap(state = DlState.COMPLETE))))
        assertNotNull(DlNotifications.failed(snap(state = DlState.FAILED)))
    }

    @Test fun eachJobHasItsOwnThrottleSlot() {
        var now = 0L
        val t = DlNotifThrottle(1000) { now }
        assertTrue(t.admit(DlNotifications.progress(snap(id = "a", done = 100))))
        now = 10; assertTrue(t.admit(DlNotifications.progress(snap(id = "b", done = 100))))
    }
}
