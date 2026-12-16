package com.motionsalt.core.dl

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class DlStoreTest {
    private fun rec(id: String, state: DlState = DlState.QUEUED) =
        DlRecord(id, "b", "$id.mkv", "out/$id.mkv", "job1", null, 10L, "ab", state = state)

    private fun tmp() = File.createTempFile("dlq", ".json").also { it.delete() }

    @Test fun survivesReload() {
        val f = tmp()
        DlStore(f).apply { put(rec("a")); update("a") { it.copy(state = DlState.DOWNLOADING, doneBytes = 4, dest = "file:///x") } }
        val r = DlStore(f).get("a")!!
        assertEquals(DlState.DOWNLOADING, r.state)
        assertEquals(4L, r.doneBytes)
        assertEquals("file:///x", r.dest)
        assertNull(r.directUrl)
    }

    @Test fun interruptedRunsAgainButPausedAndFinishedDoNot() {
        val s = DlStore(tmp())
        s.put(rec("done", DlState.COMPLETE)); s.put(rec("paused", DlState.PAUSED)); s.put(rec("mid", DlState.RECONNECTING))
        assertEquals("mid", s.next()!!.id)
        s.remove("mid")
        assertNull(s.next())
    }

    @Test fun corruptFileIsIgnored() {
        val f = tmp().also { it.writeText("{nope") }
        assertTrue(DlStore(f).all().isEmpty())
    }
}
