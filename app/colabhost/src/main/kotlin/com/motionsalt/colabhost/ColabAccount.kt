package com.motionsalt.colabhost

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * Saved Google account metadata for Colab Host.
 * Stores ONLY an opaque random ID, profile name, and user-chosen nickname.
 * Never stores emails, passwords, cookies, or OAuth tokens.
 */
data class ColabAccount(
    val id: String,
    val nickname: String,
    val profileName: String,
    val createdAtMs: Long,
    val lastUsedAtMs: Long,
)

class ColabAccountStore(
    private val prefs: SharedPreferences,
    private val profileEngine: ColabProfileEngine,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context, profileEngine: ColabProfileEngine = ColabProfileEngine(context)) : this(
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        profileEngine,
    )

    private val lock = Any()

    fun listAccounts(): List<ColabAccount> = synchronized(lock) { listAccountsLocked() }

    private fun listAccountsLocked(): List<ColabAccount> {
        val raw = prefs.getString(KEY_ACCOUNTS, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<ColabAccount>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").takeIf { it.isNotBlank() } ?: continue
            val nick = o.optString("nickname").takeIf { it.isNotBlank() } ?: "Account ${out.size + 1}"
            val prof = o.optString("profileName").takeIf { it.isNotBlank() } ?: profileNameFor(id)
            out += ColabAccount(
                id = id,
                nickname = nick,
                profileName = prof,
                createdAtMs = o.optLong("createdAtMs", 0L),
                lastUsedAtMs = o.optLong("lastUsedAtMs", 0L),
            )
        }
        return out.sortedByDescending { it.lastUsedAtMs }
    }

    fun getAccount(id: String): ColabAccount? = listAccounts().firstOrNull { it.id == id }

    fun createDraft(nickname: String): ColabAccount {
        val draft = synchronized(lock) {
            val existing = listAccountsLocked()
            val now = clock()
            val id = UUID.randomUUID().toString().replace("-", "").take(16)
            val cleanNick = sanitizeNickname(nickname, existing.size + 1)
            ColabAccount(
                id = id,
                nickname = cleanNick,
                profileName = profileNameFor(id),
                createdAtMs = now,
                lastUsedAtMs = now,
            )
        }
        profileEngine.ensureProfile(draft.profileName)
        return draft
    }

    fun commitDraft(draft: ColabAccount): ColabAccount {
        val saved = synchronized(lock) {
            val existing = listAccountsLocked()
            val now = clock()
            val idx = existing.indexOfFirst { it.id == draft.id }
            val updated = draft.copy(lastUsedAtMs = now)
            if (idx >= 0) {
                val mutable = existing.toMutableList()
                mutable[idx] = updated
                saveLocked(mutable)
            } else {
                saveLocked(existing + updated)
            }
            updated
        }
        profileEngine.ensureProfile(saved.profileName)
        return saved
    }

    fun discardDraft(draft: ColabAccount) {
        val existsInStore = synchronized(lock) {
            listAccountsLocked().any { it.id == draft.id }
        }
        if (!existsInStore) {
            profileEngine.deleteProfile(draft.profileName)
        }
    }

    fun addAccount(nickname: String): ColabAccount {
        val account = synchronized(lock) {
            val existing = listAccountsLocked()
            val now = clock()
            val id = UUID.randomUUID().toString().replace("-", "").take(16)
            val cleanNick = sanitizeNickname(nickname, existing.size + 1)
            val created = ColabAccount(
                id = id,
                nickname = cleanNick,
                profileName = profileNameFor(id),
                createdAtMs = now,
                lastUsedAtMs = now,
            )
            saveLocked(existing + created)
            created
        }
        profileEngine.ensureProfile(account.profileName)
        return account
    }

    fun renameAccount(id: String, newNickname: String): ColabAccount? = synchronized(lock) {
        val list = listAccountsLocked()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = list[idx].copy(nickname = sanitizeNickname(newNickname, idx + 1))
        val mutable = list.toMutableList()
        mutable[idx] = updated
        saveLocked(mutable)
        updated
    }

    fun markUsed(id: String): ColabAccount? = synchronized(lock) {
        val list = listAccountsLocked()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = list[idx].copy(lastUsedAtMs = clock())
        val mutable = list.toMutableList()
        mutable[idx] = updated
        saveLocked(mutable)
        updated
    }

    fun removeAccount(id: String): Boolean {
        val target = synchronized(lock) {
            val list = listAccountsLocked()
            val found = list.firstOrNull { it.id == id } ?: return false
            saveLocked(list.filterNot { it.id == id })
            found
        }
        profileEngine.deleteProfile(target.profileName)
        return true
    }

    fun removeAllAccounts() {
        val list = synchronized(lock) {
            val existing = listAccountsLocked()
            prefs.edit().remove(KEY_ACCOUNTS).commit()
            existing
        }
        profileEngine.deleteAllProfiles(list.map { it.profileName })
    }

    private fun saveLocked(list: List<ColabAccount>) {
        val arr = JSONArray()
        for (a in list) {
            arr.put(
                JSONObject()
                    .put("id", a.id)
                    .put("nickname", a.nickname)
                    .put("profileName", a.profileName)
                    .put("createdAtMs", a.createdAtMs)
                    .put("lastUsedAtMs", a.lastUsedAtMs),
            )
        }
        prefs.edit().putString(KEY_ACCOUNTS, arr.toString()).commit()
    }

    companion object {
        const val PREFS_NAME = "msd_colab_accounts"
        private const val KEY_ACCOUNTS = "accounts_v1"

        fun profileNameFor(id: String): String = "msd_profile_${id.filter { it.isLetterOrDigit() }.take(24)}"

        fun sanitizeNickname(raw: String, indexFallback: Int): String {
            val cleaned = raw.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(40)
            return cleaned.ifBlank { "Account $indexFallback" }
        }
    }
}
