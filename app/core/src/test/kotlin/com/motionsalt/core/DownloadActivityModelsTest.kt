package com.motionsalt.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DownloadActivityModelsTest {
    @Test
    fun parsesDownloadSnapshotAndNotificationForActiveTorrent() {
        val raw = JSONObject(
            """
            {
              "torrents": [
                {
                  "id": "tor1",
                  "name": "Example_Anime_Collection",
                  "is_magnet": true,
                  "status": "downloading",
                  "metadata": {"status": "ready", "name": "Example_Anime_Collection", "tracker_status": "working", "connected_peers": 24, "elapsed_s": 5.2, "timeout_s": 60.0},
                  "files": [
                    {"index": 0, "path": "Anime/Ep01.mkv", "filename": "Ep01.mkv", "size_bytes": 1000000, "kind": "video", "priority": 4, "selected": true, "downloaded_bytes": 640000, "pct": 64.0, "status": "downloading", "matched_subtitles": [{"path": "Anime/Ep01.en.srt", "filename": "Ep01.en.srt"}]}
                  ],
                  "progress": {
                    "pct": 64.0,
                    "downloaded_bytes": 640000,
                    "total_wanted_bytes": 1000000,
                    "shared_piece_overhead_bytes": 0,
                    "speed_bps": 8800000.0,
                    "peers": 24,
                    "elapsed_hms": "00:12:45",
                    "eta_s": 331.0,
                    "eta_hms": "00:05:31",
                    "current_file": {"filename": "Ep01.mkv", "pct": 64.0, "downloaded_bytes": 640000, "size_bytes": 1000000, "speed_bps": 8800000.0}
                  }
                }
              ],
              "batches": []
            }
            """.trimIndent(),
        )
        val snap = DownloadSnapshot.parse(raw)
        assertEquals(1, snap.torrents.size)
        val tor = snap.torrents[0]
        assertTrue(tor.active)
        assertEquals(24, tor.progress.peers)
        val notif = NotificationModel.from(
            SessionSnapshot(
                reachable = true,
                health = Health("1.0.0", "1.0.0", "s1", "r1", 10.0, null, "done", 100, null, null, 0, 50.0, 0),
                latestLine = "[03:15:02] PROGRESS Ep01.mkv — 64%",
                activeDownload = snap.activeNotification(),
            ),
        )
        assertEquals(NotifKind.JobRunning, notif.kind)
        assertEquals(64, notif.progress)
        assertFalse(notif.indeterminate)
        assertTrue(notif.title.contains("Downloading torrent"))
        assertTrue(notif.text.contains("Ep01.mkv"))
        assertTrue(notif.bigText!!.contains("PROGRESS"))
    }

    @Test
    fun unknownContentLengthBatchProducesIndeterminateProgressWithoutFakePercentage() {
        val raw = JSONObject(
            """
            {
              "torrents": [],
              "batches": [
                {
                  "id": "b1",
                  "source_type": "links",
                  "state": "downloading",
                  "items": [],
                  "selection": {"selected_count": 0, "total_count": 0, "selected_bytes": 0, "total_bytes": 0},
                  "progress": {"done_links": 0, "total_links": 1, "current_file": "stream.mkv", "pct": null, "bytes": 524288, "total_bytes": null, "speed_bps": 1048576.0},
                  "errors": []
                }
              ]
            }
            """.trimIndent(),
        )
        val snap = DownloadSnapshot.parse(raw)
        val dl = snap.activeNotification()!!
        assertNull(dl.pct)
        assertTrue(dl.indeterminate)
        val notif = NotificationModel.from(SessionSnapshot(reachable = true, activeDownload = dl))
        assertNull(notif.progress)
        assertTrue(notif.indeterminate)
    }
}
