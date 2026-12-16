package com.motionsalt.core

/** Removes everything that must never leave the phone in a copied report: token, connection code, addresses, paths. */
object Redaction {
    private val code = Regex("MSD1\\.[A-Za-z0-9_-]+")
    private val url = Regex("\\b(?:https?|wss?)://[^\\s'\"<>]+", RegexOption.IGNORE_CASE)
    private val host = Regex("\\b[\\w-]+(?:\\.[\\w-]+)*\\.(?:trycloudflare\\.com|pinggy\\.(?:link|net|online|io)|lhr\\.life|localhost\\.run|workers\\.dev)\\b", RegexOption.IGNORE_CASE)
    private val dirs = Regex("(?<![\\w.\\]])/(?:[^/\\s'\":]+/)+")
    private val longSecret = Regex("\\b[A-Za-z0-9_-]{32,}\\b")

    fun apply(text: String, secrets: Collection<String> = emptyList()): String {
        var t = text
        for (s in secrets) if (s.length >= 4) t = t.replace(s, "***")
        t = code.replace(t, "[code]")
        t = host.replace(url.replace(t, "[url]"), "[url]")
        t = dirs.replace(t, "")
        return longSecret.replace(t, "[secret]")
    }
}
