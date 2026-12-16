package com.motionsalt.core

import org.junit.Assert.*
import org.junit.Test

class AlertsTest {
    @Test
    fun emitsNotificationsForSetupDoneJobDoneAndJobFailedOnce() {
        val ledger = NotifyLedger()
        val planner = AlertPlanner(ledger)

        // Running setup & running job
        val a1 = planner.plan(
            AlertInput(
                sessionId = "s1",
                connected = true,
                ended = false,
                endedText = null,
                reachable = true,
                failures = 0,
                setupState = "running",
                jobs = listOf(
                    Job(id = "j1", state = "running", title = "Episode 1"),
                    Job(id = "j2", state = "queued", title = "Episode 2"),
                ),
                nowMs = 1000L,
            ),
        )
        assertTrue(a1.isEmpty())

        // Setup done, j1 completed, j2 failed
        val a2 = planner.plan(
            AlertInput(
                sessionId = "s1",
                connected = true,
                ended = false,
                endedText = null,
                reachable = true,
                failures = 0,
                setupState = "done",
                jobs = listOf(
                    Job(id = "j1", state = "completed", title = "Episode 1", outputName = "Episode 1 [720p].mkv"),
                    Job(id = "j2", state = "failed", title = "Episode 2", error = "Disk full"),
                ),
                nowMs = 2000L,
            ),
        )
        assertEquals(setOf(AlertKind.SetupDone, AlertKind.JobDone, AlertKind.JobFailed), a2.map { it.kind }.toSet())

        // Repeating same terminal state must not emit duplicates
        val a3 = planner.plan(
            AlertInput(
                sessionId = "s1",
                connected = true,
                ended = false,
                endedText = null,
                reachable = true,
                failures = 0,
                setupState = "done",
                jobs = listOf(
                    Job(id = "j1", state = "completed", title = "Episode 1", outputName = "Episode 1 [720p].mkv"),
                    Job(id = "j2", state = "failed", title = "Episode 2", error = "Disk full"),
                ),
                nowMs = 3000L,
            ),
        )
        assertTrue(a3.isEmpty())
    }
}
