package com.motionsalt.core

data class SessionSnapshot(
    val reachable: Boolean = true,
    val failures: Int = 0,
    val health: Health? = null,
    val setup: SetupStatus? = null,
    val job: Job? = null,
    val latestLine: String? = null,
    val secondsSinceUpdate: Long = 0,
    val finishedJobId: String? = null,
    val colabHostAccountNickname: String? = null,
    val activeDownload: ActiveDownloadNotification? = null,
)

enum class NotifKind { Idle, Setup, JobRunning, Lost, Done }
enum class NotifAction { Open, Cancel, Disconnect, Reopen, OpenColab, StopColab, Pause, Resume }
enum class NotifChannel(val id: String) { Idle("session_idle"), Progress("session_progress"), Alert("session_events") }

data class NotificationModel(
    val kind: NotifKind,
    val title: String,
    val text: String,
    val bigText: String?,
    val progress: Int?,
    val indeterminate: Boolean,
    val channel: NotifChannel,
    val actions: List<NotifAction>,
) {
    companion object {
        private fun clip(s: String?, n: Int) = (s ?: "").replace('\n', ' ').trim().let {
            if (it.length <= n) it else it.take(n - 1) + "…"
        }

        fun speedText(bps: Double?): String? {
            if (bps == null || bps <= 0) return null
            val kb = bps / 1024.0
            val mb = kb / 1024.0
            return if (mb >= 1.0) "%.1f MB/s".format(mb) else "%.0f KB/s".format(kb)
        }

        fun from(s: SessionSnapshot): NotificationModel {
            val h = s.health
            if (!s.reachable || s.failures >= 3) {
                return NotificationModel(
                    NotifKind.Lost,
                    "Reconnecting to Colab…",
                    "Your job keeps running · last update ${s.secondsSinceUpdate}s ago",
                    s.latestLine?.let { clip(it, 260) },
                    null,
                    true,
                    NotifChannel.Progress,
                    listOf(NotifAction.Reopen),
                )
            }
            if (s.finishedJobId != null) {
                return NotificationModel(
                    NotifKind.Done,
                    "Downscale finished",
                    "Tap to view and download your result",
                    null,
                    null,
                    false,
                    NotifChannel.Alert,
                    listOf(NotifAction.Open),
                )
            }
            val job = s.job
            if (job != null && job.active) {
                val pct = job.pct?.toInt()?.coerceIn(0, 100)
                val op = job.stageTitle ?: if (job.state == "downloading") "Downloading" else "Processing"
                val fileLabel = job.currentFile ?: job.title
                val parts = buildList {
                    add(fileLabel)
                    speedText(job.speedBps)?.let { add(it) }
                    job.etaS?.let { add("ETA ${etaText(it)}") }
                }
                return NotificationModel(
                    NotifKind.JobRunning,
                    if (job.state == "queued") "Queued · $fileLabel" else "$op" + (pct?.let { " · $it%" } ?: ""),
                    parts.joinToString(" · "),
                    s.latestLine?.let { clip(it, 300) },
                    pct,
                    pct == null,
                    NotifChannel.Progress,
                    listOf(NotifAction.Open, NotifAction.Cancel, NotifAction.Disconnect),
                )
            }
            val dl = s.activeDownload
            if (dl != null) {
                val dlParts = buildList {
                    add(dl.label)
                    speedText(dl.speedBps)?.let { add(it) }
                    dl.etaS?.let { add("ETA ${etaText(it)}") }
                }
                val title = dl.operation + (dl.pct?.let { " · $it%" } ?: "")
                return NotificationModel(
                    NotifKind.JobRunning,
                    title,
                    dlParts.joinToString(" · "),
                    s.latestLine?.let { clip(it, 300) },
                    dl.pct,
                    dl.indeterminate,
                    NotifChannel.Progress,
                    // Android shows three actions at most: Pause or Resume only exists for torrents.
                    when (dl.operation) {
                        "Downloading torrent" -> listOf(NotifAction.Pause, NotifAction.Cancel, NotifAction.Open)
                        "Torrent paused" -> listOf(NotifAction.Resume, NotifAction.Cancel, NotifAction.Open)
                        else -> listOf(NotifAction.Cancel, NotifAction.Open)
                    },
                )
            }
            if (h != null && h.setupState == "running") {
                val st = s.setup?.running?.title ?: "Setting up"
                val setupText = clip(s.latestLine, 80)
                return NotificationModel(
                    NotifKind.Setup,
                    "Setting up · $st",
                    setupText,
                    null,
                    h.setupPercent.coerceIn(0, 100),
                    false,
                    NotifChannel.Progress,
                    listOf(NotifAction.Open),
                )
            }
            val colabNick = s.colabHostAccountNickname
            if (h == null && colabNick != null) {
                return NotificationModel(
                    NotifKind.Idle,
                    "Colab session active ($colabNick)",
                    "Running in background · Tap to open Colab",
                    null,
                    null,
                    false,
                    NotifChannel.Idle,
                    listOf(NotifAction.OpenColab, NotifAction.StopColab),
                )
            }
            val gpu = h?.gpu?.name ?: "CPU mode"
            val state = when {
                h == null -> "Connecting"
                h.setupState != "done" -> "Setup needed"
                else -> "Ready"
            }
            val text = if (colabNick != null) "$gpu · $state · Colab ($colabNick)" else "$gpu · $state"
            val actions = if (colabNick != null) listOf(NotifAction.OpenColab, NotifAction.Disconnect) else listOf(NotifAction.Open, NotifAction.Disconnect)
            return NotificationModel(NotifKind.Idle, "Connected to Colab", text, null, null, false, NotifChannel.Idle, actions)
        }

        fun etaText(seconds: Double): String {
            val s = seconds.toInt().coerceAtLeast(0)
            return when {
                s < 60 -> "${s}s"
                s < 3600 -> "${(s + 30) / 60}m"
                else -> "${s / 3600}h ${(s % 3600) / 60}m"
            }
        }
    }
}
