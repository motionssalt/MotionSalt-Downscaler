package com.motionsalt.core

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

data class TorrentFileEntry(
    val index: Int,
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val isVideo: Boolean,
)

data class ParsedTorrent(
    val name: String,
    val infoHashHex: String,
    val files: List<TorrentFileEntry>,
) {
    val totalSizeBytes: Long get() = files.sumOf { it.sizeBytes }
    val videoIndices: Set<Int> get() = files.filter { it.isVideo }.mapTo(LinkedHashSet()) { it.index }
    val allIndices: Set<Int> get() = files.mapTo(LinkedHashSet()) { it.index }
}

/**
 * Pure-Kotlin bencode parser for local and remote `.torrent` files.
 * Produces 1-based file indices matching `aria2c --select-file`.
 */
object TorrentParser {
    private val videoExtensions = setOf(
        ".mkv", ".mp4", ".webm", ".avi", ".mov", ".m4v",
        ".mpeg", ".mpg", ".ts", ".flv", ".wmv", ".ogv",
    )

    private class Cursor(val data: ByteArray, var pos: Int = 0) {
        fun peek(): Byte {
            if (pos >= data.size) throw IllegalArgumentException("Unexpected end of torrent data")
            return data[pos]
        }
    }

    private fun decode(c: Cursor, captureInfo: ((Int, Int) -> Unit)? = null): Any {
        return when (val b = c.peek().toInt().toChar()) {
            'i' -> {
                c.pos++
                val end = indexOf(c.data, 'e'.code.toByte(), c.pos)
                val numStr = String(c.data, c.pos, end - c.pos, StandardCharsets.US_ASCII)
                c.pos = end + 1
                numStr.toLongOrNull() ?: throw IllegalArgumentException("Invalid bencode integer")
            }
            'l' -> {
                c.pos++
                val list = mutableListOf<Any>()
                while (c.peek() != 'e'.code.toByte()) {
                    list += decode(c)
                }
                c.pos++
                list
            }
            'd' -> {
                c.pos++
                val map = LinkedHashMap<String, Any>()
                while (c.peek() != 'e'.code.toByte()) {
                    val keyBytes = decode(c) as? ByteArray
                        ?: throw IllegalArgumentException("Bencode dictionary key must be bytes")
                    val key = String(keyBytes, StandardCharsets.UTF_8)
                    val valStart = c.pos
                    val value = decode(c)
                    val valEnd = c.pos
                    if (captureInfo != null && key == "info") {
                        captureInfo(valStart, valEnd)
                    }
                    map[key] = value
                }
                c.pos++
                map
            }
            in '0'..'9' -> {
                val colon = indexOf(c.data, ':'.code.toByte(), c.pos)
                val lenStr = String(c.data, c.pos, colon - c.pos, StandardCharsets.US_ASCII)
                val len = lenStr.toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid bencode byte length")
                val start = colon + 1
                if (len < 0 || start + len > c.data.size) {
                    throw IllegalArgumentException("Truncated bencode byte string")
                }
                val slice = c.data.copyOfRange(start, start + len)
                c.pos = start + len
                slice
            }
            else -> throw IllegalArgumentException("Unexpected bencode token '$b'")
        }
    }

    private fun indexOf(data: ByteArray, target: Byte, from: Int): Int {
        for (i in from until data.size) {
            if (data[i] == target) return i
        }
        throw IllegalArgumentException("Unterminated bencode value")
    }

    private fun asUtf8(value: Any?): String? = when (value) {
        is ByteArray -> String(value, StandardCharsets.UTF_8)
        is String -> value
        else -> null
    }

    fun isVideoFileName(name: String): Boolean {
        val lower = name.lowercase()
        val dot = lower.lastIndexOf('.')
        return dot >= 0 && lower.substring(dot) in videoExtensions
    }

