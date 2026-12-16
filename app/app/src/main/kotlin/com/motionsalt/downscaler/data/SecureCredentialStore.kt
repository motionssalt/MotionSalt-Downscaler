package com.motionsalt.downscaler.data

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface KeyProvider {
    fun getOrCreateKey(): SecretKey
    fun deleteKey()
}

class AndroidKeyStoreKeyProvider(private val alias: String = "msd_github_pat_v1") : KeyProvider {
    override fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    override fun deleteKey() {
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
    }
}

/**
 * Encrypts the GitHub Personal Access Token at rest using AES-256-GCM backed by Android Keystore.
 * Never persists the raw PAT to disk or SharedPreferences, and never logs the secret.
 */
class SecureCredentialStore(
    private val prefs: SharedPreferences,
    private val keyProvider: KeyProvider = AndroidKeyStoreKeyProvider(),
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        AndroidKeyStoreKeyProvider(),
    )

    @Synchronized
    fun savePat(pat: String) {
        val clean = pat.trim()
        require(clean.isNotBlank()) { "PAT cannot be empty" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider.getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(1 + iv.size + ciphertext.size)
        combined[0] = iv.size.toByte()
        System.arraycopy(iv, 0, combined, 1, iv.size)
        System.arraycopy(ciphertext, 0, combined, 1 + iv.size, ciphertext.size)
        prefs.edit().putString(KEY_PAT_ENC, Base64.encodeToString(combined, Base64.NO_WRAP)).apply()
    }

    @Synchronized
    fun loadPat(): String? {
        val encoded = prefs.getString(KEY_PAT_ENC, null) ?: return null
        return runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size < 2) return null
            val ivLen = combined[0].toInt() and 0xFF
            if (ivLen <= 0 || combined.size <= 1 + ivLen) return null
            val iv = combined.copyOfRange(1, 1 + ivLen)
            val ciphertext = combined.copyOfRange(1 + ivLen, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider.getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrNull()
    }

    @Synchronized
    fun hasPat(): Boolean = !loadPat().isNullOrBlank()

    @Synchronized
    fun clearPat() {
        prefs.edit().remove(KEY_PAT_ENC).apply()
        keyProvider.deleteKey()
    }

    companion object {
        private const val PREFS_NAME = "msd_secure_creds"
        private const val KEY_PAT_ENC = "gh_pat_gcm"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
