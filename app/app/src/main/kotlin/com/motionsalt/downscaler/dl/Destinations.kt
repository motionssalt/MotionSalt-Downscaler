package com.motionsalt.downscaler.dl

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException

object Destinations {
    private const val PREFS = "downloads"
    private const val TREE = "tree"

    fun tree(c: Context): Uri? {
        val saved = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TREE, null)?.let(Uri::parse) ?: return null
        val held = c.contentResolver.persistedUriPermissions.any { it.uri == saved && it.isWritePermission }
        return if (held) saved else null
    }

    fun remember(c: Context, uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        c.contentResolver.takePersistableUriPermission(uri, flags)
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(TREE, uri.toString()).apply()
    }

    fun clear(c: Context) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TREE).apply()
    }

    fun label(c: Context): String {
        val uri = tree(c) ?: return "Movies & Downloads / MotionSalt Downscaler"
        return runCatching { DocumentFile.fromTreeUri(c, uri)?.name }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: "Custom folder"
    }

    fun createInTree(c: Context, tree: Uri, relPath: String, mime: String): Uri {
        var folder = DocumentFile.fromTreeUri(c, tree) ?: throw IOException("Save folder is not available")
        val segments = relPath.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
        val dirs = if (segments.size > 1) segments.dropLast(1) else emptyList()
        val filename = segments.lastOrNull() ?: "output.mkv"
        for (dir in dirs) {
            folder = folder.findFile(dir)?.takeIf { it.isDirectory }
                ?: folder.createDirectory(dir)
                ?: throw IOException("Cannot create subfolder $dir in chosen folder")
        }
        return (folder.createFile(mime, filename) ?: throw IOException("Cannot create file in chosen folder")).uri
    }

    fun createFallbackAppFile(c: Context, relPath: String): Uri {
        val baseDir = File(c.getExternalFilesDir(null) ?: c.filesDir, "downloads")
        val segments = relPath.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
        val sub = if (segments.size > 1) segments.dropLast(1).joinToString("/") else ""
        val filename = segments.lastOrNull() ?: "output.mkv"
        val dir = if (sub.isNotEmpty()) File(baseDir, sub) else baseDir
        dir.mkdirs()
        var file = File(dir, filename)
        var n = 1
        while (file.exists()) {
            file = File(dir, "($n) $filename")
            n++
        }
        return Uri.fromFile(file)
    }

    fun delete(c: Context, uri: Uri) {
        runCatching {
            if (uri.scheme == "file") {
                File(uri.path!!).delete()
            } else {
                val docDeleted = runCatching { DocumentsContract.deleteDocument(c.contentResolver, uri) }.getOrDefault(false)
                if (!docDeleted) {
                    runCatching { c.contentResolver.delete(uri, null, null) }
                }
            }
        }
    }

    fun shareable(c: Context, uri: Uri): Uri =
        if (uri.scheme == "file") FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", File(uri.path!!)) else uri
}
