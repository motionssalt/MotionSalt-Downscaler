package com.motionsalt.core

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class SessionPersistenceTest {
    @Test
    fun sessionAndJobStateSurviveSimulatedRestart() {
        val dir = Files.createTempDirectory("msd-persist-test").toFile()
        try {
            val file = java.io.File(dir, "session_state.json")
            val pairing = Protocol.encode(Pairing("https://t1.trycloudflare.com", "tok_restart_1234", "sess_r"))
            val job = Job(
                id = "job-42",
                state = "running",
                title = "Movie Batch",
                currentFile = "Movie_01.mkv",
                stageId = "downscale",
                stageTitle = "Downscaling to 720p",
                pct = 48.5,
                doneCount = 1,
                totalCount = 3,
            )

            // Process 1 saves state
            val store1 = SessionStateStore(file)
            store1.save(
                PersistedSessionState(
                    pairingCode = pairing,
                    sessionActive = true,
                    selectedJobId = "job-42",
                    jobs = listOf(job),
                    updatedAtMs = 123456789L,
                ),
            )

            // Simulated cold restart: new SessionStateStore reading from disk
            val store2 = SessionStateStore(file)
            val restored = store2.load()
            assertTrue(restored.sessionActive)
            assertEquals(pairing, restored.pairingCode)
            assertEquals("job-42", restored.selectedJobId)
            assertEquals(1, restored.jobs.size)
            assertEquals("Movie_01.mkv", restored.jobs[0].currentFile)
            assertEquals(48.5, restored.jobs[0].pct ?: 0.0, 0.01)
            assertEquals(3, restored.jobs[0].totalCount)
        } finally {
            dir.deleteRecursively()
        }
    }
}
