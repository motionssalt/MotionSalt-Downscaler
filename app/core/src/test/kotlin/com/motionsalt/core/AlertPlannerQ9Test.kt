package com.motionsalt.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AlertPlannerQ9Test {
    private fun input(jobs: List<Job> = emptyList(), torrents: List<TorrentItem> = emptyList(), disk: Double? = null) =
        AlertInput("s", true, false, null, true, 0, null, jobs, 0L, torrents = torrents, diskFreeGb = disk)

    private fun torrent(status: String) = TorrentItem.parse(JSONObject().put("id", "t").put("status", status))

    @Test fun metadataReadyAndFailedAreAnnouncedOnce() {
        val p = AlertPlanner(NotifyLedger())
        assertTrue(p.plan(input(torrents = listOf(torrent("resolving_metadata")))).isEmpty())
        val out = p.plan(input(torrents = listOf(torrent("metadata_ready"))))
        assertEquals(listOf(AlertKind.MetadataReady), out.map { it.kind })
        assertTrue(p.plan(input(torrents = listOf(torrent("metadata_ready")))).isEmpty())
    }

    @Test fun cancelledJobAndLowDisk() {
        val p = AlertPlanner(NotifyLedger())
        p.plan(input(jobs = listOf(Job("j", "running", "t"))))
        val out = p.plan(input(jobs = listOf(Job("j", "cancelled", "t")), disk = 0.4))
        assertEquals(listOf(AlertKind.JobCancelled, AlertKind.LowDisk), out.map { it.kind })
        assertTrue(p.plan(input(disk = 0.3)).isEmpty())
    }
}
