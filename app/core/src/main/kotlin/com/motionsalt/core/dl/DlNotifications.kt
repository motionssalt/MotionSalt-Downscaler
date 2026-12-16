package com.motionsalt.core.dl

/**
 * Pure logic that turns download state into notification content. No Android types, so it is unit-tested on the JVM.
 * The Android layer (DownloadService) only maps [DlNotification] onto Notification.Builder.
 *
 * Rules implemented here (from the brief, "PROGRESS AND DOWNLOAD NOTIFICATIONS"):
 *  - real numbers only; unknown total -> indeterminate bar, never an invented percentage;
 *  - honest "Paused", "Waiting for network", "Reconnecting" states, never a frozen-looking percentage;
 *  - progress goes to the silent Downloads channel; completion, failure, cancellation and batch summaries go to Results and alerts;
 *  - one summary per batch ("6 of 6 downloaded, 1 failed"), per-file notifications grouped under it;
 *  - lock screen: public version shows only the operation and the bar, no file names;
 *  - nothing sensitive: URLs, connection codes, tokens and query strings are scrubbed from every string.
 */
object DlChannels {
    /** Silent, low importance, ongoing progress for the phone downloader. */
    const val DOWNLOADS = "downloads"
    /** Existing "Results and alerts" channel id (finished, failed, cancelled, needs attention). */
    const val RESULTS = "session_events"
}

enum class DlNotifAction { PAUSE, RESUME, CANCEL, RETRY, OPEN }
enum class DlNotifKind { PROGRESS, COMPLETE, FAILED, CANCELLED, BATCH_SUMMARY }

data class DlNotification(
    /** Stable per-job tag; the Android layer uses it with a fixed notification id so updates happen in place. */
    val tag: String,
    val kind: DlNotifKind,
    val channelId: String,
    val title: String,
    val text: String,
    val bigText: String?,
    /** 0..100, or null when [indeterminate] or when no bar applies. */
    val progress: Int?,
    val indeterminate: Boolean,
    val ongoing: Boolean,
    val actions: List<DlNotifAction>,
    /** Lock-screen version: operation and bar only. */
    val publicTitle: String,
    val group: String? = null,
    val state: DlState? = null,
) {
    /** Everything that is shown; used to decide whether a repost would change anything. */
    fun shownContent() = listOf(title, text, bigText, progress, indeterminate, actions, ongoing, kind)
}

object DlNotifications {
    private val url = Regex("\\b(?:https?|wss?)://\\S+", RegexOption.IGNORE_CASE)
    private val code = Regex("MSD1\\.[A-Za-z0-9_-]+")
    private val query = Regex("\\?[^\\s]*")
    private val bearer = Regex("(?i)(bearer|token|authorization)[=: ]+\\S+")
    private val ghPat = Regex("github_pat_[A-Za-z0-9_]+|gh[pousr]_[A-Za-z0-9]{20,}")

    /** For file names: remove anything that could carry a secret but keep ordinary long names intact. */
    fun safeName(raw: String?): String {
        var t = (raw ?: "").replace('\n', ' ').trim()
        t = url.replace(t, "[link]"); t = code.replace(t, "[code]"); t = ghPat.replace(t, "[secret]"); t = bearer.replace(t, "[secret]")
        t = query.replace(t, "")
        return clip(t, 80)
    }

    /** For free text (log lines, messages): additionally drop long opaque strings. */
    fun safeText(raw: String?, max: Int = 200): String {
        var t = (raw ?: "").replace('\n', ' ').trim()
        t = url.replace(t, "[link]"); t = code.replace(t, "[code]"); t = ghPat.replace(t, "[secret]"); t = bearer.replace(t, "[secret]")
        t = Regex("\\b[A-Za-z0-9_-]{40,}\\b").replace(t, "[secret]")
        return clip(t, max)
    }

    private fun clip(s: String, n: Int) = if (s.length <= n) s else s.take(n - 1) + "…"

    fun bytes(b: Long): String {
        if (b < 1024) return "$b B"
        val kb = b / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1f MB".format(mb)
        return "%.2f GB".format(mb / 1024.0)
    }

    fun speed(bps: Double): String? = if (bps <= 0) null else bytes(bps.toLong()) + "/s"

