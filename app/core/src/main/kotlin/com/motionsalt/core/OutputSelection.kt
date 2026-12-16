package com.motionsalt.core

import org.json.JSONObject

data class OutputFileEntry(
    val relPath: String,
    val filename: String,
    val sizeBytes: Long,
    val etag: String? = null,
    val sha256: String? = null,
) {
    companion object {
        fun parse(o: JSONObject): OutputFileEntry = OutputFileEntry(
            relPath = o.optString("rel_path"),
            filename = o.optString("filename"),
            sizeBytes = o.optLong("size_bytes", 0L),
            etag = o.optString("etag").takeIf { it.isNotBlank() && !o.isNull("etag") },
            sha256 = o.optString("sha256").takeIf { it.length == 64 && !o.isNull("sha256") },
        )
    }
}

data class OutputSelectionState(
    val files: List<OutputFileEntry> = emptyList(),
    val selectedRelPaths: Set<String> = emptySet(),
) {
    val selectedFiles: List<OutputFileEntry> get() = files.filter { it.relPath in selectedRelPaths }
    val selectedCount: Int get() = selectedFiles.size
    val totalCount: Int get() = files.size
    val selectedBytes: Long get() = selectedFiles.sumOf { it.sizeBytes }
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
    val allSelected: Boolean get() = files.isNotEmpty() && selectedFiles.size == files.size
    val noneSelected: Boolean get() = selectedFiles.isEmpty()

    fun toggle(relPath: String): OutputSelectionState {
        val next = if (relPath in selectedRelPaths) selectedRelPaths - relPath else selectedRelPaths + relPath
        return copy(selectedRelPaths = next)
    }

    fun selectAll(): OutputSelectionState = copy(selectedRelPaths = files.mapTo(LinkedHashSet()) { it.relPath })
    fun clear(): OutputSelectionState = copy(selectedRelPaths = emptySet())

    fun withFiles(newFiles: List<OutputFileEntry>, selectAllByDefault: Boolean = false): OutputSelectionState {
        val validPaths = newFiles.mapTo(HashSet()) { it.relPath }
        val kept = if (selectAllByDefault && selectedRelPaths.isEmpty()) validPaths else selectedRelPaths.intersect(validPaths)
        return OutputSelectionState(files = newFiles, selectedRelPaths = kept)
    }
}
