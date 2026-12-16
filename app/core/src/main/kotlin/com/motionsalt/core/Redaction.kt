package com.motionsalt.core

/** Removes everything that must never leave the phone or enter logs: tokens, connection codes, addresses, paths. */
object Redaction {
    private val code = Regex("MSD1\\.[A-Za-z0-9_-]+")
    private val patToken = Regex("\\b(?:github_pat_[A-Za-z0-9_]{20,}|gh[pousr]_[A-Za-z0-9_]{20,})\\b")
    private val authHeader = Regex("(?i)(Authorization\\s*[:=]\\s*(?:Bearer|token|basic)\\s+)[^\\s,;]+")
    private val xAccessToken = Regex("x-access-token:[^@\\s]+@")
    private val url = Regex("\\b(?:https?|wss?)://[^\\s'\"<>]+", RegexOption.IGNORE_CASE)
    private val host = Regex("\\b[\\w-]+(?:\\.[\\w-]+)*\\.(?:trycloudflare\\.com|pinggy\\.(?:link|net|online|io)|lhr\\.life|localhost\\.run|workers\\.dev)\\b", RegexOption.IGNORE_CASE)
    private val dirs = Regex("(?<![\\w.\\]])/(?:[^/\\s'\":]+/)+")
    private val longSecret = Regex("\\b[A-Za-z0-9_-]{32,}\\b")

    /** Scrubs credentials & explicit secrets without removing diagnostic paths or ordinary error text. */
    fun redactSecrets(text: String, secrets: Collection<String> = emptyList()): String {
        var t = text
        for (s in secrets) {
            if (s.length >= 4) t = t.replace(s, "***")
        }
        t = patToken.replace(t, "[redacted-token]")
        t = authHeader.replace(t, "$1***")
        t = xAccessToken.replace(t, "x-access-token:***@")
        return t
    }

    fun apply(text: String, secrets: Collection<String> = emptyList()): String {
        var t = redactSecrets(text, secrets)
        t = code.replace(t, "[code]")
        t = host.replace(url.replace(t, "[url]"), "[url]")
        t = dirs.replace(t, "")
        return longSecret.replace(t, "[secret]")
    }
}
