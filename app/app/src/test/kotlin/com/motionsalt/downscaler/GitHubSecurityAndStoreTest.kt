package com.motionsalt.downscaler

import android.content.Context
import com.motionsalt.core.ActionsConnection
import com.motionsalt.core.CompressionMode
import com.motionsalt.core.JobConfig
import com.motionsalt.core.JobRecord
import com.motionsalt.core.OutputFileEntry
import com.motionsalt.core.OutputSelectionState
import com.motionsalt.core.Redaction
import com.motionsalt.core.StoreSecretState
import com.motionsalt.downscaler.data.AppPrefs
import com.motionsalt.downscaler.data.KeyProvider
import com.motionsalt.downscaler.data.SecureCredentialStore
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
    fun `output selection tracks chosen files and byte totals`() {
        val f1 = OutputFileEntry("Season 1/ep1.mkv", "ep1.mkv", 1024L, sha256 = "a".repeat(64))
        val f2 = OutputFileEntry("Season 1/ep2.mkv", "ep2.mkv", 2048L, sha256 = "b".repeat(64))
        val sel = OutputSelectionState().withFiles(listOf(f1, f2)).selectAll().toggle("Season 1/ep2.mkv")
        assertEquals(1, sel.selectedCount)
        assertEquals(1024L, sel.selectedBytes)
        assertEquals("ep1.mkv", sel.selectedFiles.first().filename)
    }

    @Test
    fun `app prefs persist connection, job config and job cache`() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val p = AppPrefs(ctx)
        p.sp.edit().clear().commit()

        val conn = ActionsConnection(
            username = "motionssalt",
            processorOwner = "motionssalt",
            storageOwner = "motionssalt",
            storeSecretState = StoreSecretState.Configured,
        )
        p.connection = conn
        assertEquals(conn.username, AppPrefs(ctx).connection?.username)
        assertEquals(StoreSecretState.Configured, AppPrefs(ctx).connection?.storeSecretState)

        val cfg = JobConfig(mode = CompressionMode.Balanced, targetHeight = 480, packageZip = true)
        p.jobConfig = cfg
        assertEquals(cfg, AppPrefs(ctx).jobConfig)

        val job = JobRecord(jobId = "job_123", title = "Demo", runId = 99L, runStatus = "in_progress")
        p.saveJobsCache(listOf(job))
        val loaded = AppPrefs(ctx).loadJobsCache()
        assertEquals(1, loaded.size)
        assertEquals("job_123", loaded[0].jobId)
        assertEquals(99L, loaded[0].runId)
    }

    @Test
    fun `redaction scrubs PAT from error strings`() {
        val fake = "github_pat_FAKE_LEAK_GUARD_1234567890"
        val cleaned = Redaction.redactSecrets("Authorization failed using $fake on repo", listOf(fake))
        assertFalse(cleaned.contains("FAKE_LEAK_GUARD"))
    }
}
