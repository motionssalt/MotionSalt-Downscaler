package com.motionsalt.downscaler.dl

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import com.motionsalt.core.dl.DlSink
import com.motionsalt.core.dl.FileSink
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

/** Random-access writes into a Storage Access Framework document. */
class SafSink(private val context: Context, private val uri: Uri) : DlSink {
    private val pfd: ParcelFileDescriptor =
        context.contentResolver.openFileDescriptor(uri, "rw") ?: throw IOException("cannot open the save file")
    private val out = FileOutputStream(pfd.fileDescriptor)
    private val channel = out.channel

    private fun truncate(size: Long) {
        try { Os.ftruncate(pfd.fileDescriptor, size) } catch (e: android.system.ErrnoException) { throw IOException("cannot resize", e) }
    }

    override fun preallocate(size: Long) { if (length() != size) truncate(size) }
    override fun length(): Long = channel.size()
    override fun writeAt(pos: Long, buf: ByteArray, off: Int, len: Int) {
        val bytes = ByteBuffer.wrap(buf, off, len)
        var p = pos
        while (bytes.hasRemaining()) p += channel.write(bytes, p)
    }
    override fun force() = channel.force(true)
    override fun truncateToZero() = truncate(0)
    override fun openRead(): InputStream =
        context.contentResolver.openInputStream(uri) ?: throw IOException("cannot read back the saved file")
    override fun close() { runCatching { out.close() }; runCatching { pfd.close() } }
}

object Destinations {
    private const val PREFS = "downloads"
    private const val TREE = "tree"

    fun tree(c: Context): Uri? {
        val saved = c.getSharedPreferences(PREFS, 0).getString(TREE, null)?.let(Uri::parse) ?: return null
        val held = c.contentResolver.persistedUriPermissions.any { it.uri == saved && it.isWritePermission }
        return if (held) saved else null
    }

    fun hasLostTree(c: Context) = c.getSharedPreferences(PREFS, 0).contains(TREE) && tree(c) == null

    fun remember(c: Context, uri: Uri) {
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        c.contentResolver.takePersistableUriPermission(uri, flags)
        c.getSharedPreferences(PREFS, 0).edit().putString(TREE, uri.toString()).apply()
    }

    private fun segments(relPath: String) = relPath.split('/').filter { it.isNotBlank() && it != "." && it != ".." }

    /** Creates the destination for [relPath] under the chosen folder, or in app storage if none was chosen. */
    fun create(c: Context, relPath: String): Uri {
        val parts = segments(relPath).ifEmpty { listOf("download.bin") }
        val tree = tree(c)
        if (tree == null) {
            if (hasLostTree(c)) throw IOException("Permission for the save folder was lost. Choose the folder again.")
            val dir = File(c.getExternalFilesDir(null) ?: c.filesDir, "downloads")
            var file = parts.fold(dir) { acc, p -> File(acc, p) }
            var n = 1
            while (file.exists()) file = File(file.parentFile, "($n) ${parts.last()}").also { n++ }
            file.parentFile?.mkdirs()
            file.createNewFile()
            return Uri.fromFile(file)
        }
        var folder = DocumentFile.fromTreeUri(c, tree) ?: throw IOException("Save folder is not available")
        for (p in parts.dropLast(1)) {
            folder = folder.findFile(p)?.takeIf { it.isDirectory } ?: folder.createDirectory(p) ?: throw IOException("Cannot create folder")
        }
        return (folder.createFile("application/octet-stream", parts.last()) ?: throw IOException("Cannot create file")).uri
    }

    fun exists(c: Context, uri: Uri): Boolean =
        if (uri.scheme == "file") File(uri.path!!).exists()
        else runCatching { DocumentFile.fromSingleUri(c, uri)?.exists() == true }.getOrDefault(false)

    fun sink(c: Context, uri: Uri): DlSink = if (uri.scheme == "file") FileSink(File(uri.path!!)) else SafSink(c, uri)

    fun delete(c: Context, uri: Uri) {
        runCatching { if (uri.scheme == "file") File(uri.path!!).delete() else DocumentsContract.deleteDocument(c.contentResolver, uri) }
    }

    /** A URI another app may open. */
    fun shareable(c: Context, uri: Uri): Uri =
        if (uri.scheme == "file") FileProvider.getUriForFile(c, "${c.packageName}.fileprovider", File(uri.path!!)) else uri
}
