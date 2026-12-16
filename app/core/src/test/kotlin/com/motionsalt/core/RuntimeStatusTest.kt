package com.motionsalt.core

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The JSON files were captured from the real backend by backend/tests/test_fresh_env.py. */
class RuntimeStatusTest {
    private fun json(name: String) =
        JSONObject(File(System.getProperty("repo"), "backend/tests/vectors/runtime_state/$name.json").readText())
    private fun view(name: String) = RuntimeReadiness.evaluate(true, SetupStatus.parse(json(name)))

    @Test fun `real backend answers map to their states and recovery actions`() {
        assertEquals(RuntimeState.NotRun to Recovery.RunSetup, view("not_run").let { it.state to it.recovery })
        assertEquals(RuntimeState.Ready to null, view("ready").let { it.state to it.recovery })
        assertEquals(RuntimeState.NeedsVerification to Recovery.Verify, view("needs_verification").let { it.state to it.recovery })
        val failed = view("failed")
        assertEquals(RuntimeState.Failed, failed.state)
        assertTrue(failed.detail.contains("libtorrent"))
    }

    @Test fun `disconnect wins over a stale ready status`() {
        val v = RuntimeReadiness.evaluate(false, SetupStatus.parse(json("ready")))
        assertEquals(RuntimeState.Disconnected to Recovery.Reconnect, v.state to v.recovery)
    }

    @Test fun `running is installing and no status is not run`() {
        assertEquals(RuntimeState.Installing, RuntimeReadiness.evaluate(true, SetupStatus("running", 10, null, emptyList())).state)
        assertEquals(RuntimeState.NotRun, RuntimeReadiness.evaluate(true, null).state)
    }

    @Test fun `done without verified packages is never ready`() {
        val s = SetupStatus("done", 100, null, emptyList(), dependencyState = "not_run")
        assertEquals(RuntimeState.Failed, RuntimeReadiness.evaluate(true, s).state)
    }

    @Test fun `health carries readiness`() {
        assertTrue(Health.parse(json("health_ready")).ready)
        assertFalse(Health.parse(JSONObject()).ready)
    }

    @Test fun `cpu diagnostics never claim a gpu`() {
        val rows = RuntimeDiagnostics.rows(json("diagnostics_cpu"), true).toMap()
        assertEquals("None (CPU)", rows["GPU"])
        assertTrue(rows.getValue("NVENC test encode").startsWith("not usable"))
        assertTrue(rows.getValue("libtorrent").endsWith("(import OK)"))
    }

    @Test fun `setup capabilities capture gpu reason and hint from real json`() {
        val ready = SetupStatus.parse(json("ready"))
        assertFalse(ready.capabilities.gpu)
        assertFalse(ready.capabilities.nvenc)
        assertEquals("no GPU allocated", ready.capabilities.nvencReason)
        assertTrue(ready.capabilities.gpuHint?.contains("Change runtime type") == true)
        assertEquals("2.1.3.0", ready.capabilities.libtorrentVersion)
    }
}
