package com.motionsalt.core

enum class LinkState { Live, Slow, NoSignal }

object LinkThresholds {
    /** Mark Slow when updates are quiet for >= 10s, RTT >= 4.5s, or >= 1 request failed. */
    const val ENTER_SLOW_STALE_MS = 10_000L
    const val ENTER_SLOW_RTT_MS = 4_500L

    /** Recover to Live only once updates are <= 5s old, RTT <= 2.5s, and errors are cleared. */
    const val EXIT_SLOW_STALE_MS = 5_000L
    const val EXIT_SLOW_RTT_MS = 2_500L

    /** Mark NoSignal when quiet >= 25s or >= 3 consecutive failures occur. */
    const val ENTER_NO_SIGNAL_STALE_MS = 25_000L
    const val ENTER_NO_SIGNAL_FAILURES = 3
}

fun tunnelProvider(url: String?): String {
    if (url.isNullOrBlank()) return "Unknown"
    val host = url.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
    return when {
        host.endsWith("trycloudflare.com") -> "Cloudflare"
        host.contains("pinggy") -> "Pinggy"
        host.endsWith("lhr.life") || host.contains("localhost.run") -> "localhost.run"
        host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2" -> "Local"
        host.isBlank() -> "Unknown"
        else -> host
    }
}

fun formatDurationShort(seconds: Long): String {
    val s = seconds.coerceAtLeast(0L)
    val h = s / 3600
    val m = (s % 3600) / 60
    val rem = s % 60
    return when {
        h > 0 -> "${h}h ${m}m"
        m > 0 -> "${m}m ${rem}s"
        else -> "${rem}s"
    }
}

/**
 * Classifies phone <-> Colab tunnel health from existing traffic timestamps, failure streak,
 * and measured poll RTT with hysteresis so brief jitter does not flicker the indicator.
 */
class ConnectionHealthMonitor {
    private var current: LinkState = LinkState.Live

    fun reset() {
        current = LinkState.Live
    }

    fun evaluate(
        lastUpdateMs: Long,
        nowMs: Long,
        rttMs: Long?,
        failures: Int,
        hasConnected: Boolean = true,
    ): LinkState {
        if (!hasConnected || lastUpdateMs <= 0L) {
            current = if (failures >= LinkThresholds.ENTER_NO_SIGNAL_FAILURES) LinkState.NoSignal else LinkState.Slow
            return current
        }
        val staleMs = (nowMs - lastUpdateMs).coerceAtLeast(0L)
        if (failures >= LinkThresholds.ENTER_NO_SIGNAL_FAILURES || staleMs >= LinkThresholds.ENTER_NO_SIGNAL_STALE_MS) {
            current = LinkState.NoSignal
            return current
        }
        val highRtt = rttMs != null && rttMs >= LinkThresholds.ENTER_SLOW_RTT_MS
        val recoverRttOk = rttMs == null || rttMs <= LinkThresholds.EXIT_SLOW_RTT_MS
        current = when (current) {
            LinkState.Live -> {
                if (failures > 0 || staleMs >= LinkThresholds.ENTER_SLOW_STALE_MS || highRtt) LinkState.Slow
                else LinkState.Live
            }
            LinkState.Slow -> {
                if (failures == 0 && staleMs <= LinkThresholds.EXIT_SLOW_STALE_MS && recoverRttOk) LinkState.Live
                else LinkState.Slow
            }
            LinkState.NoSignal -> {
                if (failures == 0 && staleMs <= LinkThresholds.EXIT_SLOW_STALE_MS) {
                    if (highRtt) LinkState.Slow else LinkState.Live
                } else {
                    LinkState.NoSignal
                }
            }
        }
        return current
    }
}
