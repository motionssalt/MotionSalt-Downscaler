package com.motionsalt.core.dl

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe segment work scheduler with dynamic in-half splitting and preallocated random-access writes.
 * Workers write directly into offsets of a single preallocated partial file, eliminating any merge step.
 */
class SegmentAllocator(
    val totalBytes: Long,
    val supportsRanges: Boolean,
    initialSegments: List<SegmentState> = emptyList(),
    private val minSplitBytes: Long = DownloadMetadata.MIN_SPLIT_SIZE,
) {
    private val lock = Any()
    private val segments = mutableListOf<SegmentState>()
    private val totalDownloadedCounter = AtomicLong(0L)
    private var nextSegmentIndex = 0

    init {
        if (initialSegments.isNotEmpty()) {
            initialSegments.forEach { seg ->
                val cleanStatus = if (seg.isComplete) SegmentStatus.Done else SegmentStatus.Pending
                segments.add(seg.copy(activeWorkerId = null, status = cleanStatus))
            }
            nextSegmentIndex = (segments.maxOfOrNull { it.index } ?: -1) + 1
            totalDownloadedCounter.set(segments.sumOf { it.downloadedBytes })
        } else if (totalBytes > 0L) {
            segments.add(
                SegmentState(
                    index = 0,
                    startByte = 0L,
                    endByteExclusive = totalBytes,
                    downloadedBytes = 0L,
                    status = SegmentStatus.Pending,
                ),
            )
            nextSegmentIndex = 1
        }
    }

    val downloadedBytes: Long get() = totalDownloadedCounter.get()

    fun snapshotSegments(): List<SegmentState> = synchronized(lock) {
        segments.map { it.copy() }
    }

    fun activeWorkerCount(): Int = synchronized(lock) {
        segments.count { it.activeWorkerId != null && !it.isComplete }
    }

    fun isAllComplete(): Boolean = synchronized(lock) {
        totalBytes >= 0L && segments.all { it.isComplete }
    }

    /**
     * Pre-split initial range(s) up to [targetCount] segments before launching workers so initial
     * requests issue disjoint Ranges without needing to abort an oversized initial stream.
     */
    fun preSplitForWorkers(targetCount: Int) {
        if (!supportsRanges || totalBytes <= 0L || targetCount <= 1) return
        synchronized(lock) {
            while (segments.count { !it.isComplete } < targetCount) {
                val largestIdx = findLargestSplittableIndexLocked() ?: break
                splitSegmentAtIndexLocked(largestIdx)
            }
        }
    }

    /**
     * Claims an unassigned incomplete segment, or if none is idle, dynamically takes the upper half
     * of the largest remaining segment so a newly freed connection continues contributing throughput.
     */
    fun claimWorkOrSplit(workerId: Int, maxConnections: Int): SegmentState? = synchronized(lock) {
        // 1. Prefer an existing pending/unassigned incomplete segment (e.g., on resume or pre-split).
        val pendingIdx = segments.indexOfFirst { it.activeWorkerId == null && !it.isComplete }
        if (pendingIdx >= 0) {
            val claimed = segments[pendingIdx].copy(activeWorkerId = workerId, status = SegmentStatus.Active)
            segments[pendingIdx] = claimed
            return@synchronized claimed
        }
        if (!supportsRanges) return@synchronized null
        val activeCount = segments.count { it.activeWorkerId != null && !it.isComplete }
        if (activeCount >= maxConnections) return@synchronized null

        // 2. Dynamic half-split of the largest remaining segment.
        val victimIdx = findLargestSplittableIndexLocked() ?: return@synchronized null
        val newSeg = splitSegmentAtIndexLocked(victimIdx) ?: return@synchronized null
        val newIdx = segments.indexOfFirst { it.index == newSeg.index }
        val assigned = newSeg.copy(activeWorkerId = workerId, status = SegmentStatus.Active)
        segments[newIdx] = assigned
        assigned
    }

    /**
     * Atomically reserves up to [requested] bytes to write at the segment's current offset.
     * Returns Pair(writeOffset, allowedBytesToWrite). If allowedBytesToWrite == 0, the segment was
     * either finished or shrunk by a dynamic split and the caller should stop reading this range.
     */
    fun reserveWrite(segmentIndex: Int, requested: Int): Pair<Long, Int> = synchronized(lock) {
        val idx = segments.indexOfFirst { it.index == segmentIndex }
        if (idx < 0 || requested <= 0) return@synchronized 0L to 0
        val seg = segments[idx]
        val writeOffset = seg.currentOffset
        val rem = seg.endByteExclusive - writeOffset
        if (rem <= 0L) {
            segments[idx] = seg.copy(status = SegmentStatus.Done, activeWorkerId = null)
            return@synchronized writeOffset to 0
        }
        val allowed = minOf(requested.toLong(), rem).toInt()
        val newDownloaded = seg.downloadedBytes + allowed
        val done = newDownloaded >= seg.length
        segments[idx] = seg.copy(
            downloadedBytes = newDownloaded,
            status = if (done) SegmentStatus.Done else SegmentStatus.Active,
            activeWorkerId = if (done) null else seg.activeWorkerId,
        )
        totalDownloadedCounter.addAndGet(allowed.toLong())
        writeOffset to allowed
    }

    fun releaseWorker(segmentIndex: Int, workerId: Int, failed: Boolean = false) = synchronized(lock) {
        val idx = segments.indexOfFirst { it.index == segmentIndex }
        if (idx < 0) return@synchronized
        val seg = segments[idx]
        if (seg.activeWorkerId == workerId) {
            val nextStatus = when {
                seg.isComplete -> SegmentStatus.Done
                failed -> SegmentStatus.Failed
                else -> SegmentStatus.Pending
            }
            segments[idx] = seg.copy(activeWorkerId = null, status = nextStatus)
        }
    }

    fun currentSegment(segmentIndex: Int): SegmentState? = synchronized(lock) {
        segments.firstOrNull { it.index == segmentIndex }?.copy()
    }

    private fun findLargestSplittableIndexLocked(): Int? {
        var bestIdx = -1
        var bestRem = 0L
        for (i in segments.indices) {
            val s = segments[i]
            val rem = s.remainingBytes
            if (rem >= 2L * minSplitBytes && rem > bestRem) {
                bestRem = rem
                bestIdx = i
            }
        }
        return bestIdx.takeIf { it >= 0 }
    }

    private fun splitSegmentAtIndexLocked(victimIdx: Int): SegmentState? {
        val victim = segments[victimIdx]
        val cur = victim.currentOffset
        val rem = victim.endByteExclusive - cur
        if (rem < 2L * minSplitBytes) return null
        val rawMid = cur + rem / 2L
        val alignedMid = ((rawMid + 4095L) / 4096L) * 4096L
        val mid = alignedMid.coerceIn(cur + minSplitBytes, victim.endByteExclusive - minSplitBytes)
        if (mid <= cur || mid >= victim.endByteExclusive) return null

        val oldEnd = victim.endByteExclusive
        segments[victimIdx] = victim.copy(endByteExclusive = mid)
        val newSeg = SegmentState(
            index = nextSegmentIndex++,
            startByte = mid,
            endByteExclusive = oldEnd,
            downloadedBytes = 0L,
            status = SegmentStatus.Pending,
        )
        segments.add(newSeg)
        return newSeg
    }

    companion object {
        fun preallocateFile(file: File, totalBytes: Long) {
            file.parentFile?.mkdirs()
            if (totalBytes <= 0L) {
                if (!file.exists()) file.createNewFile()
                return
            }
            RandomAccessFile(file, "rw").use { raf ->
                if (raf.length() != totalBytes) {
                    raf.setLength(totalBytes)
                }
            }
        }
    }
}
