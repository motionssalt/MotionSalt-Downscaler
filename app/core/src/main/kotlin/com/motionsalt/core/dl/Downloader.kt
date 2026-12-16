package com.motionsalt.core.dl

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Q6 phone-side downloader engine. Design notes live in docs/DOWNLOADER_RESEARCH.md.
 * Pure JDK so the same code is unit-tested on the JVM against a real local HTTP server.
 *
 * Guarantees:
 *  - N parallel HTTP range connections, dynamic splitting of the largest unfinished range when a connection goes idle;
 *  - progress persisted as a list of still-missing byte ranges, so pause / kill / network loss resumes without re-downloading finished bytes;
 *  - If-Range with the ETag, so a changed remote file restarts instead of producing a corrupt mix;
 *  - exponential backoff with jitter, honest WAITING_FOR_NETWORK / RECONNECTING states, link refresh when the tunnel URL changed;
 *  - size and SHA-256 verification before COMPLETE;
 *  - no URL, header or token is ever put into an error message or snapshot.
 */
enum class DlState { QUEUED, CONNECTING, DOWNLOADING, WAITING_FOR_NETWORK, RECONNECTING, PAUSED, VERIFYING, COMPLETE, FAILED, CANCELLED;
    val terminal get() = this == COMPLETE || this == FAILED || this == CANCELLED
}

enum class DlVerify { NOT_RUN, OK_CHECKSUM, OK_SIZE_ONLY, MISMATCH }
enum class DlFail { NETWORK, LINK_EXPIRED, SERVER, FILE_CHANGED, STORAGE, VERIFY, UNKNOWN }

data class DlSnapshot(
    val id: String,
    val name: String,
    val state: DlState,
    val totalBytes: Long?,
    val doneBytes: Long,
    val speedBps: Double,
    val etaS: Double?,
    val connections: Int,
    val resumable: Boolean,
    val verify: DlVerify = DlVerify.NOT_RUN,
    val failReason: DlFail? = null,
    /** Plain-language reason, never a stack trace, never a URL. */
    val message: String? = null,
    val elapsedMs: Long = 0,
) {
    val pct: Int? get() = totalBytes?.takeIf { it > 0 }?.let { ((doneBytes * 100) / it).toInt().coerceIn(0, 100) }
}

/** Where to fetch from. [refresh] is called when the link stops working (changed tunnel URL, expired token). */
interface DlSource {
    fun url(): String
    fun headers(): Map<String, String>
    /** Return true if [url]/[headers] now hold something new worth retrying. */
    fun refresh(): Boolean
}

class StaticSource(private val url: String, private val headers: Map<String, String> = emptyMap()) : DlSource {
    override fun url() = url
    override fun headers() = headers
    override fun refresh() = false
}

/** Random-access destination. Implemented over a File here and over a SAF file descriptor in the app. */
interface DlSink {
    fun preallocate(size: Long)
    fun length(): Long
    fun writeAt(pos: Long, buf: ByteArray, off: Int, len: Int)
    fun force()
    fun truncateToZero()
    fun openRead(): InputStream
    fun close()
}

class FileSink(private val file: File) : DlSink {
    private val raf: RandomAccessFile = RandomAccessFile(file, "rw")
    private val ch = raf.channel
    override fun preallocate(size: Long) { if (raf.length() != size) raf.setLength(size) }
    override fun length() = raf.length()
    override fun writeAt(pos: Long, buf: ByteArray, off: Int, len: Int) {
        val bb = ByteBuffer.wrap(buf, off, len)
        var p = pos
        while (bb.hasRemaining()) p += ch.write(bb, p)
    }
    override fun force() = ch.force(true)
    override fun truncateToZero() = raf.setLength(0)
    override fun openRead(): InputStream = file.inputStream().buffered(1 shl 16)
    override fun close() = runCatching { raf.close() }.let { }
}

data class DlConfig(
    val connections: Int = 4,
    val minSplitBytes: Long = 512L * 1024,
    val bufferBytes: Int = 64 * 1024,
    val connectTimeoutMs: Int = 15_000,
    val readTimeoutMs: Int = 20_000,
    val baseBackoffMs: Long = 500,
    val maxBackoffMs: Long = 30_000,
    /** No byte of progress for this long while retrying: stop and report a retryable network failure. */
    val giveUpAfterStallMs: Long = 10 * 60_000L,
    val persistIntervalMs: Long = 500,
    val tickMs: Long = 250,
    val maxRedirects: Int = 5,
    val speedWindowMs: Long = 5_000,
)

