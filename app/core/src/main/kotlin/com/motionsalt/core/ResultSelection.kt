package com.motionsalt.core

sealed class ResultTarget {
    data class SingleAsset(val asset: ReleaseAsset) : ResultTarget()
    data class SplitVideo(val pkg: SplitPackage) : ResultTarget()
}

data class SelectableResult(
    val key: String,
    val displayName: String,
    val savePath: String,
    val target: ResultTarget,
    val subtitleAsset: ReleaseAsset? = null,
    val primaryBytes: Long,
    val subtitleBytes: Long = subtitleAsset?.sizeBytes ?: 0L,
    val totalBytes: Long = primaryBytes + subtitleBytes,
    val isReady: Boolean = true,
    val missingParts: List<String> = emptyList(),
)

data class JobResultSelectionState(
    val items: List<SelectableResult> = emptyList(),
    val selectedKeys: Set<String> = emptySet(),
) {
    val selectedItems: List<SelectableResult>
        get() = items.filter { it.key in selectedKeys && it.isReady }

    val readyItems: List<SelectableResult>
        get() = items.filter { it.isReady }

    val selectedCount: Int
        get() = selectedItems.size

    val selectedBytes: Long
        get() = selectedItems.sumOf { it.totalBytes }

    val totalReadyCount: Int
        get() = readyItems.size

    val allSelected: Boolean
        get() = readyItems.isNotEmpty() && selectedCount == readyItems.size

    val noneSelected: Boolean
        get() = selectedCount == 0

    fun toggle(key: String): JobResultSelectionState {
        val item = items.firstOrNull { it.key == key } ?: return this
        if (!item.isReady) return this
        val next = if (key in selectedKeys) selectedKeys - key else selectedKeys + key
        return copy(selectedKeys = next)
    }

    fun selectAll(): JobResultSelectionState =
        copy(selectedKeys = readyItems.mapTo(LinkedHashSet()) { it.key })

    fun deselectAll(): JobResultSelectionState =
        copy(selectedKeys = emptySet())

    fun withItems(newItems: List<SelectableResult>): JobResultSelectionState {
        val validReady = newItems.filter { it.isReady }.mapTo(HashSet()) { it.key }
        return JobResultSelectionState(
            items = newItems,
            selectedKeys = selectedKeys.intersect(validReady),
        )
    }

    companion object {
        private val SUBTITLE_EXTS = setOf("srt", "vtt", "ass", "ssa")

        private fun isSubtitleAssetName(name: String): Boolean =
            name.lowercase().substringAfterLast('.', "") in SUBTITLE_EXTS

        fun buildSelectableResults(job: JobRecord): List<SelectableResult> {
            val outputs = job.outputAssets
            val splits = job.splitPackages
            val outputsByName = outputs.associateBy { it.name }
            val splitsByBase = splits.associateBy { it.baseName }

            val pairedSubtitleNames = HashSet<String>()
            val pairedSubtitleIds = HashSet<Long>()

            fun findCompanionSubtitle(videoAssetName: String, videoSavePath: String): ReleaseAsset? {
                val explicit = job.subtitleAssetFor(videoAssetName)
                if (explicit != null) {
                    pairedSubtitleNames += explicit.name
                    pairedSubtitleIds += explicit.id
                    return explicit
                }
                val assetStem = videoAssetName.substringBeforeLast('.', videoAssetName)
                val pathStem = videoSavePath.substringBeforeLast('.', videoSavePath)
                val fallback = outputs.firstOrNull { cand ->
                    isSubtitleAssetName(cand.name) && (
                        cand.name.substringBeforeLast('.', cand.name) == assetStem ||
                            job.savePathForAsset(cand.name).substringBeforeLast('.', "") == pathStem
                        )
                }
                if (fallback != null) {
                    pairedSubtitleNames += fallback.name
                    pairedSubtitleIds += fallback.id
                }
                return fallback
            }

            // Pre-compute paired subtitles for all videos & split packages so orphan subtitles stay separate.
            val videoOutputs = outputs.filterNot { isSubtitleAssetName(it.name) }
            val subForAsset = HashMap<Long, ReleaseAsset?>()
            for (asset in videoOutputs) {
                subForAsset[asset.id] = findCompanionSubtitle(asset.name, job.savePathForAsset(asset.name))
            }
            val subForSplit = HashMap<String, ReleaseAsset?>()
            for (pkg in splits) {
                subForSplit[pkg.baseName] = findCompanionSubtitle(pkg.baseName, pkg.savePath)
            }

            val emittedKeys = HashSet<String>()
            val result = ArrayList<SelectableResult>()

            fun addSingle(asset: ReleaseAsset) {
                val key = "asset:${asset.id}"
                if (!emittedKeys.add(key)) return
                val sub = subForAsset[asset.id]
                result += SelectableResult(
                    key = key,
                    displayName = job.displayNameForAsset(asset.name),
                    savePath = job.savePathForAsset(asset.name),
                    target = ResultTarget.SingleAsset(asset),
                    subtitleAsset = sub,
                    primaryBytes = asset.sizeBytes,
                    isReady = true,
                )
            }

            fun addSplit(pkg: SplitPackage) {
                val key = "split:${pkg.baseName}"
                if (!emittedKeys.add(key)) return
                val sub = subForSplit[pkg.baseName]
                result += SelectableResult(
                    key = key,
                    displayName = pkg.displayName,
                    savePath = pkg.savePath,
                    target = ResultTarget.SplitVideo(pkg),
                    subtitleAsset = sub,
                    primaryBytes = pkg.totalBytes,
                    isReady = pkg.isComplete,
                    missingParts = pkg.missingParts,
                )
            }

            // Follow job.files order first so results match processing/source list order.
            for (fp in job.files) {
                val aName = fp.assetName
                if (aName != null) {
                    val asset = outputsByName[aName]
                    if (asset != null && asset.id !in pairedSubtitleIds && asset.name !in pairedSubtitleNames) {
                        addSingle(asset)
                        continue
                    }
                    val split = splitsByBase[aName]
                    if (split != null) {
                        addSplit(split)
                        continue
                    }
                }
                val mName = fp.manifestAsset
                if (mName != null && mName.endsWith(".manifest.json")) {
                    val base = mName.removeSuffix(".manifest.json")
                    val split = splitsByBase[base]
                    if (split != null) {
                        addSplit(split)
                    }
                }
            }

            // Append any remaining non-paired output assets and split packages.
            for (asset in outputs) {
                if (asset.id in pairedSubtitleIds || asset.name in pairedSubtitleNames) continue
                addSingle(asset)
            }
            for (pkg in splits) {
                addSplit(pkg)
            }

            return result
        }
    }
}
