package com.motionsalt.downscaler.dl

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.motionsalt.core.DEFAULT_SAVE_FOLDER_NAME
import com.motionsalt.core.MediaAccessStatus
import com.motionsalt.core.SaveTarget
import com.motionsalt.core.SavePolicy
import com.motionsalt.core.StorageReadiness
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The app's own dedicated folder: Movies/MotionSalt Downscaler (video) and Download/MotionSalt Downscaler (everything else).
 * Written through MediaStore, so no all-files access is ever needed. Downloads land in app storage first and are
 * moved here once the size and checksum are verified.
 */
object SavedFolder {
    fun mediaAccess(ctx: Context, sdk: Int = Build.VERSION.SDK_INT): MediaAccessStatus {
        fun has(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
        return SavePolicy.evaluateMediaAccess(
            sdkInt = sdk,
            readMediaVideo = sdk < 33 || has(Manifest.permission.READ_MEDIA_VIDEO),
            readMediaImages = true,
            visualUserSelected = sdk >= 34 && has("android.permission.READ_MEDIA_VISUAL_USER_SELECTED"),
            readExternal = sdk >= 33 || has(Manifest.permission.READ_EXTERNAL_STORAGE),
            writeExternal = sdk >= 29 || has(Manifest.permission.WRITE_EXTERNAL_STORAGE),
        )
    }

    fun readiness(ctx: Context, name: String = "a.mkv", mime: String = "video/x-matroska", sdk: Int = Build.VERSION.SDK_INT): StorageReadiness =
        SavePolicy.evaluateWrite(
            sdkInt = sdk,
            legacyWriteGranted = sdk >= 29 || ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED,
            mime = mime,
            filename = name,
        )

    /** Moves [file] into the dedicated folder. [relPath] may contain sub-folders, which are kept. Returns the saved URI. */
    fun save(ctx: Context, file: File, relPath: String, mime: String): Uri {
        val parts = relPath.split('/').filter { it.isNotBlank() && it != "." && it != ".." }.ifEmpty { listOf(file.name) }
        val name = parts.last()
        val sub = parts.dropLast(1).joinToString("/")
        val free = runCatching { StatFs(Environment.getExternalStorageDirectory().absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (!SavePolicy.hasEnoughSpace(free, file.length())) throw IOException("Not enough free space on the phone to save this file.")
        val plan = (readiness(ctx, name, mime) as? StorageReadiness.Ready)?.plan
            ?: throw IOException("Allow storage access to save into the MotionSalt Downscaler folder.")
        val folder = if (sub.isEmpty()) DEFAULT_SAVE_FOLDER_NAME else "$DEFAULT_SAVE_FOLDER_NAME/$sub"
        return when (plan.target) {
            SaveTarget.MediaStoreMedia -> viaStore(ctx, file, name, mime, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_MOVIES + "/" + folder)
            SaveTarget.MediaStoreDownloads -> viaStore(ctx, file, name, mime, MediaStore.Downloads.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_DOWNLOADS + "/" + folder)
            SaveTarget.LegacyMedia -> legacy(ctx, file, name, mime, folder)
        }
    }

    private fun existing(ctx: Context, collection: Uri, rel: String): Set<String> {
        val out = mutableSetOf<String>()
        runCatching {
            ctx.contentResolver.query(
                collection, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("$rel%"), null,
            )?.use { c -> while (c.moveToNext()) c.getString(0)?.let { out += it.lowercase() } }
        }
        return out
    }

    private fun viaStore(ctx: Context, file: File, name: String, mime: String, collection: Uri, rel: String): Uri {
        val unique = SavePolicy.uniqueFileName(name, existing(ctx, collection, rel))
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, unique)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(collection, values) ?: throw IOException("Could not create the file in $rel")
        try {
            val written = file.inputStream().use { input ->
                ctx.contentResolver.openOutputStream(uri, "w")?.use { input.copyTo(it, bufferSize = 512 * 1024) } ?: throw IOException("Could not write the file")
            }
            if (written != file.length()) throw IOException("The saved copy is incomplete. Tap Retry.")
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun legacy(ctx: Context, file: File, name: String, mime: String, folder: String): Uri {
        val root = if (SavePolicy.isVideoOutput(mime, name)) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_DOWNLOADS
        val dir = File(Environment.getExternalStoragePublicDirectory(root), folder)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create the MotionSalt Downscaler folder.")
        val dest = File(dir, SavePolicy.uniqueFileName(name, dir.list()?.map { it.lowercase() }?.toSet().orEmpty()))
        try {
            file.inputStream().use { i -> dest.outputStream().use { o -> i.copyTo(o, bufferSize = 512 * 1024) } }
            if (dest.length() != file.length()) throw IOException("The saved copy is incomplete. Tap Retry.")
            var scanned: Uri? = null
            val latch = CountDownLatch(1)
            runCatching {
                MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), arrayOf(mime)) { _, u -> scanned = u; latch.countDown() }
                latch.await(3, TimeUnit.SECONDS)
            }
            return scanned ?: Uri.fromFile(dest)
        } catch (e: Exception) {
            runCatching { dest.delete() }
            throw e
        }
    }
}
