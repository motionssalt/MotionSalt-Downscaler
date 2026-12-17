package com.motionsalt.core.dl

import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

sealed class DownloadOutcome {
    data class Completed(val metadata: DownloadMetadata) : DownloadOutcome()
    data class Paused(val metadata: DownloadMetadata) : DownloadOutcome()
    data class Cancelled(val metadata: DownloadMetadata) : DownloadOutcome()
    data class LinkExpired(val metadata: DownloadMetadata, val reason: String) : DownloadOutcome()
    data class LinkChanged(val metadata: DownloadMetadata, val reason: String) : DownloadOutcome()
    data class Failed(val metadata: DownloadMetadata, val error: String, val isNetworkError: Boolean) : DownloadOutcome()
}

class DownloadControlHandle {
    val paused = AtomicBoolean(false)
    val cancelled = AtomicBoolean(false)
    val internalAborted = AtomicBoolean(false)
    private val activeCalls = ConcurrentHashMap<Int, Call>()

    fun registerCall(workerId: Int, call: Call) {
        activeCalls[workerId] = call
        if (paused.get() || cancelled.get() || internalAborted.get()) {
            call.cancel()
        }
    }

    fun unregisterCall(workerId: Int, call: Call) {
        activeCalls.remove(workerId, call)
    }

    fun pause() {
        paused.set(true)
        activeCalls.values.forEach { runCatching { it.cancel() } }
    }

    fun cancel() {
        cancelled.set(true)
        activeCalls.values.forEach { runCatching { it.cancel() } }
    }

    fun abortInternal() {
        internalAborted.set(true)
        activeCalls.values.forEach { runCatching { it.cancel() } }
    }
}