class SegmentedDownloader(
    val id: String,
    val name: String,
    private val source: DlSource,
    private val sink: DlSink,
    private val stateFile: File?,
    private val expectedSha256: String? = null,
    private val expectedSize: Long? = null,
    private val config: DlConfig = DlConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val listener: (DlSnapshot) -> Unit = {},
) {
    private class Seg(@Volatile var cursor: Long, @Volatile var end: Long) {
        val lock = Any()
        val remaining get() = (end - cursor).coerceAtLeast(0)
    }

    private class Stop(val reason: String) : RuntimeException(reason)
    private class Fatal(val kind: DlFail, val msg: String) : RuntimeException(msg)
    private class Retryable(val msg: String, val refreshLink: Boolean = false) : IOException(msg)

    @Volatile private var state = DlState.QUEUED
    @Volatile private var total: Long? = null
    @Volatile private var etag: String? = null
    @Volatile private var rangeOk = false
    @Volatile private var verify = DlVerify.NOT_RUN
    @Volatile private var fail: DlFail? = null
    @Volatile private var message: String? = null
    @Volatile private var pauseReq = false
    @Volatile private var cancelReq = false
    @Volatile private var startedAt = 0L
    @Volatile private var lastProgressAt = 0L
    private val failing = AtomicInteger(0)
    private val reconnecting = AtomicInteger(0)
    private val liveConns = AtomicInteger(0)
    private val streamedUnknown = AtomicLong(0)

    private val queueLock = Any()
    private val queue = ArrayDeque<Seg>()
    private val active = LinkedHashSet<Seg>()
    private val conns = ConcurrentHashMap.newKeySet<HttpURLConnection>()
    private val samples = ArrayDeque<Pair<Long, Long>>()
    private var lastPersist = 0L
    private var controller: Thread? = null
    @Volatile private var finished: CountDownLatch = CountDownLatch(1)

    fun snapshot(): DlSnapshot {
        val t = total
        val done = if (t != null && rangeOk) (t - remainingBytes()).coerceIn(0, t) else streamedUnknown.get().let { if (t != null) minOf(it, t) else it }
        val speed = speed()
        val eta = if (t != null && speed > 1.0 && state == DlState.DOWNLOADING) (t - done) / speed else null
        return DlSnapshot(
            id, name, state, t, done, if (state == DlState.DOWNLOADING) speed else 0.0, eta, liveConns.get(), rangeOk,
            verify, fail, message, if (startedAt > 0) clock() - startedAt else 0,
        )
    }

    fun start() {
        controller?.join(2000)
        synchronized(this) {
            if (controller?.isAlive == true) return
            if (state.terminal) return
            pauseReq = false
            message = null
            finished = CountDownLatch(1)
            controller = Thread({ runController() }, "dl-$id").also { it.isDaemon = true; it.start() }
        }
    }

    fun pause() { pauseReq = true; abortConnections() }

    fun resume() { if (state == DlState.PAUSED || state == DlState.FAILED && fail == DlFail.NETWORK) { setTerminalReset(); start() } }

    fun cancel() {
        cancelReq = true; abortConnections()
        if (controller?.isAlive != true && !state.terminal) { finishCancelled() }
    }

    fun closeSink() { runCatching { sink.close() } }

    fun await(timeoutMs: Long): DlSnapshot {
        finished.await(timeoutMs, TimeUnit.MILLISECONDS)
        return snapshot()
    }

    // ---- controller -------------------------------------------------------------------------------------------------

    private fun setTerminalReset() { if (state == DlState.FAILED) { fail = null }; state = DlState.QUEUED }

    private fun runController() {
        if (startedAt == 0L) startedAt = clock()
        lastProgressAt = clock()
        val ticker = Thread({ tickLoop() }, "dl-tick-$id").also { it.isDaemon = true; it.start() }
        try {
            setState(DlState.CONNECTING)
            probeWithRetry()
            prepareRanges()
            runWorkers()
            stopTicker(ticker)
            if (cancelReq) { finishCancelled(); return }
            if (pauseReq) { persist(true); setState(DlState.PAUSED); return }
            verifyAndFinish()
        } catch (e: Stop) {
            stopTicker(ticker)
            if (cancelReq) finishCancelled() else { persist(true); setState(DlState.PAUSED) }
        } catch (e: Fatal) {
            stopTicker(ticker); failWith(e.kind, e.msg)
        } catch (e: IOException) {
            stopTicker(ticker); failWith(DlFail.STORAGE, "Could not write the file. Check free space and the save folder.")
        } catch (e: Throwable) {
            stopTicker(ticker); failWith(DlFail.UNKNOWN, "The download stopped unexpectedly.")
        } finally {
            stopTicker(ticker)
            emit()
            finished.countDown()
        }
    }

    private fun stopTicker(t: Thread) { t.interrupt(); runCatching { t.join(2000) } }

    private fun tickLoop() {
        try {
            while (true) {
                Thread.sleep(config.tickMs)
                val now = clock()
                synchronized(samples) {
                    samples.addLast(now to bytesDoneForSpeed())
                    while (samples.size > 2 && now - samples.first.first > config.speedWindowMs) samples.removeFirst()
                }
                deriveState()
                if (now - lastPersist >= config.persistIntervalMs) persist(false)
                emit()
            }
        } catch (_: InterruptedException) { }
    }

    private fun bytesDoneForSpeed(): Long { val t = total; return if (t != null && rangeOk) t - remainingBytes() else streamedUnknown.get() }

    private fun speed(): Double = synchronized(samples) {
        if (samples.size < 2) return 0.0
        val a = samples.first; val b = samples.last
        val dt = (b.first - a.first) / 1000.0
        if (dt <= 0) 0.0 else ((b.second - a.second) / dt).coerceAtLeast(0.0)
    }

    private fun deriveState() {
        synchronized(stateLock) {
            val s = state
            if (s != DlState.DOWNLOADING && s != DlState.WAITING_FOR_NETWORK && s != DlState.RECONNECTING) return
            val now = clock()
            state = when {
                failing.get() > 0 && reconnecting.get() > 0 && now - lastProgressAt > 1_000 -> DlState.RECONNECTING
                failing.get() > 0 && now - lastProgressAt > 1_500 -> DlState.WAITING_FOR_NETWORK
                else -> DlState.DOWNLOADING
            }
        }
    }

    private val stateLock = Any()
    private fun setState(s: DlState) { synchronized(stateLock) { state = s }; emit() }
    private fun emit() { runCatching { listener(snapshot()) } }

    private fun failWith(kind: DlFail, msg: String) {
        fail = kind; message = msg
        persist(true)
        if (kind == DlFail.FILE_CHANGED || kind == DlFail.VERIFY) clearState()
        setState(DlState.FAILED)
    }

    private fun finishCancelled() {
        clearState()
        runCatching { sink.truncateToZero() }
        sink.close()
        setState(DlState.CANCELLED); finished.countDown()
    }

    private fun abortConnections() { for (c in conns) runCatching { c.disconnect() } }
    private fun checkStop() { if (cancelReq || pauseReq) throw Stop(if (cancelReq) "cancelled" else "paused") }

    // ---- probing ----------------------------------------------------------------------------------------------------

    private class Probe(val size: Long?, val etag: String?, val ranges: Boolean)

    private fun probeWithRetry() {
        var attempt = 0
        var linkFailures = 0
        while (true) {
            checkStop()
            try {
                val p = probeOnce()
                total = p.size; etag = p.etag; rangeOk = p.ranges && p.size != null
                if (expectedSize != null && p.size != null && p.size != expectedSize)
                    throw Fatal(DlFail.FILE_CHANGED, "The file on the server is a different size than expected.")
                return
            } catch (e: IOException) {
                if (cancelReq || pauseReq) throw Stop("stopped")
                if ((e as? Retryable)?.refreshLink == true) {
                    linkFailures++
                    val renewed = source.refresh()
                    if (!renewed && linkFailures >= 3) throw Fatal(DlFail.LINK_EXPIRED, "The download link is no longer valid. Reconnect to the Colab session and retry.")
                } else { state = DlState.WAITING_FOR_NETWORK }
                attempt++
                backoff(attempt)
                if (clock() - lastProgressAt > config.giveUpAfterStallMs)
                    throw Fatal(DlFail.NETWORK, "No connection to the server. Check your network and retry.")
            }
        }
    }

    private fun probeOnce(): Probe {
        val c = open(0, 0, null)
        try {
            val code = c.responseCode
            when (code) {
                206 -> {
                    val cr = c.getHeaderField("Content-Range") ?: throw Retryable("bad range reply")
                    val size = cr.substringAfter('/').trim().toLongOrNull()
                    return Probe(size, c.getHeaderField("ETag"), size != null)
                }
                200 -> {
                    val len = c.getHeaderFieldLong("Content-Length", -1L).takeIf { it >= 0 }
                    return Probe(len, c.getHeaderField("ETag"), false)
                }
                416 -> {
                    val size = c.getHeaderField("Content-Range")?.substringAfter('/')?.trim()?.toLongOrNull()
                    if (size == 0L) return Probe(0L, c.getHeaderField("ETag"), true)
                    throw statusToError(code)
                }
                else -> throw statusToError(code)
            }
        } finally { runCatching { c.inputStream.close() }; c.disconnect() }
    }

    private fun statusToError(code: Int): Exception = when (code) {
        401, 403, 404, 410 -> Retryable("link rejected", refreshLink = true)
        416 -> Fatal(DlFail.FILE_CHANGED, "The file on the server changed. Starting over is required.")
        408, 425, 429, in 500..599 -> Retryable("server busy")
        else -> Fatal(DlFail.SERVER, "The server refused the download (HTTP $code).")
    }

    // ---- range preparation --------------------------------------------------------------------------------------------

    private fun prepareRanges() {
        val size = total
        synchronized(queueLock) { queue.clear(); active.clear() }
        if (size == null || !rangeOk) {
            // Single-stream mode: no resume is possible, say so honestly via snapshot.resumable=false.
            sink.truncateToZero()
            streamedUnknown.set(0)
            synchronized(queueLock) { queue.add(Seg(0, Long.MAX_VALUE)) }
            return
        }
        val saved = loadState(size)
        if (saved != null && sink.length() == size) {
            synchronized(queueLock) { saved.forEach { if (it.remaining > 0) queue.add(it) } }
            return
        }
        sink.preallocate(size)
        val parts = if (size <= 0) 0 else minOf(config.connections.toLong(), maxOf(1L, size / config.minSplitBytes)).toInt().coerceAtLeast(1)
        if (size == 0L) return
        val step = size / parts
        synchronized(queueLock) {
            for (i in 0 until parts) queue.add(Seg(i * step, if (i == parts - 1) size else (i + 1) * step))
        }
        persist(true)
    }

    // State file format (plain text, one record per line):  "MSDL1 <size> <etag-or-dash>"  then  "<start> <end>" per missing range.
    private fun loadState(size: Long): List<Seg>? {
        val f = stateFile ?: return null
        if (!f.exists()) return null
        return runCatching {
            val lines = f.readLines()
            val head = lines.first().split(' ')
            if (head[0] != "MSDL1" || head[1].toLong() != size) return null
            val savedTag = head.drop(2).joinToString(" ").let { if (it == "-") "" else it }
            if (savedTag.isNotEmpty() && etag != null && savedTag != etag) return null
            lines.drop(1).filter { it.isNotBlank() }.map { l -> l.split(' ').let { Seg(it[0].toLong(), it[1].toLong()) } }
                .filter { it.cursor in 0..it.end && it.end <= size }
        }.getOrNull()
    }

    private val persistLock = Any()

    private fun persist(force: Boolean) = synchronized(persistLock) {
        persistLocked(force)
    }

    private fun persistLocked(force: Boolean) {
        val f = stateFile ?: return
        val size = total ?: return
        if (!rangeOk) return
        val now = clock()
        if (!force && now - lastPersist < config.persistIntervalMs) return
        lastPersist = now
        val sb = StringBuilder("MSDL1 $size ${(etag ?: "").ifEmpty { "-" }}\n")
        synchronized(queueLock) {
            for (s in queue) if (s.remaining > 0) sb.append(s.cursor).append(' ').append(s.end).append('\n')
            for (s in active) if (s.remaining > 0) sb.append(s.cursor).append(' ').append(s.end).append('\n')
        }
        runCatching {
            val tmp = File(f.absoluteFile.parentFile, f.name + ".tmp")
            tmp.writeText(sb.toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        }
    }

    private fun clearState() { stateFile?.let { runCatching { it.delete() } } }

    private fun remainingBytes(): Long = synchronized(queueLock) {
        var r = 0L
        for (s in queue) r += if (s.end == Long.MAX_VALUE) 0 else s.remaining
        for (s in active) r += if (s.end == Long.MAX_VALUE) 0 else s.remaining
        r
    }

    // ---- workers ----------------------------------------------------------------------------------------------------

    private fun runWorkers() {
        val n = if (rangeOk) config.connections.coerceAtLeast(1) else 1
        val fatal = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        pauseAbort = false
        setState(DlState.DOWNLOADING)
        lastProgressAt = clock()
        val threads = (1..n).map { i ->
            Thread({
                try { workerLoop() } catch (t: Throwable) { if (t !is Stop) fatal.compareAndSet(null, t); abortOthers() }
            }, "dl-$id-w$i").also { it.isDaemon = true; it.start() }
        }
        threads.forEach { it.join() }
        fatal.get()?.let { throw it }
    }

    private fun abortOthers() { pauseAbort = true; abortConnections() }
    @Volatile private var pauseAbort = false

    private fun workerLoop() {
        while (true) {
            if (pauseAbort) throw Stop("aborted")
            checkStop()
            val seg = takeOrSplit() ?: return
            try { downloadSegment(seg) } finally {
                // Unfinished work (pause, cancel, another worker's fatal error) goes back on the queue so it is persisted
                // and resumed. Finished segments (remaining == 0) just disappear.
                synchronized(queueLock) { active.remove(seg); if (seg.remaining > 0) queue.addFirst(seg) }
            }
        }
    }

    private fun takeOrSplit(): Seg? {
        synchronized(queueLock) {
            val next = queue.poll()
            if (next != null) { active.add(next); return next }
            if (!rangeOk) return null
            var best: Seg? = null
            for (s in active) if (s.remaining >= 2 * config.minSplitBytes && (best == null || s.remaining > best.remaining)) best = s
            val v = best ?: return null
            synchronized(v.lock) {
                val rem = v.end - v.cursor
                if (rem < 2 * config.minSplitBytes) return null
                val mid = v.cursor + rem / 2
                val tail = Seg(mid, v.end)
                v.end = mid
                active.add(tail)
                return tail
            }
        }
    }

    private fun downloadSegment(seg: Seg) {
        var attempt = 0
        var linkFailures = 0
        while (seg.remaining > 0) {
            checkStop()
            if (!rangeOk && seg.cursor > 0) { sink.truncateToZero(); seg.cursor = 0; streamedUnknown.set(0) }
            try {
                val before = seg.cursor
                streamOnce(seg)
                if (seg.cursor > before) { attempt = 0; linkFailures = 0 }
                if (!rangeOk) { seg.end = seg.cursor; return }
                if (seg.remaining == 0L) return
                throw Retryable("connection closed early")
            } catch (e: Retryable) {
                if (seg.remaining == 0L) return
                failing.incrementAndGet()
                try {
                    if (e.refreshLink) {
                        linkFailures++
                        if (!source.refresh() && linkFailures >= 3)
                            throw Fatal(DlFail.LINK_EXPIRED, "The download link is no longer valid. Reconnect to the Colab session and retry.")
                    }
                    attempt++
                    reconnecting.incrementAndGet()
                    try { backoff(attempt) } finally { reconnecting.decrementAndGet() }
                    if (clock() - lastProgressAt > config.giveUpAfterStallMs)
                        throw Fatal(DlFail.NETWORK, "Network was lost for too long. Resume to continue where it stopped.")
                } finally { failing.decrementAndGet() }
            } catch (e: IOException) {
                if (cancelReq || pauseReq) throw Stop("stopped")
                // Socket reset, timeout, EOF mid-body: all retryable network errors.
                failing.incrementAndGet()
                try {
                    attempt++
                    reconnecting.incrementAndGet()
                    try { backoff(attempt) } finally { reconnecting.decrementAndGet() }
                    if (clock() - lastProgressAt > config.giveUpAfterStallMs)
                        throw Fatal(DlFail.NETWORK, "Network was lost for too long. Resume to continue where it stopped.")
                } finally { failing.decrementAndGet() }
            }
        }
    }

    private fun streamOnce(seg: Seg) {
        val start = seg.cursor
        val endIncl = if (seg.end == Long.MAX_VALUE) -1L else seg.end - 1
        val c = try { open(start, endIncl, if (rangeOk) etag else null) } catch (e: SocketTimeoutException) { throw Retryable("timeout") }
        liveConns.incrementAndGet()
        try {
            val code = try { c.responseCode } catch (e: IOException) { throw if (cancelReq || pauseReq) Stop("stopped") else Retryable("no response") }
            if (rangeOk) {
                if (code == 200) throw Fatal(DlFail.FILE_CHANGED, "The file on the server changed while downloading. Starting over is required.")
                if (code != 206) throw statusToError(code)
                val cr = c.getHeaderField("Content-Range") ?: throw Retryable("bad range reply")
                val got = cr.substringAfter("bytes ").substringBefore('-').trim().toLongOrNull()
                if (got != start) throw Fatal(DlFail.SERVER, "The server returned the wrong part of the file.")
            } else if (code != 200) throw statusToError(code)
            c.inputStream.use { ins -> pump(ins, seg) }
        } finally { liveConns.decrementAndGet(); conns.remove(c); c.disconnect() }
    }

    private fun pump(ins: InputStream, seg: Seg) {
        val buf = ByteArray(config.bufferBytes)
        while (true) {
            checkStop()
            val n = try { ins.read(buf) } catch (e: IOException) { if (cancelReq || pauseReq) throw Stop("stopped") else throw e }
            if (n < 0) return
            if (n == 0) continue
            if (!rangeOk) {
                writeSink(seg.cursor, buf, n); seg.cursor += n
                streamedUnknown.addAndGet(n.toLong()); lastProgressAt = clock(); continue
            }
            val allowed: Int
            synchronized(seg.lock) {
                allowed = minOf(n.toLong(), seg.end - seg.cursor).toInt()
                if (allowed > 0) { writeSink(seg.cursor, buf, allowed); seg.cursor += allowed }
            }
            if (allowed > 0) lastProgressAt = clock()
            if (allowed < n || seg.remaining == 0L) return
        }
    }

    private fun writeSink(pos: Long, buf: ByteArray, len: Int) {
        try { sink.writeAt(pos, buf, 0, len) }
        catch (e: IOException) { throw Fatal(DlFail.STORAGE, "Could not write the file. Check free space and the save folder.") }
    }

    private fun open(from: Long, toInclusive: Long, ifRange: String?): HttpURLConnection {
        var url = source.url()
        var headers = source.headers()
        for (hop in 0..config.maxRedirects) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = config.connectTimeoutMs
            c.readTimeout = config.readTimeoutMs
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.setRequestProperty("Accept-Encoding", "identity")
            c.setRequestProperty("User-Agent", "MotionSalt-Downscaler/1")
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            val range = if (toInclusive >= from) "bytes=$from-$toInclusive" else "bytes=$from-"
            c.setRequestProperty("Range", range)
            if (ifRange != null && ifRange.isNotEmpty()) c.setRequestProperty("If-Range", ifRange)
            conns.add(c)
            if (cancelReq || pauseReq) { conns.remove(c); c.disconnect(); throw Stop("stopped") }
            val code = try { c.responseCode } catch (e: IOException) { conns.remove(c); c.disconnect(); throw e }
            if (code in 301..303 || code == 307 || code == 308) {
                val loc = c.getHeaderField("Location"); conns.remove(c); c.disconnect()
                if (loc == null) throw Fatal(DlFail.SERVER, "The server sent a broken redirect.")
                val next = URL(URL(url), loc)
                if (next.host != URL(url).host) headers = headers.filterKeys { !it.equals("Authorization", true) && !it.equals("Cookie", true) }
                url = next.toString()
                continue
            }
            return c
        }
        throw Fatal(DlFail.SERVER, "Too many redirects.")
    }

    private fun backoff(attempt: Int) {
        val exp = config.baseBackoffMs shl (attempt - 1).coerceIn(0, 10)
        val wait = minOf(config.maxBackoffMs, exp)
        val jitter = (Math.random() * wait * 0.25).toLong()
        var left = wait + jitter
        while (left > 0) {
            checkStop()
            val slice = minOf(left, 50L)
            Thread.sleep(slice); left -= slice
        }
    }

    // ---- verification -----------------------------------------------------------------------------------------------

    private fun verifyAndFinish() {
        setState(DlState.VERIFYING)
        sink.force()
        val size = total
        val len = sink.length()
        if (size != null && len != size) throw Fatal(DlFail.VERIFY, "The saved file has the wrong size ($len of $size bytes).")
        if (size == null) total = streamedUnknown.get()
        val want = expectedSha256?.lowercase()
        if (want.isNullOrEmpty()) {
            verify = DlVerify.OK_SIZE_ONLY
        } else {
            val md = MessageDigest.getInstance("SHA-256")
            sink.openRead().use { ins ->
                val b = ByteArray(1 shl 16)
                while (true) { checkStop(); val n = ins.read(b); if (n < 0) break; md.update(b, 0, n) }
            }
            val got = md.digest().joinToString("") { "%02x".format(it) }
            verify = if (got == want) DlVerify.OK_CHECKSUM else DlVerify.MISMATCH
            if (verify == DlVerify.MISMATCH) throw Fatal(DlFail.VERIFY, "The file failed its integrity check and was discarded. Retry the download.")
        }
        clearState()
        sink.close()
        setState(DlState.COMPLETE)
    }
}
