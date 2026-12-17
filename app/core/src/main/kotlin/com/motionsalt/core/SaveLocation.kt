package com.motionsalt.core

import java.security.MessageDigest

const val DEFAULT_SAVE_FOLDER_NAME = "MotionSalt Downscaler"
const val FIXED_SAVE_DISPLAY_PATH = "Movies/MotionSalt Downscaler"

enum class SaveTarget { MediaStoreMedia, MediaStoreDownloads, LegacyMedia }
enum class MediaAccessStatus { Granted, Limited, Denied }
enum class StorageFixReason { RequestLegacyWritePermission }

data class SavePlan(
    val target: SaveTarget,
    val folderName: String,
    val displayPath: String,
)

sealed interface StorageReadiness {
    data class Ready(val plan: SavePlan) : StorageReadiness
    data class NeedsFix(val reason: StorageFixReason) : StorageReadiness
}

/**
 * Pure storage permission and fixed-folder save policy across all supported Android versions (minSdk 26..37):
 * - Dedicated fixed folder: Movies/MotionSalt Downscaler (visible in Gallery and File Manager; non-customizable).
 * - API 34+ (Android 14+): READ_MEDIA_VIDEO (READ_MEDIA_VISUAL_USER_SELECTED -> Limited).
 *   MediaStore inserts to Movies/MotionSalt Downscaler work under Scoped Storage without MANAGE_EXTERNAL_STORAGE.
 * - API 33 (Android 13): READ_MEDIA_VIDEO.
 * - API 29-32 (Android 10-12L): READ_EXTERNAL_STORAGE (maxSdkVersion=32); MediaStore writes without WRITE_EXTERNAL_STORAGE.
 * - API 26-28 (Android 8-9): READ_EXTERNAL_STORAGE + WRITE_EXTERNAL_STORAGE (maxSdkVersion=28) required to write to Movies/MotionSalt Downscaler.
 */
object SavePolicy {
    fun evaluateWrite(
        sdkInt: Int,
        legacyWriteGranted: Boolean,
        mime: String = "video/mp4",
        filename: String = "output.mp4",
    ): StorageReadiness {
        if (sdkInt >= 29) {
            val target = if (isMediaOutput(mime, filename)) {
                SaveTarget.MediaStoreMedia
            } else {
                SaveTarget.MediaStoreDownloads
            }
            val display = if (target == SaveTarget.MediaStoreMedia) {
                FIXED_SAVE_DISPLAY_PATH
            } else {
                "Download/$DEFAULT_SAVE_FOLDER_NAME"
            }
            return StorageReadiness.Ready(
                SavePlan(
                    target = target,
                    folderName = DEFAULT_SAVE_FOLDER_NAME,
                    displayPath = display,
                ),
            )
        }
        if (legacyWriteGranted) {
            return StorageReadiness.Ready(
                SavePlan(
                    target = SaveTarget.LegacyMedia,
                    folderName = DEFAULT_SAVE_FOLDER_NAME,
                    displayPath = FIXED_SAVE_DISPLAY_PATH,
                ),
            )
        }
        return StorageReadiness.NeedsFix(StorageFixReason.RequestLegacyWritePermission)
    }

    fun evaluateMediaAccess(
        sdkInt: Int,
        readMediaVideo: Boolean,
        readMediaImages: Boolean,
        visualUserSelected: Boolean,
        readExternal: Boolean,
        writeExternal: Boolean,
    ): MediaAccessStatus {
        return when {
            sdkInt >= 34 -> when {
                readMediaVideo -> MediaAccessStatus.Granted
                visualUserSelected -> MediaAccessStatus.Limited
                else -> MediaAccessStatus.Denied
            }
            sdkInt == 33 -> if (readMediaVideo) MediaAccessStatus.Granted else MediaAccessStatus.Denied
            sdkInt in 29..32 -> if (readExternal) MediaAccessStatus.Granted else MediaAccessStatus.Denied
            else -> if (writeExternal && readExternal) MediaAccessStatus.Granted else MediaAccessStatus.Denied
        }
    }

    fun requiredPermissionsForApi(sdkInt: Int): List<String> = when {
        sdkInt >= 33 -> listOf("android.permission.READ_MEDIA_VIDEO")
        sdkInt in 29..32 -> listOf("android.permission.READ_EXTERNAL_STORAGE")
        else -> listOf(
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
        )
    }

    /** Only video goes to Movies (MediaStore.Video); subtitles and individual non-video files go to Download/MotionSalt Downscaler. */
    fun isMediaOutput(mime: String, filename: String): Boolean = isVideoOutput(mime, filename)

    fun isVideoOutput(mime: String, filename: String): Boolean {
        val m = mime.lowercase()
        if (m.startsWith("video/")) return true
        if (m.startsWith("image/")) return false
        val lowerName = filename.lowercase()
        return lowerName.endsWith(".mp4") || lowerName.endsWith(".mkv") || lowerName.endsWith(".webm") ||
            lowerName.endsWith(".mov") || lowerName.endsWith(".avi") || lowerName.endsWith(".m4v")
    }

    /** Generates a non-colliding filename (e.g. `clip (1).mp4`) for MediaStore / legacy directories. */
    fun uniqueFileName(desired: String, existingLower: Set<String>): String {
        val clean = desired.trim().ifBlank { "MotionSalt-result" }
        val normalized = existingLower.mapTo(HashSet(existingLower.size)) { it.lowercase() }
        if (clean.lowercase() !in normalized) return clean
        val dot = clean.lastIndexOf('.')
        val (stem, ext) = if (dot > 0 && dot < clean.length - 1) {
            clean.substring(0, dot) to clean.substring(dot)
        } else {
            clean to ""
        }
        for (i in 1..9999) {
            val candidate = "$stem ($i)$ext"
            if (candidate.lowercase() !in normalized) return candidate
        }
        return "${stem}_${System.currentTimeMillis()}$ext"
    }

    fun hasEnoughSpace(availableBytes: Long, requiredBytes: Long, marginBytes: Long = 16L * 1024L * 1024L): Boolean {
        if (requiredBytes <= 0L) return true
        return availableBytes >= requiredBytes + marginBytes
    }

    fun verifySha256(actualBytes: ByteArray, expectedHex: String?): Boolean {
        if (expectedHex.isNullOrBlank()) return true
        val digest = MessageDigest.getInstance("SHA-256").digest(actualBytes)
        val actualHex = digest.joinToString("") { "%02x".format(it) }
        return actualHex.equals(expectedHex.trim(), ignoreCase = true)
    }
}
