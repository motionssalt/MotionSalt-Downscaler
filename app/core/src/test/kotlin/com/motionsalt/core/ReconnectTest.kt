package com.motionsalt.core

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReconnectTest {
    @Test
    fun verdictVectorsMatch() {
        val repo = System.getProperty("repo")
        val f = File(repo, "backend/tests/vectors/verdicts.json")
        val root = JSONObject(f.readText())
        val arr = root.getJSONArray("cases")
        for (i in 0 until arr.length()) {
            val c = arr.getJSONObject(i)
            val diag = if (c.isNull("diag")) null else c.getJSONObject("diag")
            val silentS = c.optLong("silent_s", 0L)
            val expected = c.getString("expected")
            val actual = classify(diag, silentS).name.lowercase()
            assertEquals("Vector ${c.getString("name")}", expected, actual)
        }
    }

    @Test
    fun policySwitchesOnNewTunnelUrl() {
        val step = ReconnectPolicy.decide(
            current = "https://old.trycloudflare.com",
            answer = RvAnswer("https://new.trycloudflare.com", silentS = 4, diag = null),
            lostS = 15,
        )
        assertEquals(Step.Switch("https://new.trycloudflare.com"), step)
    }

    @Test
    fun policyEndsWhenFinalOrTimedOut() {
        val finalStep = ReconnectPolicy.decide(
            current = "https://a.trycloudflare.com",
            answer = RvAnswer("https://a.trycloudflare.com", 5, JSONObject().put("final", true)),
            lostS = 10,
        )
        assertEquals(Step.End, finalStep)
        assertEquals(Step.End, ReconnectPolicy.decide("https://a.trycloudflare.com", null, GIVE_UP_UNKNOWN_S))
    }
}
