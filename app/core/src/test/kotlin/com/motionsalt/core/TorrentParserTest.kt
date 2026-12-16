package com.motionsalt.core

import org.junit.Assert.*
import org.junit.Test

class TorrentParserTest {
    private fun be(s: String) = "${s.toByteArray().size}:$s".toByteArray()
    private fun cat(vararg parts: ByteArray): ByteArray = parts.fold(ByteArray(0)) { a, b -> a + b }

    @Test fun `parses single file torrent with infohash`() {
        val info = cat("d".toByteArray(), be("length"), "i4096e".toByteArray(), be("name"), be("movie.mkv"), "e".toByteArray())
        val raw = cat("d".toByteArray(), be("info"), info, "e".toByteArray())
        val parsed = TorrentParser.parse(raw)
        assertEquals("movie.mkv", parsed.name)
        assertEquals(40, parsed.infoHashHex.length)
        assertEquals(1, parsed.files.size)
        assertEquals(1, parsed.files[0].index)
        assertEquals(4096L, parsed.files[0].sizeBytes)
        assertTrue(parsed.files[0].isVideo)
    }

    @Test fun `parses multi file torrent and identifies videos`() {
        val f1 = cat("d".toByteArray(), be("length"), "i100e".toByteArray(), be("path"), "l".toByteArray(), be("notes.txt"), "e".toByteArray(), "e".toByteArray())
        val f2 = cat("d".toByteArray(), be("length"), "i5000e".toByteArray(), be("path"), "l".toByteArray(), be("Season 1"), be("ep01.mkv"), "e".toByteArray(), "e".toByteArray())
        // Properly encode d5:filesl<f1><f2>e4:name4:Packe
        val properInfo = cat("d".toByteArray(), be("files"), "l".toByteArray(), f1, f2, "e".toByteArray(), be("name"), be("Pack"), "e".toByteArray())
        val raw = cat("d".toByteArray(), be("info"), properInfo, "e".toByteArray())
        val parsed = TorrentParser.parse(raw)
        assertEquals("Pack", parsed.name)
        assertEquals(2, parsed.files.size)
        assertFalse(parsed.files[0].isVideo)
        assertTrue(parsed.files[1].isVideo)
        assertEquals("Season 1/ep01.mkv", parsed.files[1].path)
        assertEquals(setOf(2), parsed.videoIndices)
    }

    @Test fun `parses and formats select_files specs`() {
        assertEquals(listOf(1, 2, 3, 5, 6), TorrentParser.parseSelectFilesSpec("5-6, 1-3, 2"))
        assertEquals("1-3,5-6", TorrentParser.formatSelectFilesSpec(listOf(6, 1, 2, 5, 3)))
        assertTrue(TorrentParser.parseSelectFilesSpec("").isEmpty())
        assertThrows(IllegalArgumentException::class.java) { TorrentParser.parseSelectFilesSpec("0") }
        assertThrows(IllegalArgumentException::class.java) { TorrentParser.parseSelectFilesSpec("8-3") }
    }
}
