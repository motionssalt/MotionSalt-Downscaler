package com.motionsalt.core.dl

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Pure helpers for the "Update link" flow. They only rewrite metadata; they never touch the partial
 * file, so completed segments are always kept. Verification (size, ETag, sample ranges) happens in
 * [SegmentedDownloader] via [IntegrityVerifier] when the download resumes.
 */
object LinkUpdate {
    /** Returns the cleaned URL, or null if it is not a usable http(s) link. */
    fun normalizeUserLink(raw: String): String? {
        val trimmed = raw.trim().trim('"', '\'', '<', '>')
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        return if (parsed.scheme == "http" || parsed.scheme == "https") parsed.toString() else null
    }

    /** Use a pasted link for the same partial file. */
    fun applyUserLink(meta: DownloadMetadata, url: String, nowMs: Long): DownloadMetadata = meta.copy(
        sourceUrl = url,
        resolvedUrl = url,
        resolvedUrlFetchedAtMs = nowMs,
        needsUserLinkUpdate = false,
        status = DownloadStatus.Paused,
        errorMessage = null,
        expiryReason = null,
        updatedAtMs = nowMs,
    )

    /** Point the partial file at a freshly produced app asset; the link is resolved on resume. */
    fun applyFreshAsset(meta: DownloadMetadata, assetId: Long, assetName: String, nowMs: Long): DownloadMetadata = meta.copy(
        assetId = assetId,
        assetName = assetName,
        resolvedUrl = null,
        resolvedUrlFetchedAtMs = 0L,
        needsUserLinkUpdate = false,
        status = DownloadStatus.Paused,
        errorMessage = null,
        expiryReason = null,
        updatedAtMs = nowMs,
    )

    /** Used only after the user confirmed a restart following a mismatch. */
    fun resetForConfirmedRestart(meta: DownloadMetadata, nowMs: Long): DownloadMetadata = meta.copy(
        segments = emptyList(),
        bytesDownloaded = 0L,
        etag = null,
        lastModified = null,
        totalBytes = 0L,
        needsUserLinkUpdate = false,
        status = DownloadStatus.Queued,
        errorMessage = null,
        expiryReason = null,
        updatedAtMs = nowMs,
    )
}
