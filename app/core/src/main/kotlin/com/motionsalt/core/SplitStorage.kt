package com.motionsalt.core

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.json.JSONObject

data class SplitPart(
    val name: String,
    val size: Long,
    val sha256: String,
)

data class SplitManifest(
    val originalName: String,
    val originalSize: Long,
    val originalSha256: String,
    val partSize: Long,
    val parts: List<SplitPart>,
    val instructions: String? = null,
) {
    companion object {
        private val shaRegex = Regex("^[a-fA-F0-9]{64}$")

        fun fromJson(json: JSONObject): SplitManifest {
            val origName = json.optString("original_name").trim()
            if (origName.isBlank()) throw IllegalArgumentException("Manifest missing original_name.")
            if (!json.has("original_size")) throw IllegalArgumentException("Manifest missing original_size.")
            val origSize = json.optLong("original_size", -1L)
            if (origSize < 0L) throw IllegalArgumentException("Invalid manifest original_size.")
            val origSha = json.optString("original_sha256").trim().lowercase()
            if (!shaRegex.matches(origSha)) throw IllegalArgumentException("Invalid manifest original_sha256.")
            val arr = json.optJSONArray("parts")
                ?: throw IllegalArgumentException("Manifest missing parts list.")
            val parts = mutableListOf<SplitPart>()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: throw IllegalArgumentException("Invalid part entry at index $i.")
                val pName = p.optString("name").trim()
                val expectedName = "$origName.part${String.format("%03d", i + 1)}"
                if (pName != expectedName) {
                    throw IllegalArgumentException("Manifest parts not ordered/contiguous: expected $expectedName, got $pName.")
                }
                val pSize = p.optLong("size", -1L)
                if (pSize <= 0L) throw IllegalArgumentException("Invalid part size for $pName.")
                val pSha = p.optString("sha256").trim().lowercase()
                if (!shaRegex.matches(pSha)) throw IllegalArgumentException("Invalid SHA-256 for $pName.")
                parts += SplitPart(pName, pSize, pSha)
            }
            if (parts.sumOf { it.size } != origSize) {
                throw IllegalArgumentException("Manifest part sizes do not equal original_size.")
            }
            return SplitManifest(
                originalName = origName,
                originalSize = origSize,
                originalSha256 = origSha,
                partSize = json.optLong("part_size", 0L),
                parts = parts,
                instructions = json.optString("instructions").takeIf { it.isNotBlank() },
            )
        }
    }
}

data class SplitPackage(
    val baseName: String,
    val displayName: String,
    val manifestAsset: ReleaseAsset?,
    val partAssets: List<ReleaseAsset>,
    val missingParts: List<String>,
    val totalBytes: Long,
    val savePath: String = displayName,
) {
    val isComplete: Boolean get() = manifestAsset != null && missingParts.isEmpty() && partAssets.isNotEmpty()
}

object SplitStorage {
    fun sha256HexOfFile(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    /** Used during split download resume: skip re-downloading a part if already cached and hash-verified. */
    fun isPartAlreadyVerified(file: File, expectedSize: Long, expectedSha256: String): Boolean {
        if (!file.isFile || file.length() != expectedSize) return false
        return sha256HexOfFile(file).equals(expectedSha256, ignoreCase = true)
    }

    /**
     * Verify all parts exist and match their SHA-256, concatenate in order, verify final SHA-256,
     * atomically move into [destFile], and remove part files when [removeParts] is true.
     */
    fun reassembleParts(
        manifest: SplitManifest,
        partDir: File,
        destFile: File,
        removeParts: Boolean = true,
    ): File {
        val missing = manifest.parts.map { it.name }.filter { !File(partDir, it).isFile }
        if (missing.isNotEmpty()) {
            throw IOException("Missing split part(s): ${missing.joinToString(", ")}")
        }
        for (part in manifest.parts) {
            val f = File(partDir, part.name)
            if (f.length() != part.size) {
                throw IOException("Split part size mismatch for ${part.name} (expected ${part.size}, got ${f.length()}).")
            }
            val actualSha = sha256HexOfFile(f)
            if (!actualSha.equals(part.sha256, ignoreCase = true)) {
                throw IOException("Split part checksum mismatch for ${part.name}.")
            }
        }
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        val md = MessageDigest.getInstance("SHA-256")
        var totalWritten = 0L
        try {
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                for (part in manifest.parts) {
                    File(partDir, part.name).inputStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            md.update(buf, 0, n)
                            totalWritten += n
                        }
                    }
                }
            }
            if (totalWritten != manifest.originalSize) {
                throw IOException("Reassembled size mismatch (expected ${manifest.originalSize}, got $totalWritten).")
            }
            val wholeSha = md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (!wholeSha.equals(manifest.originalSha256, ignoreCase = true)) {
                throw IOException("Reassembled file SHA-256 mismatch.")
            }
            if (destFile.exists()) destFile.delete()
            if (!tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
        if (removeParts) {
            for (part in manifest.parts) {
                File(partDir, part.name).delete()
            }
        }
        return destFile
    }
}
