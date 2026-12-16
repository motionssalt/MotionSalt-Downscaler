package com.motionsalt.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PackTaskTest {
    private fun task(state: String, stage: String, links: String = "[]", status: String = "uploading") = PackTask.parse(
        JSONObject(
            """{"id":"p","job_id":"j","state":"$state","stage":"$stage","pct":50.0,"speed_bps":100.0,"done_bytes":500,
            "total_bytes":1000,"file_count":2,"source_bytes":null,"error":null,"links":$links,
            "parts":[{"name":"a.001","size_bytes":1000,"status":"$status","link":null,"error":null}]}""",
        ),
    )

    @Test fun runningUploadBecomesAJobWithRealNumbers() {
        val j = task("running", "uploading").asJob()
        assertTrue(j.active)
        assertEquals("Uploading to GoFile", j.title)
        assertEquals(50.0, j.pct!!, 0.01)
        assertEquals(5.0, j.etaS!!, 0.01)
    }

    @Test fun splittingIsIndeterminate() = assertNull(task("running", "splitting").asJob().pct)

    @Test fun messagesNeverInventALink() {
        assertEquals("Packaging failed", task("failed", "failed", status = "failed").doneMessage().first)
        assertEquals("Temp link ready", task("completed", "completed", """["https://x"]""", "uploaded").doneMessage().first)
        assertEquals("ZIP ready", task("completed", "completed").doneMessage().first)
        assertEquals("Upload partly failed", task("partial", "partial", """["https://x"]""", "failed").doneMessage().first)
    }
}