    fun eta(seconds: Double?): String? {
        if (seconds == null || seconds <= 0 || seconds.isNaN() || seconds.isInfinite()) return null
        val s = seconds.toInt()
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${(s + 30) / 60}m"
            else -> "${s / 3600}h ${(s % 3600) / 60}m"
        }
    }

    fun duration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return when {
            s < 60 -> "${s}s"
            s < 3600 -> "${s / 60}m ${s % 60}s"
            else -> "${s / 3600}h ${(s % 3600) / 60}m"
        }
    }

    fun progress(s: DlSnapshot, filesDone: Int = 0, filesTotal: Int = 1, latestLine: String? = null, group: String? = null): DlNotification {
        val name = safeName(s.name)
        val total = s.totalBytes
        val determinate = total != null && total > 0
        val pct = if (determinate) s.pct else null
        val (title, indeterminate, actions) = when (s.state) {
            DlState.QUEUED -> Triple("Queued", true, listOf(DlNotifAction.CANCEL))
            DlState.CONNECTING -> Triple("Connecting…", true, listOf(DlNotifAction.CANCEL))
            DlState.DOWNLOADING -> Triple("Downloading" + (pct?.let { " · $it%" } ?: ""), !determinate,
                if (s.resumable) listOf(DlNotifAction.PAUSE, DlNotifAction.CANCEL) else listOf(DlNotifAction.CANCEL))
            DlState.WAITING_FOR_NETWORK -> Triple("Waiting for network" + (pct?.let { " · $it%" } ?: ""), !determinate, listOf(DlNotifAction.PAUSE, DlNotifAction.CANCEL))
            DlState.RECONNECTING -> Triple("Reconnecting…" + (pct?.let { " · $it%" } ?: ""), !determinate, listOf(DlNotifAction.PAUSE, DlNotifAction.CANCEL))
            DlState.PAUSED -> Triple("Paused" + (pct?.let { " · $it%" } ?: ""), false, listOf(DlNotifAction.RESUME, DlNotifAction.CANCEL))
            DlState.VERIFYING -> Triple("Verifying…", true, listOf(DlNotifAction.CANCEL))
            else -> Triple("Download", true, listOf(DlNotifAction.CANCEL))
        }
        val line1 = buildList {
            if (s.state == DlState.DOWNLOADING) {
                speed(s.speedBps)?.let { add(it) }
                eta(s.etaS)?.let { add("ETA $it") }
            }
            if (determinate) add("${bytes(s.doneBytes)} of ${bytes(total!!)}") else add(bytes(s.doneBytes) + " so far")
        }.joinToString(" · ")
        val line2 = buildList {
            if (filesTotal > 1) add("$filesDone of $filesTotal files")
            if (s.state == DlState.DOWNLOADING && s.connections > 0) add("${s.connections} connection" + if (s.connections == 1) "" else "s")
            if (!s.resumable && s.state == DlState.DOWNLOADING) add("server can't resume")
        }.joinToString(" · ")
        val log = latestLine?.let { safeText(it) }?.takeIf { it.isNotBlank() }
        val big = listOf(line1, line2, log ?: "").filter { it.isNotBlank() }.joinToString("\n")
        val showPct = if (s.state == DlState.CONNECTING || s.state == DlState.VERIFYING || s.state == DlState.QUEUED) null else pct
        return DlNotification(
            tag = "dl:${s.id}", kind = DlNotifKind.PROGRESS, channelId = DlChannels.DOWNLOADS,
            title = title, text = name, bigText = big,
            progress = if (indeterminate) null else showPct, indeterminate = indeterminate,
            ongoing = true, actions = actions,
            publicTitle = title.substringBefore(" · "), group = group, state = s.state,
        )
    }

    fun complete(s: DlSnapshot, group: String? = null): DlNotification {
        val name = safeName(s.name)
        val verified = when (s.verify) {
            DlVerify.OK_CHECKSUM -> "Verified: size and checksum match"
            DlVerify.OK_SIZE_ONLY -> "Verified: size matches (no checksum available)"
            DlVerify.MISMATCH -> "Integrity check failed"
            DlVerify.NOT_RUN -> "Not verified"
        }
        val size = bytes(s.totalBytes ?: s.doneBytes)
        return DlNotification(
            tag = "dl-done:${s.id}", kind = DlNotifKind.COMPLETE, channelId = DlChannels.RESULTS,
            title = "Download complete", text = name,
            bigText = "$name\n$size · took ${duration(s.elapsedMs)}\n$verified",
            progress = null, indeterminate = false, ongoing = false, actions = listOf(DlNotifAction.OPEN),
            publicTitle = "Download complete", group = group, state = DlState.COMPLETE,
        )
    }

    fun failed(s: DlSnapshot, group: String? = null): DlNotification {
        val reason = safeText(s.message ?: "The download stopped. Tap Retry to continue.")
        return DlNotification(
            tag = "dl-fail:${s.id}", kind = DlNotifKind.FAILED, channelId = DlChannels.RESULTS,
            title = "Download failed", text = safeName(s.name), bigText = reason + (if (s.resumable) "\nFinished parts are kept." else ""),
            progress = null, indeterminate = false, ongoing = false, actions = listOf(DlNotifAction.RETRY),
            publicTitle = "Download failed", group = group, state = DlState.FAILED,
        )
    }

    fun cancelled(s: DlSnapshot, group: String? = null) = DlNotification(
        tag = "dl-cancel:${s.id}", kind = DlNotifKind.CANCELLED, channelId = DlChannels.RESULTS,
        title = "Download cancelled", text = safeName(s.name), bigText = null,
        progress = null, indeterminate = false, ongoing = false, actions = emptyList(),
        publicTitle = "Download cancelled", group = group, state = DlState.CANCELLED,
    )

    /** One summary per batch, only once every item is finished. Returns null while anything is still running. */
    fun batchSummary(batchId: String, items: List<DlSnapshot>): DlNotification? {
        if (items.isEmpty() || items.any { !it.state.terminal }) return null
        val ok = items.count { it.state == DlState.COMPLETE }
        val failed = items.count { it.state == DlState.FAILED }
        val cancelled = items.count { it.state == DlState.CANCELLED }
        val title = buildString {
            append("$ok of ${items.size} downloaded")
            if (failed > 0) append(", $failed failed")
            if (cancelled > 0) append(", $cancelled cancelled")
        }
        val bytes = items.filter { it.state == DlState.COMPLETE }.sumOf { it.totalBytes ?: it.doneBytes }
        val lines = items.take(6).joinToString("\n") { (if (it.state == DlState.COMPLETE) "Done  " else if (it.state == DlState.FAILED) "Failed  " else "Cancelled  ") + safeName(it.name) } +
            if (items.size > 6) "\n+${items.size - 6} more" else ""
        return DlNotification(
            tag = "dl-batch:$batchId", kind = DlNotifKind.BATCH_SUMMARY, channelId = DlChannels.RESULTS,
            title = title, text = if (ok > 0) bytes(bytes) + " saved" else "Nothing was saved", bigText = lines,
            progress = null, indeterminate = false, ongoing = false,
            actions = if (failed > 0) listOf(DlNotifAction.RETRY) else listOf(DlNotifAction.OPEN),
            publicTitle = title, group = batchId, state = null,
        )
    }
}

