package com.motionsalt.downscaler

import android.content.Context
import com.motionsalt.core.DownloadBackend
import com.motionsalt.core.OutputFileEntry
import com.motionsalt.core.OutputSelectionState
import com.motionsalt.core.Redaction
import com.motionsalt.core.resolveBackendAvailability
import com.motionsalt.downscaler.data.AppPrefs
import com.motionsalt.downscaler.data.KeyProvider
import com.motionsalt.downscaler.data.SecureCredentialStore
import com.motionsalt.downscaler.dl.Downloads
import com.motionsalt.downscaler.dl.Packaging
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GitHubSecurityAndStoreTest {
    private class InMemoryAesKeyProvider : KeyProvider {
        private var key: SecretKey? = null

        override fun getOrCreateKey(): SecretKey {
            key?.let { return it }
            val gen = KeyGenerator.getInstance("AES")
            gen.init(256)
            return gen.generateKey().also { key = it }
        }

        override fun deleteKey() {
            key = null
        }
    }

    @Test
    fun `PAT is encrypted at rest via AES-GCM and wiped on disconnect`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val prefs = ctx.getSharedPreferences("test_creds", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val kp = InMemoryAesKeyProvider()
        val store = SecureCredentialStore(prefs, kp)
        val pat = "github_pat_FAKE_AES_GCM_TEST_TOKEN_987654321"
        store.savePat(pat)

        val rawStored = prefs.getString("gh_pat_gcm", null)
        assertNotNull(rawStored)
        assertFalse("Raw PAT must never appear in SharedPreferences", rawStored!!.contains("FAKE_AES_GCM"))
        assertEquals(pat, store.loadPat())
        assertTrue(store.hasPat())

        store.clearPat()
        assertFalse(store.hasPat())
        assertNull(store.loadPat())
    }

    @Test
    fun `enqueueSelectedFiles queues only selected individual outputs`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        Downloads.store(ctx).all().forEach { Downloads.store(ctx).remove(it.id) }

        val f1 = OutputFileEntry("Season 1/ep1.mkv", "ep1.mkv", 1024L, sha256 = "a".repeat(64))
        val f2 = OutputFileEntry("Season 1/ep2.mkv", "ep2.mkv", 2048L, sha256 = "b".repeat(64))
        val sel = OutputSelectionState().withFiles(listOf(f1, f2)).selectAll().toggle("Season 1/ep2.mkv")
        val count = Packaging.enqueueSelectedFiles(ctx, "job_x", sel.selectedFiles)
        assertEquals(1, count)
        val recs = Downloads.store(ctx).all()
        assertEquals(1, recs.size)
        assertEquals("ep1.mkv", recs.first().name)
        assertEquals("Season 1/ep1.mkv", recs.first().relPath)
        assertEquals("job_x", recs.first().jobId)
    }

    @Test
    fun `prefs persist chosen download backend and never silently switch when disconnected`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val p = AppPrefs(ctx)
        p.downloadBackend = DownloadBackend.Colab
        assertEquals(DownloadBackend.Colab, p.downloadBackend)
        p.downloadBackend = DownloadBackend.GitHubActions
        assertEquals(DownloadBackend.GitHubActions, AppPrefs(ctx).downloadBackend)

        val blocked = resolveBackendAvailability(DownloadBackend.GitHubActions, githubConnected = false)
        assertEquals(DownloadBackend.GitHubActions, blocked.preferred)
        assertNull(blocked.readyBackend)
        assertTrue(blocked.requiresExplicitSwitch)
        assertFalse(blocked.githubSelectable)
        assertNotNull(blocked.message)

        val fallbackColab = resolveBackendAvailability(DownloadBackend.Colab, githubConnected = false)
        assertEquals(DownloadBackend.Colab, fallbackColab.readyBackend)
        assertFalse(fallbackColab.requiresExplicitSwitch)
    }

    @Test
    fun `redaction scrubs PAT from error strings`() {
        val fake = "github_pat_FAKE_LEAK_GUARD_1234567890"
        val cleaned = Redaction.redactSecrets("Authorization failed using $fake on repo", listOf(fake))
        assertFalse(cleaned.contains("FAKE_LEAK_GUARD"))
    }
}