    @Suppress("UNCHECKED_CAST")
    fun parse(data: ByteArray): ParsedTorrent {
        require(data.isNotEmpty()) { "Torrent file is empty" }
        var infoStart = -1
        var infoEnd = -1
        val root = decode(Cursor(data)) { s, e ->
            if (infoStart < 0) {
                infoStart = s
                infoEnd = e
            }
        } as? Map<String, Any> ?: throw IllegalArgumentException("Invalid torrent root")
        val info = root["info"] as? Map<String, Any>
            ?: throw IllegalArgumentException("Torrent missing info dictionary")
        val infoHashHex = if (infoStart in 0 until infoEnd) {
            MessageDigest.getInstance("SHA-1")
                .digest(data.copyOfRange(infoStart, infoEnd))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        } else {
            ""
        }
        val name = (asUtf8(info["name.utf-8"]) ?: asUtf8(info["name"]) ?: "torrent").trim().ifBlank { "torrent" }
        val rawFiles = info["files"] as? List<Any>
        val files = if (rawFiles != null) {
            rawFiles.mapIndexedNotNull { idx, raw ->
                val entry = raw as? Map<String, Any> ?: return@mapIndexedNotNull null
                val parts = (entry["path.utf-8"] as? List<Any>) ?: (entry["path"] as? List<Any>) ?: return@mapIndexedNotNull null
                val segs = parts.mapNotNull { asUtf8(it)?.replace('\\', '/')?.takeIf(String::isNotBlank) }
                if (segs.isEmpty()) return@mapIndexedNotNull null
                val rel = segs.joinToString("/")
                val leaf = segs.last()
                val size = (entry["length"] as? Long)?.coerceAtLeast(0L) ?: 0L
                TorrentFileEntry(
                    index = idx + 1,
                    name = leaf,
                    path = rel,
                    sizeBytes = size,
                    isVideo = isVideoFileName(leaf),
                )
            }
        } else {
            val size = (info["length"] as? Long)?.coerceAtLeast(0L) ?: 0L
            listOf(
                TorrentFileEntry(
                    index = 1,
                    name = name,
                    path = name,
                    sizeBytes = size,
                    isVideo = isVideoFileName(name),
                ),
            )
        }
        return ParsedTorrent(name = name, infoHashHex = infoHashHex, files = files)
    }

    /** Parse a human spec like `1, 3-5, 8` into sorted 1-based indices. Throws on invalid syntax. */
    fun parseSelectFilesSpec(raw: String): List<Int> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val out = LinkedHashSet<Int>()
        for (part in trimmed.split(',')) {
            val tok = part.trim()
            if (tok.isEmpty()) continue
            if ('-' in tok) {
                val pieces = tok.split('-')
                if (pieces.size != 2) throw IllegalArgumentException("Invalid range '$tok'")
                val a = pieces[0].trim().toIntOrNull() ?: throw IllegalArgumentException("Invalid index in '$tok'")
                val b = pieces[1].trim().toIntOrNull() ?: throw IllegalArgumentException("Invalid index in '$tok'")
                if (a < 1 || b < a || b - a > 10_000 || b > 100_000) {
                    throw IllegalArgumentException("Range '$tok' out of bounds")
                }
                for (i in a..b) out += i
            } else {
                val v = tok.toIntOrNull() ?: throw IllegalArgumentException("Invalid index '$tok'")
                if (v < 1 || v > 100_000) throw IllegalArgumentException("Index '$tok' out of bounds")
                out += v
            }
        }
        return out.sorted()
    }

    /** Format sorted 1-based indices compactly like `1,3-5,8`. */
    fun formatSelectFilesSpec(indices: Collection<Int>): String {
        val sorted = indices.filter { it >= 1 }.distinct().sorted()
        if (sorted.isEmpty()) return ""
        val ranges = mutableListOf<String>()
        var start = sorted[0]
        var prev = sorted[0]
        for (i in 1 until sorted.size) {
            val cur = sorted[i]
            if (cur == prev + 1) {
                prev = cur
            } else {
                ranges += if (start == prev) "$start" else "$start-$prev"
                start = cur
                prev = cur
            }
        }
        ranges += if (start == prev) "$start" else "$start-$prev"
        return ranges.joinToString(",")
    }
}
