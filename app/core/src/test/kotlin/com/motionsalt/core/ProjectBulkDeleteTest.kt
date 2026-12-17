package com.motionsalt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectBulkDeleteTest {
    @Test
    fun `selection supports long-press enter, toggle, selectAll, deselectAll, retain, exit`() {
        val jobs = listOf("j1", "j2", "j3")
        val initial = ProjectSelectionState()
        assertFalse(initial.active)
        assertEquals(0, initial.selectedCount)

        val entered = initial.enterWith("j2")
        assertTrue(entered.active)
        assertEquals(setOf("j2"), entered.selectedIds)

        val added = entered.toggle("j1")
        assertEquals(setOf("j1", "j2"), added.selectedIds)

        val removed = added.toggle("j2")
        assertEquals(setOf("j1"), removed.selectedIds)

        val all = removed.selectAll(jobs)
        assertEquals(setOf("j1", "j2", "j3"), all.selectedIds)
        assertEquals(3, all.selectedCount)

        val retained = all.retainedWith(listOf("j1", "j3"))
        assertEquals(setOf("j1", "j3"), retained.selectedIds)

        val none = retained.deselectAll()
        assertTrue(none.active)
        assertEquals(0, none.selectedCount)

        val exited = all.exit()
        assertFalse(exited.active)
        assertEquals(0, exited.selectedCount)
    }

    @Test
    fun `bulk delete report exposes succeeded and failed ids`() {
        val report = BulkDeleteReport(
            attemptedIds = listOf("j1", "j2", "j3"),
            succeededIds = listOf("j1", "j3"),
            failures = listOf(ProjectDeleteOutcome("j2", "Clip 2", succeeded = false, error = "HTTP 500")),
            deletePhoneVideos = false,
        )
        assertTrue(report.hasFailures)
        assertEquals(listOf("j2"), report.failedIds)
        assertEquals(listOf("j1", "j3"), report.succeededIds)
        assertFalse(report.deletePhoneVideos)
    }
}