/**
 * Update throttle: at most about one post per interval per tag, and only when the content really changed.
 * State changes (downloading -> paused, waiting -> resumed, ...) and action changes are never delayed, so the buttons are never stale.
 */
class DlNotifThrottle(private val minIntervalMs: Long = 1000, private val clock: () -> Long = System::currentTimeMillis) {
    private class Last(var at: Long, var content: List<Any?>, var state: DlState?, var actions: List<DlNotifAction>, var kind: DlNotifKind)
    private val last = HashMap<String, Last>()
    private val pending = HashMap<String, DlNotification>()

    /** Returns true when [n] should be posted now. */
    @Synchronized fun admit(n: DlNotification): Boolean {
        val now = clock()
        val l = last[n.tag]
        val content = n.shownContent()
        if (l == null) { remember(n, now); return true }
        if (l.content == content) { pending.remove(n.tag); return false }
        val urgent = n.kind != DlNotifKind.PROGRESS || l.kind != n.kind || l.state != n.state || l.actions != n.actions
        if (urgent || now - l.at >= minIntervalMs) { remember(n, now); return true }
        pending[n.tag] = n
        return false
    }

    /** Held-back updates whose interval has elapsed. Call from a periodic tick so the last update is never lost. */
    @Synchronized fun due(): List<DlNotification> {
        val now = clock()
        val out = ArrayList<DlNotification>()
        for ((tag, n) in pending.toMap()) {
            val l = last[tag] ?: continue
            if (now - l.at >= minIntervalMs) { remember(n, now); pending.remove(tag); out.add(n) }
        }
        return out
    }

    @Synchronized fun forget(tag: String) { last.remove(tag); pending.remove(tag) }

    private fun remember(n: DlNotification, now: Long) { last[n.tag] = Last(now, n.shownContent(), n.state, n.actions, n.kind) }
}
