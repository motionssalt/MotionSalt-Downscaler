package com.motionsalt.core

data class ProjectSelectionState(
    val active: Boolean = false,
    val selectedIds: Set<String> = emptySet(),
) {
    val selectedCount: Int get() = selectedIds.size

    fun isSelected(jobId: String): Boolean = jobId in selectedIds

    fun enterWith(jobId: String): ProjectSelectionState =
        ProjectSelectionState(active = true, selectedIds = setOf(jobId))

    fun toggle(jobId: String): ProjectSelectionState =
        if (!active) enterWith(jobId)
        else copy(selectedIds = if (jobId in selectedIds) selectedIds - jobId else selectedIds + jobId)

    fun selectAll(jobIds: Collection<String>): ProjectSelectionState =
        copy(active = true, selectedIds = jobIds.toSet())

    fun deselectAll(): ProjectSelectionState =
        copy(active = true, selectedIds = emptySet())

    fun exit(): ProjectSelectionState =
        ProjectSelectionState(active = false, selectedIds = emptySet())

    fun retainedWith(visibleIds: Collection<String>): ProjectSelectionState {
        if (!active) return this
        val valid = visibleIds.toSet()
        return copy(selectedIds = selectedIds.intersect(valid))
    }
}

data class ProjectDeleteOutcome(
    val jobId: String,
    val displayTitle: String,
    val succeeded: Boolean,
    val error: String? = null,
)

data class BulkDeleteReport(
    val attemptedIds: List<String>,
    val succeededIds: List<String>,
    val failures: List<ProjectDeleteOutcome>,
    val deletePhoneVideos: Boolean,
) {
    val failedIds: List<String> get() = failures.map { it.jobId }
    val hasFailures: Boolean get() = failures.isNotEmpty()
}
