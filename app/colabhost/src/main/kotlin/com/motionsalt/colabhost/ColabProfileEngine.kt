package com.motionsalt.colabhost

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewDatabase
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Manages isolated browser profiles using AndroidX WebKit ProfileStore (MULTI_PROFILE).
 * Never reads, copies, logs, or exports cookies or credentials.
 */
interface ProfileBackend {
    fun isMultiProfileSupported(): Boolean
    fun ensureProfile(profileName: String): Boolean
    fun applyProfile(webView: WebView, profileName: String): Boolean
    fun deleteProfile(profileName: String): Boolean
    fun clearFallbackStorage()
    fun purgeUnownedProfiles(keepProfileNames: Set<String>) {}
}

class WebKitProfileBackend(
    private val context: Context,
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        ColabAccountStore.PREFS_NAME,
        Context.MODE_PRIVATE,
    ),
) : ProfileBackend {
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun isMultiProfileSupported(): Boolean =
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }.getOrDefault(false)

    override fun ensureProfile(profileName: String): Boolean {
        if (!isMultiProfileSupported()) return false
        removePendingDelete(profileName)
        return runCatching {
            runOnMainThread {
                ProfileStore.getInstance().getOrCreateProfile(profileName)
                true
            }
        }.onFailure { t ->
            Log.w(TAG, "ensureProfile($profileName) failed: ${t.javaClass.simpleName}: ${t.message}")
        }.getOrDefault(false)
    }

    override fun applyProfile(webView: WebView, profileName: String): Boolean {
        if (!isMultiProfileSupported()) {
            runOnMainThread {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(webView, true)
            }
            return false
        }
        removePendingDelete(profileName)
        return runCatching {
            runOnMainThread {
                val store = ProfileStore.getInstance()
                store.getOrCreateProfile(profileName)
                WebViewCompat.setProfile(webView, profileName)
                val profile = WebViewCompat.getProfile(webView)
                profile.cookieManager.setAcceptCookie(true)
                profile.cookieManager.setAcceptThirdPartyCookies(webView, true)
                true
            }
        }.onFailure { t ->
            Log.w(TAG, "applyProfile($profileName) failed: ${t.javaClass.simpleName}: ${t.message}")
        }.getOrDefault(false)
    }

    override fun deleteProfile(profileName: String): Boolean {
        if (!isMultiProfileSupported()) {
            clearFallbackStorage()
            return true
        }
        return runCatching {
            runOnMainThread {
                val store = ProfileStore.getInstance()
                val dataWiped = wipeProfileData(store, profileName)
                val deletedNow = tryDeleteProfile(store, profileName)
                if (deletedNow || store.getProfile(profileName) == null) {
                    removePendingDelete(profileName)
                    return@runOnMainThread true
                }
                // Chromium AwBrowserContextStore keeps entry->instance non-null for the process lifetime once
                // a profile is opened in-process, rejecting deleteProfile() as in-use until the next cold start.
                // Cookies and WebStorage are already wiped above; queue directory deletion for next startup.
                addPendingDelete(profileName)
                for (delayMs in longArrayOf(50L, 250L)) {
                    mainHandler.postDelayed({
                        if (tryDeleteProfile(store, profileName)) {
                            removePendingDelete(profileName)
                        }
                    }, delayMs)
                }
                dataWiped
            }
        }.onFailure { t ->
            Log.w(TAG, "deleteProfile($profileName) failed: ${t.javaClass.simpleName}: ${t.message}")
        }.getOrDefault(false)
    }

    override fun purgeUnownedProfiles(keepProfileNames: Set<String>) {
        if (!isMultiProfileSupported()) return
        runCatching {
            runOnMainThread {
                val store = ProfileStore.getInstance()
                val candidates = linkedSetOf<String>()
                candidates += getPendingDeletes()
                runCatching { store.getAllProfileNames() }.getOrDefault(emptyList())
                    .filter { it.startsWith(PROFILE_PREFIX) && it !in keepProfileNames }
                    .forEach { candidates += it }
                for (name in candidates) {
                    if (name in keepProfileNames) continue
                    wipeProfileData(store, name)
                    if (tryDeleteProfile(store, name) ||
                        !runCatching { store.getAllProfileNames() }.getOrDefault(emptyList()).contains(name)
                    ) {
                        removePendingDelete(name)
                    } else {
                        addPendingDelete(name)
                    }
                }
            }
        }.onFailure { t ->
            Log.w(TAG, "purgeUnownedProfiles failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun wipeProfileData(store: ProfileStore, profileName: String): Boolean {
        return runCatching {
            val profile = store.getProfile(profileName) ?: return false
            val cm = profile.cookieManager
            cm.removeAllCookies {
                cm.flush()
                Log.i(TAG, "wipeProfileData($profileName) cookiesCleared=true")
            }
            cm.flush()
            profile.webStorage.deleteAllData()
            true
        }.onFailure { t ->
            Log.w(TAG, "wipeProfileData($profileName) failed: ${t.javaClass.simpleName}: ${t.message}")
        }.getOrDefault(false)
    }

    private fun tryDeleteProfile(store: ProfileStore, profileName: String): Boolean {
        return try {
            val ok = store.deleteProfile(profileName)
            Log.i(TAG, "deleteProfile($profileName) -> $ok")
            ok
        } catch (t: Throwable) {
            Log.w(TAG, "deleteProfile($profileName) deferred: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun <T> runOnMainThread(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return block()
        }
        val latch = CountDownLatch(1)
        var outcome: Result<T>? = null
        check(mainHandler.post {
            outcome = runCatching(block)
            latch.countDown()
        }) { "Main looper unavailable" }
        check(latch.await(10, TimeUnit.SECONDS)) { "Timed out waiting for main looper" }
        return outcome!!.getOrThrow()
    }

    private fun getPendingDeletes(): Set<String> =
        prefs.getStringSet(KEY_PENDING_DELETES, emptySet())?.toSet() ?: emptySet()

    private fun addPendingDelete(profileName: String) {
        val next = getPendingDeletes().toMutableSet().apply { add(profileName) }
        prefs.edit().putStringSet(KEY_PENDING_DELETES, next).commit()
    }

    private fun removePendingDelete(profileName: String) {
        val cur = getPendingDeletes()
        if (profileName in cur) {
            val next = cur.toMutableSet().apply { remove(profileName) }
            prefs.edit().putStringSet(KEY_PENDING_DELETES, next).commit()
        }
    }

    override fun clearFallbackStorage() {
        runCatching {
            runOnMainThread {
                runCatching {
                    val cm = CookieManager.getInstance()
                    cm.removeAllCookies { cm.flush() }
                    cm.flush()
                }
                runCatching { WebStorage.getInstance().deleteAllData() }
                runCatching { WebViewDatabase.getInstance(context).clearHttpAuthUsernamePassword() }
            }
        }
    }

    companion object {
        private const val TAG = "ColabProfileEngine"
        private const val PROFILE_PREFIX = "msd_profile_"
        private const val KEY_PENDING_DELETES = "pending_delete_profiles_v1"
    }
}

class ColabProfileEngine(
    private val backend: ProfileBackend,
) {
    constructor(context: Context) : this(WebKitProfileBackend(context.applicationContext))

    fun isMultiProfileSupported(): Boolean = backend.isMultiProfileSupported()
    fun ensureProfile(profileName: String): Boolean = backend.ensureProfile(profileName)
    fun applyProfile(webView: WebView, profileName: String): Boolean = backend.applyProfile(webView, profileName)
    fun deleteProfile(profileName: String): Boolean = backend.deleteProfile(profileName)
    fun deleteAllProfiles(profileNames: List<String>) {
        profileNames.forEach { backend.deleteProfile(it) }
        backend.clearFallbackStorage()
    }
    fun clearFallbackStorage() = backend.clearFallbackStorage()
    fun purgeUnownedProfiles(keepProfileNames: Set<String>) = backend.purgeUnownedProfiles(keepProfileNames)
}
