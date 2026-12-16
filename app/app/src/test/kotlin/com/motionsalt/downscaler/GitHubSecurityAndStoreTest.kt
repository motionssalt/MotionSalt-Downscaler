package com.motionsalt.downscaler

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.motionsalt.core.DownloadBackend
import com.motionsalt.core.OutputFileEntry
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

@RunWith(RobolectricTestRunner::class)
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
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("test_creds", Context.MODE_PRIVATE)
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
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Downloads.store(ctx).all().forEach { Downloads.store(ctx).remove(it.id) }
        val f1 = OutputFileEntry("Season 1/ep1.mkv", "ep1.mkv", 1024L, sha256 = "a".repeat(64))
        val count = Packaging.enqueueSelectedFiles(ctx, "job_x", listOf(f1))
        assertEquals(1, count)
        val recs = Downloads.store(ctx).all()
        assertEquals(1, recs.size)
        assertEquals("ep1.mkv", recs.first().name)
        assertEquals("Season 1/ep1.mkv", recs.first().relPath)
        assertEquals("job_x", recs.first().jobId)
    }

    @Test
    fun `prefs persist chosen download backend`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val p = AppPrefs(ctx)
        assertEquals(DownloadBackend.Colab, p.downloadBackend)
        p.downloadBackend = DownloadBackend.GitHubActions
        assertEquals(DownloadBackend.GitHubActions, AppPrefs(ctx).downloadBackend)
    }
}