class SegmentedDownloader(
    private val transferClient: OkHttpClient,
    private val prober: LinkProber,
    private val store: DownloadMetadataStore,
    private val linkRefresher: (suspend (DownloadMetadata) -> String)? = null,
    private val bufferSize: Int = DownloadMetadata.DEFAULT_BUFFER_SIZE,
    private val minSplitBytes: Long = DownloadMetadata.MIN_SPLIT_SIZE,
    private val progressIntervalMs: Long = 250L,
    private val persistIntervalMs: Long = 1500L,
    private val signedUrlMaxAgeMs: Long = 45L * 60L * 1000L,
) {
    suspend fun download(
        initialMeta: DownloadMetadata,
        control: DownloadControlHandle = DownloadControlHandle(),
        onProgress: ((DownloadProgressSnapshot) -> Unit)? = null,
    ): DownloadOutcome = coroutineScope {
        var meta = initialMeta.copy(
            status = DownloadStatus.Downloading,
            errorMessage = null,
            expiryReason = null,
            needsUserLinkUpdate = false,
            updatedAtMs = System.currentTimeMillis(),
        )
        store.save(meta)

        if (control.cancelled.get()) {
            return@coroutineScope handleCancel(meta)
        }
        if (control.paused.get()) {
            val paused = meta.copy(status = DownloadStatus.Paused, activeConnections = 0, speedBps = 0L)
            store.save(paused)
            return@coroutineScope DownloadOutcome.Paused(paused)
        }

        // 1. Resolve / refresh URL if missing or approaching expiry
        var currentUrl = meta.resolvedUrl ?: meta.sourceUrl.takeIf { meta.sourceKind == DownloadSourceKind.DirectUrl }
        val urlAge = System.currentTimeMillis() - meta.resolvedUrlFetchedAtMs
        if (currentUrl.isNullOrBlank() || (meta.sourceKind == DownloadSourceKind.GitHubReleaseAsset && urlAge > signedUrlMaxAgeMs)) {
            currentUrl = try {
                val refreshed = linkRefresher?.invoke(meta) ?: meta.sourceUrl
                    ?: throw LinkExpiredException(null, "Download URL missing")
                meta = meta.copy(
                    resolvedUrl = refreshed,
                    resolvedUrlFetchedAtMs = System.currentTimeMillis(),
                )
                refreshed
            } catch (e: LinkExpiredException) {
                val expired = meta.copy(
                    status = DownloadStatus.LinkExpired,
                    needsUserLinkUpdate = true,
                    expiryReason = e.message ?: "Link expired",
                    errorMessage = e.message,
                    activeConnections = 0,
                    speedBps = 0L,
                    updatedAtMs = System.currentTimeMillis(),
                )
                store.save(expired)
                return@coroutineScope DownloadOutcome.LinkExpired(expired, expired.expiryReason ?: "Link expired")
            } catch (e: Throwable) {
                val isNet = e is IOException
                val failed = meta.copy(
                    status = if (isNet) DownloadStatus.WaitingForNetwork else DownloadStatus.Failed,
                    errorMessage = e.message ?: "Failed to resolve download URL",
                    activeConnections = 0,
                    speedBps = 0L,
                    updatedAtMs = System.currentTimeMillis(),
                )
                store.save(failed)
                return@coroutineScope DownloadOutcome.Failed(failed, failed.errorMessage!!, isNet)
            }
        }

        // 2. Probe remote link (supportsRanges, totalBytes, ETag, HTML check)
        var probe: RemoteProbeResult
        try {
            probe = try {
                prober.probe(currentUrl!!)
            } catch (e: LinkExpiredException) {
                val refreshed = linkRefresher?.invoke(meta)
                if (!refreshed.isNullOrBlank() && refreshed != currentUrl) {
                    currentUrl = refreshed
                    meta = meta.copy(resolvedUrl = refreshed, resolvedUrlFetchedAtMs = System.currentTimeMillis())
                    prober.probe(refreshed)
                } else {
                    throw e
                }
            }
        } catch (e: LinkExpiredException) {
            val expired = meta.copy(
                status = DownloadStatus.LinkExpired,
                needsUserLinkUpdate = true,
                expiryReason = e.message ?: "Link expired",
                errorMessage = e.message,
                activeConnections = 0,
                speedBps = 0L,
                updatedAtMs = System.currentTimeMillis(),
            )
            store.save(expired)
            return@coroutineScope DownloadOutcome.LinkExpired(expired, expired.expiryReason ?: "Link expired")
        } catch (e: Throwable) {
            val isNet = e is IOException
            val failed = meta.copy(
                status = if (isNet) DownloadStatus.WaitingForNetwork else DownloadStatus.Failed,
                errorMessage = e.message ?: "Probe failed",
                activeConnections = 0,
                speedBps = 0L,
                updatedAtMs = System.currentTimeMillis(),
            )
            store.save(failed)
            return@coroutineScope DownloadOutcome.Failed(failed, failed.errorMessage!!, isNet)
        }

        val partialFile = File(meta.partialFilePath)

        // 3. Verify integrity if resuming an existing partial file
        val hasSavedBytes = partialFile.isFile && meta.segments.any { it.downloadedBytes > 0L }
        if (hasSavedBytes) {
            if (!probe.supportsRanges && meta.totalBytes > 0L) {
                val changed = meta.copy(
                    status = DownloadStatus.LinkExpired,
                    needsUserLinkUpdate = true,
                    expiryReason = "Server no longer supports range resume for this file.",
                    errorMessage = "Server no longer supports range resume.",
                    activeConnections = 0,
                    speedBps = 0L,
                    updatedAtMs = System.currentTimeMillis(),
                )
                store.save(changed)
                return@coroutineScope DownloadOutcome.LinkChanged(changed, changed.expiryReason!!)
            }
            try {
                IntegrityVerifier.verifyLinkMatchesPartialFile(transferClient, probe, partialFile, meta)
            } catch (e: LinkChangedException) {
                val changed = meta.copy(
                    status = DownloadStatus.LinkExpired,
                    needsUserLinkUpdate = true,
                    expiryReason = e.message ?: "File changed at updated link",
                    errorMessage = e.message,
                    activeConnections = 0,
                    speedBps = 0L,
                    updatedAtMs = System.currentTimeMillis(),
                )
                store.save(changed)
                return@coroutineScope DownloadOutcome.LinkChanged(changed, changed.expiryReason!!)
            } catch (e: LinkExpiredException) {
                val expired = meta.copy(
                    status = DownloadStatus.LinkExpired,
                    needsUserLinkUpdate = true,
                    expiryReason = e.message ?: "Link expired during verification",
                    errorMessage = e.message,
                    activeConnections = 0,
                    speedBps = 0L,
                    updatedAtMs = System.currentTimeMillis(),
                )
                store.save(expired)
                return@coroutineScope DownloadOutcome.LinkExpired(expired, expired.expiryReason!!)
            }
        }

        val totalBytes = if (probe.totalBytes > 0L) probe.totalBytes else meta.totalBytes
        val supportsRanges = probe.supportsRanges && totalBytes > 0L
        val effectiveConns = if (supportsRanges) meta.connections.coerceIn(1, DownloadMetadata.MAX_CONNECTIONS) else 1

        val reusableSegments = if (
            hasSavedBytes &&
            meta.segments.isNotEmpty() &&
            (totalBytes <= 0L || meta.totalBytes == totalBytes)
        ) {
            meta.segments
        } else {
            emptyList()
        }

        meta = meta.copy(
            resolvedUrl = probe.resolvedUrl,
            resolvedUrlFetchedAtMs = System.currentTimeMillis(),
            totalBytes = totalBytes,
            supportsRanges = supportsRanges,
            etag = probe.etag ?: meta.etag,
            lastModified = probe.lastModified ?: meta.lastModified,
        )

        // Handle unknown-size (chunked, totalBytes <= 0, no ranges) fallback via single sequential stream
        if (totalBytes <= 0L) {
            return@coroutineScope downloadUnknownLength(meta, probe.resolvedUrl, partialFile, control, onProgress)
        }

        // 4. Preallocate single output file (zero merge step)
        SegmentAllocator.preallocateFile(partialFile, totalBytes)
        val allocator = SegmentAllocator(
            totalBytes = totalBytes,
            supportsRanges = supportsRanges,
            initialSegments = reusableSegments,
            minSplitBytes = minSplitBytes,
        )
        if (reusableSegments.isEmpty()) {
            allocator.preSplitForWorkers(effectiveConns)
        }
        meta = meta.copy(
            segments = allocator.snapshotSegments(),
            bytesDownloaded = allocator.downloadedBytes,
        )
        store.save(meta)

        val refreshMutex = Mutex()
        val urlRef = AtomicReference(probe.resolvedUrl)
        val etagRef = AtomicReference(meta.etag)
        val linkExpiredRef = AtomicReference<LinkExpiredException?>(null)
        val linkChangedRef = AtomicReference<LinkChangedException?>(null)
        val fatalErrorRef = AtomicReference<Throwable?>(null)

        FileChannel.open(partialFile.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
            val progressJob = launchProgressTicker(
                scope = this,
                allocator = allocator,
                totalBytes = totalBytes,
                metaProvider = { meta },
                metaUpdater = { updated -> meta = updated },
                onProgress = onProgress,
            )

            try {
                coroutineScope {
                    for (workerId in 0 until effectiveConns) {
                        launch(Dispatchers.IO) {
                            runWorker(
                                workerId = workerId,
                                maxConnections = effectiveConns,
                                allocator = allocator,
                                channel = channel,
                                control = control,
                                partialFile = partialFile,
                                metaSnapshot = { meta },
                                urlRef = urlRef,
                                etagRef = etagRef,
                                refreshMutex = refreshMutex,
                                linkExpiredRef = linkExpiredRef,
                                linkChangedRef = linkChangedRef,
                                fatalErrorRef = fatalErrorRef,
                            )
                        }
                    }
                }
            } finally {
                progressJob.cancel()
                runCatching { channel.force(false) }
            }
        }

        // 5. Determine outcome & persist atomically
        val currentSegs = allocator.snapshotSegments()
        val downloaded = allocator.downloadedBytes
        val now = System.currentTimeMillis()

        if (control.cancelled.get()) {
            return@coroutineScope handleCancel(meta, partialFile)
        }
        if (control.paused.get()) {
            val paused = meta.copy(
                resolvedUrl = urlRef.get(),
                segments = currentSegs,
                bytesDownloaded = downloaded,
                status = DownloadStatus.Paused,
                activeConnections = 0,
                speedBps = 0L,
                etaSeconds = null,
                updatedAtMs = now,
            )
            store.save(paused)
            onProgress?.invoke(
                DownloadProgressSnapshot(
                    id = paused.id,
                    downloadedBytes = downloaded,
                    totalBytes = totalBytes,
                    speedBps = 0L,
                    etaSeconds = null,
                    activeConnections = 0,
                    segments = currentSegs,
                    status = DownloadStatus.Paused,
                ),
            )
            return@coroutineScope DownloadOutcome.Paused(paused)
        }

        linkChangedRef.get()?.let { err ->
            val changed = meta.copy(
                resolvedUrl = urlRef.get(),
                segments = currentSegs,
                bytesDownloaded = downloaded,
                status = DownloadStatus.LinkExpired,
                needsUserLinkUpdate = true,
                expiryReason = err.message ?: "Remote file changed",
                errorMessage = err.message,
                activeConnections = 0,
                speedBps = 0L,
                updatedAtMs = now,
            )
            store.save(changed)
            return@coroutineScope DownloadOutcome.LinkChanged(changed, changed.expiryReason!!)
        }

        linkExpiredRef.get()?.let { err ->
            val expired = meta.copy(
                resolvedUrl = urlRef.get(),
                segments = currentSegs,
                bytesDownloaded = downloaded,
                status = DownloadStatus.LinkExpired,
                needsUserLinkUpdate = true,
                expiryReason = err.message ?: "Link expired",
                errorMessage = err.message,
                activeConnections = 0,
                speedBps = 0L,
                updatedAtMs = now,
            )
            store.save(expired)
            return@coroutineScope DownloadOutcome.LinkExpired(expired, expired.expiryReason!!)
        }

        fatalErrorRef.get()?.let { err ->
            val isNet = err is IOException
            val failed = meta.copy(
                resolvedUrl = urlRef.get(),
                segments = currentSegs,
                bytesDownloaded = downloaded,
                status = if (isNet) DownloadStatus.WaitingForNetwork else DownloadStatus.Failed,
                errorMessage = err.message ?: err.javaClass.simpleName,
                activeConnections = 0,
                speedBps = 0L,
                updatedAtMs = now,
            )
            store.save(failed)
            return@coroutineScope DownloadOutcome.Failed(failed, failed.errorMessage!!, isNet)
        }

        if (!allocator.isAllComplete()) {
            val failed = meta.copy(
                resolvedUrl = urlRef.get(),
                segments = currentSegs,
                bytesDownloaded = downloaded,
                status = DownloadStatus.Failed,
                errorMessage = "Download ended incomplete ($downloaded / $totalBytes bytes)",
                activeConnections = 0,
                speedBps = 0L,
                updatedAtMs = now,
            )
            store.save(failed)
            return@coroutineScope DownloadOutcome.Failed(failed, failed.errorMessage!!, isNetworkError = false)
        }

        // Verify exact SHA-256 digest when provided
        val expectedHash = meta.expectedSha256?.removePrefix("sha256:")?.takeIf { it.length == 64 }
        if (expectedHash != null) {
            val actualHash = IntegrityVerifier.sha256Hex(partialFile, bufferSize)
            if (!actualHash.equals(expectedHash, ignoreCase = true)) {
                val failed = meta.copy(
                    segments = currentSegs,
                    bytesDownloaded = downloaded,
                    status = DownloadStatus.Failed,
                    errorMessage = "SHA-256 checksum mismatch",
                    activeConnections = 0,
                    speedBps = 0L,
                    updatedAtMs = now,
                )
                store.save(failed)
                return@coroutineScope DownloadOutcome.Failed(failed, "SHA-256 checksum mismatch", isNetworkError = false)
            }
        }

        val done = meta.copy(
            resolvedUrl = urlRef.get(),
            segments = currentSegs,
            bytesDownloaded = totalBytes,
            status = DownloadStatus.Done,
            activeConnections = 0,
            speedBps = 0L,
            etaSeconds = 0L,
            updatedAtMs = now,
        )
        store.save(done)
        onProgress?.invoke(
            DownloadProgressSnapshot(
                id = done.id,
                downloadedBytes = totalBytes,
                totalBytes = totalBytes,
                speedBps = 0L,
                etaSeconds = 0L,
                activeConnections = 0,
                segments = currentSegs,
                status = DownloadStatus.Done,
            ),
        )
        DownloadOutcome.Completed(done)
    }

    private suspend fun runWorker(
        workerId: Int,
        maxConnections: Int,
        allocator: SegmentAllocator,
        channel: FileChannel,
        control: DownloadControlHandle,
        partialFile: File,
        metaSnapshot: () -> DownloadMetadata,
        urlRef: AtomicReference<String>,
        etagRef: AtomicReference<String?>,
        refreshMutex: Mutex,
        linkExpiredRef: AtomicReference<LinkExpiredException?>,
        linkChangedRef: AtomicReference<LinkChangedException?>,
        fatalErrorRef: AtomicReference<Throwable?>,
    ) {
        val readBuf = ByteArray(128 * 1024)
        while (!control.paused.get() && !control.cancelled.get() && !control.internalAborted.get() &&
            linkExpiredRef.get() == null && linkChangedRef.get() == null && fatalErrorRef.get() == null
        ) {
            val seg = allocator.claimWorkOrSplit(workerId, maxConnections) ?: break
            var attempt = 0
            var refreshedForThisSeg = false
            var segDoneOrAborted = false

            while (!segDoneOrAborted && !control.paused.get() && !control.cancelled.get() && !control.internalAborted.get() &&
                linkExpiredRef.get() == null && linkChangedRef.get() == null && fatalErrorRef.get() == null
            ) {
                val liveSeg = allocator.currentSegment(seg.index) ?: break
                if (liveSeg.isComplete) {
                    allocator.releaseWorker(seg.index, workerId)
                    segDoneOrAborted = true
                    break
                }
                val startOffset = liveSeg.currentOffset
                val endInclusive = liveSeg.endByteExclusive - 1L
                if (startOffset > endInclusive) {
                    allocator.releaseWorker(seg.index, workerId)
                    segDoneOrAborted = true
                    break
                }

                val reqBuilder = Request.Builder()
                    .url(urlRef.get())
                    .header("User-Agent", "MotionSalt-Downscaler-Android/2.0")
                    .get()
                if (allocator.supportsRanges) {
                    reqBuilder.header("Range", "bytes=$startOffset-$endInclusive")
                    val strongEtag = etagRef.get()?.takeIf { !it.startsWith("W/") }
                    if (strongEtag != null) {
                        reqBuilder.header("If-Match", strongEtag)
                    }
                }

                val call = transferClient.newCall(reqBuilder.build())
                control.registerCall(workerId, call)
                try {
                    call.execute().use { res ->
                        val code = res.code
                        if (code == 412) {
                            throw LinkChangedException("Remote file ETag mismatch (HTTP 412)")
                        }
                        if (code == 401 || code == 403 || code == 404 || code == 410) {
                            throw LinkExpiredException(code, "Download link expired (HTTP $code)")
                        }
                        if (code == 429 || code == 503) {
                            throw TransientHttpException(code, "Server busy (HTTP $code)")
                        }
                        if (code !in 200..299) {
                            throw HttpStatusException(code, "Unexpected HTTP $code for segment ${seg.index}")
                        }
                        if (allocator.supportsRanges && code == 200 && startOffset > 0L) {
                            throw LinkChangedException("Server ignored Range header (returned 200 instead of 206)")
                        }
                        val ct = res.header("Content-Type")?.lowercase()
                        if (ct != null && (ct.contains("text/html") || ct.contains("application/xhtml"))) {
                            throw LinkExpiredException(code, "Server returned an HTML page instead of the file")
                        }
                        val body = res.body ?: throw IOException("Empty response body")
                        var firstChunkChecked = false
                        BufferedInputStream(body.byteStream(), bufferSize).use { input ->
                            while (!control.paused.get() && !control.cancelled.get() && !control.internalAborted.get()) {
                                val n = input.read(readBuf)
                                if (n < 0) break
                                if (n == 0) continue
                                if (!firstChunkChecked) {
                                    firstChunkChecked = true
                                    if (startOffset == 0L && LinkProber.isHtmlResponse(ct, readBuf.copyOf(minOf(n, 512)))) {
                                        throw LinkExpiredException(code, "Server returned an HTML page instead of the file")
                                    }
                                }
                                val (writeOffset, allowed) = allocator.reserveWrite(seg.index, n)
                                if (allowed > 0) {
                                    val bb = ByteBuffer.wrap(readBuf, 0, allowed)
                                    var written = 0
                                    while (bb.hasRemaining()) {
                                        written += channel.write(bb, writeOffset + written)
                                    }
                                }
                                if (allowed < n) {
                                    // Segment was dynamically split by a peer worker and reached its new end.
                                    break
                                }
                            }
                        }
                    }
                    allocator.releaseWorker(seg.index, workerId)
                    segDoneOrAborted = true
                } catch (e: LinkChangedException) {
                    allocator.releaseWorker(seg.index, workerId, failed = true)
                    linkChangedRef.compareAndSet(null, e)
                    control.abortInternal() // Stop sibling sockets promptly without setting user pause
                    segDoneOrAborted = true
                } catch (e: LinkExpiredException) {
                    var linkChangedErr: LinkChangedException? = null
                    val refreshed = if (!refreshedForThisSeg && linkRefresher != null && !control.paused.get() && !control.cancelled.get() && !control.internalAborted.get()) {
                        refreshedForThisSeg = true
                        try {
                            tryRefreshOnce(
                                refreshMutex = refreshMutex,
                                failedUrl = urlRef.get(),
                                urlRef = urlRef,
                                etagRef = etagRef,
                                metaSnapshot = metaSnapshot,
                                partialFile = partialFile,
                                currentSegs = allocator.snapshotSegments(),
                            )
                        } catch (lc: LinkChangedException) {
                            linkChangedErr = lc
                            false
                        }
                    } else false
                    if (refreshed) continue
                    allocator.releaseWorker(seg.index, workerId, failed = true)
                    if (linkChangedErr != null) {
                        linkChangedRef.compareAndSet(null, linkChangedErr)
                    } else {
                        linkExpiredRef.compareAndSet(null, e)
                    }
                    control.abortInternal()
                    segDoneOrAborted = true
                } catch (e: CancellationException) {
                    allocator.releaseWorker(seg.index, workerId)
                    throw e
                } catch (e: Throwable) {
                    if (control.paused.get() || control.cancelled.get() || control.internalAborted.get()) {
                        allocator.releaseWorker(seg.index, workerId)
                        segDoneOrAborted = true
                        break
                    }
                    attempt++
                    if (attempt > 4) {
                        allocator.releaseWorker(seg.index, workerId, failed = true)
                        fatalErrorRef.compareAndSet(null, e)
                        segDoneOrAborted = true
                    } else {
                        delay(500L * (1L shl (attempt - 1)).coerceAtMost(8L))
                    }
                } finally {
                    control.unregisterCall(workerId, call)
                }
            }
        }
    }

    private suspend fun tryRefreshOnce(
        refreshMutex: Mutex,
        failedUrl: String,
        urlRef: AtomicReference<String>,
        etagRef: AtomicReference<String?>,
        metaSnapshot: () -> DownloadMetadata,
        partialFile: File,
        currentSegs: List<SegmentState>,
    ): Boolean {
        return refreshMutex.withLock {
            // Another worker may already have refreshed the URL while we waited on the mutex.
            if (urlRef.get() != failedUrl) return@withLock true
            val meta = metaSnapshot().copy(segments = currentSegs)
            val newUrl = runCatching { linkRefresher?.invoke(meta) }.getOrNull() ?: return@withLock false
            val newProbe = runCatching { prober.probe(newUrl) }.getOrNull() ?: return@withLock false
            runCatching {
                IntegrityVerifier.verifyLinkMatchesPartialFile(transferClient, newProbe, partialFile, meta)
            }.onFailure {
                if (it is LinkChangedException) throw it
                return@withLock false
            }
            urlRef.set(newProbe.resolvedUrl)
            if (newProbe.etag != null) etagRef.set(newProbe.etag)
            true
        }
    }

    private suspend fun downloadUnknownLength(
        initialMeta: DownloadMetadata,
        url: String,
        partialFile: File,
        control: DownloadControlHandle,
        onProgress: ((DownloadProgressSnapshot) -> Unit)?,
    ): DownloadOutcome {
        var meta = initialMeta
        partialFile.parentFile?.mkdirs()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "MotionSalt-Downscaler-Android/2.0")
            .get()
            .build()
        val call = transferClient.newCall(req)
        control.registerCall(0, call)
        try {
            call.execute().use { res ->
                if (res.code == 401 || res.code == 403 || res.code == 404 || res.code == 410) {
                    throw LinkExpiredException(res.code, "Link expired (HTTP ${res.code})")
                }
                if (!res.isSuccessful) throw IOException("HTTP ${res.code}")
                val body = res.body ?: throw IOException("Empty response body")
                var count = 0L
                val startedNs = System.nanoTime()
                var lastEmitNs = 0L
                val buf = ByteArray(bufferSize)
                partialFile.outputStream().use { out ->
                    BufferedInputStream(body.byteStream(), bufferSize).use { input ->
                        while (!control.paused.get() && !control.cancelled.get()) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            count += n
                            val nowNs = System.nanoTime()
                            if (nowNs - lastEmitNs >= progressIntervalMs * 1_000_000L) {
                                val elapsedSec = ((nowNs - startedNs).coerceAtLeast(1_000_000L)) / 1e9
                                val bps = (count / elapsedSec).toLong()
                                onProgress?.invoke(
                                    DownloadProgressSnapshot(
                                        id = meta.id,
                                        downloadedBytes = count,
                                        totalBytes = 0L,
                                        speedBps = bps,
                                        etaSeconds = null,
                                        activeConnections = 1,
                                        segments = emptyList(),
                                        status = DownloadStatus.Downloading,
                                    ),
                                )
                                lastEmitNs = nowNs
                            }
                        }
                    }
                }
                if (control.cancelled.get()) return handleCancel(meta, partialFile)
                if (control.paused.get()) {
                    val failed = meta.copy(
                        status = DownloadStatus.Paused,
                        bytesDownloaded = count,
                        errorMessage = "Server does not support resume; tap Retry to restart.",
                        updatedAtMs = System.currentTimeMillis(),
                    )
                    store.save(failed)
                    return DownloadOutcome.Paused(failed)
                }
                val done = meta.copy(
                    totalBytes = count,
                    bytesDownloaded = count,
                    status = DownloadStatus.Done,
                    activeConnections = 0,
                    speedBps = 0L,
                    etaSeconds = 0L,
                    updatedAtMs = System.currentTimeMillis(),
                )
                store.save(done)
                return DownloadOutcome.Completed(done)
            }
        } catch (e: LinkExpiredException) {
            val expired = meta.copy(
                status = DownloadStatus.LinkExpired,
                needsUserLinkUpdate = true,
                expiryReason = e.message,
                errorMessage = e.message,
                updatedAtMs = System.currentTimeMillis(),
            )
            store.save(expired)
            return DownloadOutcome.LinkExpired(expired, e.message ?: "Link expired")
        } catch (e: Throwable) {
            if (control.cancelled.get()) return handleCancel(meta, partialFile)
            val isNet = e is IOException
            val failed = meta.copy(
                status = if (isNet) DownloadStatus.WaitingForNetwork else DownloadStatus.Failed,
                errorMessage = e.message ?: e.javaClass.simpleName,
                updatedAtMs = System.currentTimeMillis(),
            )
            store.save(failed)
            return DownloadOutcome.Failed(failed, failed.errorMessage!!, isNet)
        } finally {
            control.unregisterCall(0, call)
        }
    }

    private fun launchProgressTicker(
        scope: CoroutineScope,
        allocator: SegmentAllocator,
        totalBytes: Long,
        metaProvider: () -> DownloadMetadata,
        metaUpdater: (DownloadMetadata) -> Unit,
        onProgress: ((DownloadProgressSnapshot) -> Unit)?,
    ): Job = scope.launch(Dispatchers.Default) {
        val window = ArrayDeque<Pair<Long, Long>>() // (timeNs, totalBytes)
        var lastPersistMs = System.currentTimeMillis()
        while (isActive) {
            delay(progressIntervalMs)
            val nowNs = System.nanoTime()
            val nowMs = System.currentTimeMillis()
            val bytes = allocator.downloadedBytes
            window.addLast(nowNs to bytes)
            while (window.size > 1 && nowNs - window.first().first > 2_000_000_000L) {
                window.removeFirst()
            }
            val speedBps = if (window.size >= 2) {
                val (t0, b0) = window.first()
                val dt = (nowNs - t0).coerceAtLeast(1_000_000L) / 1e9
                ((bytes - b0).coerceAtLeast(0L) / dt).toLong()
            } else 0L
            val remaining = (totalBytes - bytes).coerceAtLeast(0L)
            val eta = if (speedBps > 0L && totalBytes > 0L) remaining / speedBps else null
            val activeConns = allocator.activeWorkerCount()
            val segs = allocator.snapshotSegments()

            onProgress?.invoke(
                DownloadProgressSnapshot(
                    id = metaProvider().id,
                    downloadedBytes = bytes,
                    totalBytes = totalBytes,
                    speedBps = speedBps,
                    etaSeconds = eta,
                    activeConnections = activeConns,
                    segments = segs,
                    status = DownloadStatus.Downloading,
                ),
            )

            if (nowMs - lastPersistMs >= persistIntervalMs) {
                val updated = metaProvider().copy(
                    segments = segs,
                    bytesDownloaded = bytes,
                    speedBps = speedBps,
                    etaSeconds = eta,
                    activeConnections = activeConns,
                    updatedAtMs = nowMs,
                )
                metaUpdater(updated)
                store.save(updated)
                lastPersistMs = nowMs
            }
        }
    }

    private fun handleCancel(meta: DownloadMetadata, partialFile: File? = null): DownloadOutcome.Cancelled {
        partialFile?.delete()
        File(meta.partialFilePath).delete()
        store.delete(meta.id)
        val cancelled = meta.copy(
            status = DownloadStatus.Cancelled,
            activeConnections = 0,
            speedBps = 0L,
            updatedAtMs = System.currentTimeMillis(),
        )
        return DownloadOutcome.Cancelled(cancelled)
    }

    private class TransientHttpException(val code: Int, message: String) : IOException(message)
}
