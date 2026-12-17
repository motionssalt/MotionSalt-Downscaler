package com.motionsalt.core.dl

import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

class LinkProber(
    private val apiClient: OkHttpClient,
    private val transferClient: OkHttpClient,
    private val baseUrl: String = "https://api.github.com",
    private val allowLocalhostForTests: Boolean = false,
) {
    fun resolveGitHubAssetUrl(
        pat: String,
        owner: String,
        repo: String,
        assetId: Long,
    ): String {
        val cleanPat = pat.trim()
        require(cleanPat.isNotBlank()) { "GitHub PAT missing" }
        require(assetId > 0L) { "Invalid GitHub asset ID" }
        val url = "${baseUrl.trimEnd('/')}/repos/$owner/$repo/releases/assets/$assetId"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $cleanPat")
            .header("Accept", "application/octet-stream")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "MotionSalt-Downscaler-Android/2.0")
            .get()
            .build()
        apiClient.newCall(req).execute().use { res ->
            if (res.code == 401 || res.code == 403 || res.code == 404 || res.code == 410) {
                throw LinkExpiredException(res.code, "GitHub asset link unavailable (HTTP ${res.code})")
            }
            if (res.code == 200) {
                // Direct body (rare, e.g., test mock); return API url only if no redirect
                return url
            }
            if (res.code != 302 && res.code != 301 && res.code != 307 && res.code != 308) {
                throw HttpStatusException(res.code, "Unexpected GitHub asset status HTTP ${res.code}")
            }
            val loc = res.header("Location") ?: throw IOException("Missing redirect location for asset")
            val parsed = loc.toHttpUrl()
            val host = parsed.host.lowercase()
            val isLocal = allowLocalhostForTests && (host == "127.0.0.1" || host == "localhost")
            if (!isLocal) {
                val allowedHost = host == "githubusercontent.com" ||
                    host.endsWith(".githubusercontent.com") ||
                    host == "github-production-release-asset-2e65be.s3.amazonaws.com"
                if (!parsed.isHttps || parsed.port != 443 || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || !allowedHost) {
                    throw IOException("Unexpected release asset redirect host: $host")
                }
            }
            return loc
        }
    }

    fun probe(url: String): RemoteProbeResult {
        val parsed = url.toHttpUrl()
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            throw IOException("Unsupported URL scheme: ${parsed.scheme}")
        }
        val req = Request.Builder()
            .url(parsed)
            .header("User-Agent", "MotionSalt-Downscaler-Android/2.0")
            .header("Range", "bytes=0-0")
            .get()
            .build()
        transferClient.newCall(req).execute().use { res ->
            val code = res.code
            if (code == 401 || code == 403 || code == 404 || code == 410) {
                throw LinkExpiredException(code, "Download link expired or unavailable (HTTP $code)")
            }
            if (code == 416) {
                // Empty file or range unsatisfiable; fallback to HEAD to inspect Content-Length
                return probeHead(parsed.toString())
            }
            if (code !in 200..299) {
                throw HttpStatusException(code, "HTTP $code while probing link")
            }
            val contentType = res.header("Content-Type")?.lowercase()
            val etag = res.header("ETag")?.trim()?.takeIf { it.isNotEmpty() }
            val lastMod = res.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() }
            val bodyBytes = res.body?.byteStream()?.use { stream ->
                val buf = ByteArray(512)
                var totalRead = 0
                while (totalRead < buf.size) {
                    val n = stream.read(buf, totalRead, buf.size - totalRead)
                    if (n < 0) break
                    totalRead += n
                    if (code == 206 && totalRead >= 1) break
                }
                buf.copyOf(totalRead)
            } ?: ByteArray(0)

            if (isHtmlResponse(contentType, bodyBytes)) {
                throw LinkExpiredException(code, "Server returned an HTML page instead of the file")
            }

            val finalUrl = res.request.url.toString()
            if (code == 206) {
                val cr = res.header("Content-Range")
                val total = parseTotalFromContentRange(cr) ?: -1L
                return RemoteProbeResult(
                    resolvedUrl = finalUrl,
                    totalBytes = total,
                    supportsRanges = total > 0L,
                    etag = etag,
                    lastModified = lastMod,
                    contentType = contentType,
                    statusCode = code,
                )
            }
            // HTTP 200: server ignored Range header
            val cl = res.header("Content-Length")?.toLongOrNull() ?: -1L
            return RemoteProbeResult(
                resolvedUrl = finalUrl,
                totalBytes = cl,
                supportsRanges = false,
                etag = etag,
                lastModified = lastMod,
                contentType = contentType,
                statusCode = code,
            )
        }
    }

    private fun probeHead(url: String): RemoteProbeResult {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "MotionSalt-Downscaler-Android/2.0")
            .head()
            .build()
        transferClient.newCall(req).execute().use { res ->
            if (res.code == 401 || res.code == 403 || res.code == 404 || res.code == 410) {
                throw LinkExpiredException(res.code, "Download link expired (HTTP ${res.code})")
            }
            if (!res.isSuccessful) throw IOException("HEAD failed with HTTP ${res.code}")
            val contentType = res.header("Content-Type")?.lowercase()
            if (contentType != null && (contentType.contains("text/html") || contentType.contains("application/xhtml"))) {
                throw LinkExpiredException(res.code, "Server returned an HTML page instead of the file")
            }
            val cl = res.header("Content-Length")?.toLongOrNull() ?: 0L
            val acceptRanges = res.header("Accept-Ranges")?.lowercase() == "bytes"
            return RemoteProbeResult(
                resolvedUrl = res.request.url.toString(),
                totalBytes = cl,
                supportsRanges = acceptRanges && cl > 0L,
                etag = res.header("ETag")?.trim()?.takeIf { it.isNotEmpty() },
                lastModified = res.header("Last-Modified")?.trim()?.takeIf { it.isNotEmpty() },
                contentType = contentType,
                statusCode = res.code,
            )
        }
    }

    companion object {
        private val contentRangeTotalRegex = Regex("""bytes\s+\d+-\d+/(\d+|\*)""", RegexOption.IGNORE_CASE)

        fun parseTotalFromContentRange(header: String?): Long? {
            if (header.isNullOrBlank()) return null
            val m = contentRangeTotalRegex.find(header.trim()) ?: return null
            return m.groupValues[1].toLongOrNull()
        }

        fun isHtmlResponse(contentType: String?, headBytes: ByteArray): Boolean {
            if (contentType != null && (contentType.contains("text/html") || contentType.contains("application/xhtml"))) {
                return true
            }
            if (headBytes.isEmpty()) return false
            val prefix = String(headBytes, Charsets.UTF_8).trimStart().lowercase()
            return prefix.startsWith("<!doctype html") || prefix.startsWith("<html") || prefix.startsWith("<head")
        }
    }
}
