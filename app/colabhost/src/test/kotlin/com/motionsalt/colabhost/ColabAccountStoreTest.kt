package com.motionsalt.colabhost

import android.content.Context
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ColabAccountStoreTest {
    private class FakeProfileBackend : ProfileBackend {
        val created = linkedSetOf<String>()
        val deleted = mutableListOf<String>()
        val applied = mutableListOf<String>()
        val purgedKeepSets = mutableListOf<Set<String>>()
        var fallbackClearedCount = 0

        override fun isMultiProfileSupported(): Boolean = true
        override fun ensureProfile(profileName: String): Boolean {
            created += profileName
            return true
        }
        override fun applyProfile(webView: WebView, profileName: String): Boolean {
            created += profileName
            applied += profileName
            return true
        }
        override fun deleteProfile(profileName: String): Boolean {
            created.remove(profileName)
            deleted += profileName
            return true
        }
        override fun clearFallbackStorage() {
            fallbackClearedCount++
        }
        override fun purgeUnownedProfiles(keepProfileNames: Set<String>) {
            purgedKeepSets += keepProfileNames
            created.removeAll { it.startsWith("msd_profile_") && it !in keepProfileNames }
        }
    }

    private lateinit var ctx: Context
    private lateinit var backend: FakeProfileBackend
    private lateinit var engine: ColabProfileEngine
    private lateinit var store: ColabAccountStore
    private var nowMs = 1_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.getSharedPreferences(ColabAccountStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        backend = FakeProfileBackend()
        engine = ColabProfileEngine(backend)
        store = ColabAccountStore(
            ctx.getSharedPreferences(ColabAccountStore.PREFS_NAME, Context.MODE_PRIVATE),
            engine,
            clock = { nowMs },
        )
    }

    @Test
    fun addRenameUseRemoveAndWipeAll() {
        nowMs = 100L
        val a1 = store.addAccount("  Personal \n")
        nowMs = 200L
        val a2 = store.addAccount("")

        assertEquals("Personal", a1.nickname)
        assertEquals("Account 2", a2.nickname)
        assertTrue(a1.profileName != a2.profileName)
        assertTrue(a1.profileName in backend.created)
        assertTrue(a2.profileName in backend.created)

        // Most recently used appears first
        assertEquals(listOf(a2.id, a1.id), store.listAccounts().map { it.id })

        val renamed = store.renameAccount(a1.id, "Backup GPU")
        assertNotNull(renamed)
        assertEquals("Backup GPU", renamed!!.nickname)

        nowMs = 300L
        store.markUsed(a1.id)
        assertEquals(listOf(a1.id, a2.id), store.listAccounts().map { it.id })

        // Verify raw prefs never contain cookies, passwords, or emails
        val raw = ctx.getSharedPreferences(ColabAccountStore.PREFS_NAME, Context.MODE_PRIVATE).all.toString()
        assertFalse(raw.contains("@"))
        assertFalse(raw.contains("cookie", ignoreCase = true))
        assertFalse(raw.contains("password", ignoreCase = true))

        assertTrue(store.removeAccount(a1.id))
        assertNull(store.getAccount(a1.id))
        assertTrue(a1.profileName in backend.deleted)
        assertFalse(a1.profileName in backend.created)

        store.removeAllAccounts()
        assertTrue(store.listAccounts().isEmpty())
        assertTrue(a2.profileName in backend.deleted)
        assertEquals(1, backend.fallbackClearedCount)
    }

    @Test
    fun purgeUnownedProfilesRemovesOrphansAndKeepsActiveAccounts() {
        val active = store.addAccount("Active")
        val orphan = "msd_profile_orphaned123"
        backend.ensureProfile(orphan)

        engine.purgeUnownedProfiles(store.listAccounts().map { it.profileName }.toSet())

        assertTrue(active.profileName in backend.created)
        assertFalse(orphan in backend.created)
        assertEquals(setOf(active.profileName), backend.purgedKeepSets.last())
    }
}
