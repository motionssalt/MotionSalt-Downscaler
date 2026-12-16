package com.motionsalt.core

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test
    fun vectorsMatchExpected() {
        val repo = System.getProperty("repo")
        val f = File(repo, "backend/tests/vectors/connection_codes.json")
        val root = JSONObject(f.readText())
        val valid = root.getJSONArray("valid")
        for (i in 0 until valid.length()) {
            val c = valid.getJSONObject(i)
            val parsed = Protocol.parse(c.getString("input"))
            assertEquals(c.getString("url"), parsed.url)
            assertEquals(c.getString("token"), parsed.token)
            assertEquals(c.getString("id"), parsed.id)
            if (c.has("rv") && !c.isNull("rv")) {
                assertEquals(c.getString("rv"), parsed.rv)
            }
        }
        val invalid = root.getJSONArray("invalid")
        for (i in 0 until invalid.length()) {
            val c = invalid.getJSONObject(i)
            try {
                Protocol.parse(c.getString("input"))
                fail("Expected invalid vector to throw: ${c.getString("name")}")
            } catch (_: Exception) {
                // expected
            }
        }
    }

    @Test
    fun roundtripEncodeDecode() {
        val p = Pairing("https://abc-123.trycloudflare.com", "tok_secret_123456", "sess42", "https://rv.example.workers.dev")
        val encoded = Protocol.encode(p)
        assertTrue(encoded.startsWith("MSD1."))
        assertEquals(p, Protocol.parse(encoded))
    }
}
