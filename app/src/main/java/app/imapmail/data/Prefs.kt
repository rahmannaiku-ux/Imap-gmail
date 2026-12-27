package app.imapmail.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject

/**
 * Accounts and settings live in Keystore-backed encrypted preferences.
 * Sync bookkeeping (last seen UID, unread counts for the widget) lives in plain preferences.
 */
class Prefs private constructor(ctx: Context) {

    private val secure: SharedPreferences? = try {
        val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            ctx,
            "account_secure",
            key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    } catch (e: Exception) {
        null
    }

    private val plain: SharedPreferences = ctx.getSharedPreferences("sync_state", Context.MODE_PRIVATE)

    // ----------------------------------------------------------------- accounts

    @Synchronized
    fun loadAccounts(): List<Account> {
        val p = secure ?: return emptyList()
        val json = p.getString("accounts", null)
        if (json != null) {
            return try {
                val arr = JSONArray(json)
                (0 until arr.length()).map { accountFrom(arr.getJSONObject(it)) }
            } catch (e: Exception) {
                // Keep a copy, so that a later save cannot destroy the only record of the accounts.
                p.edit().putString("accounts_unreadable", json).apply()
                emptyList()
            }
        }
        // Migrate the single account saved by version 1.
        val email = p.getString("email", null) ?: return emptyList()
        val password = p.getString("password", null) ?: return emptyList()
        val migrated = Account(
            id = java.util.UUID.randomUUID().toString(),
            email = email,
            password = password,
            imapHost = p.getString("imapHost", "") ?: "",
            imapPort = p.getInt("imapPort", 993),
            smtpHost = p.getString("smtpHost", "") ?: "",
            smtpPort = p.getInt("smtpPort", 465),
        )
        saveAccounts(listOf(migrated))
        return listOf(migrated)
    }

    @Synchronized
    fun saveAccounts(list: List<Account>) {
        val store = checkNotNull(secure) { STORAGE_ERROR }
        val arr = JSONArray()
        list.forEach { arr.put(accountTo(it)) }
        check(store.edit().putString("accounts", arr.toString()).commit()) { STORAGE_ERROR }
    }

    private fun accountTo(a: Account) = JSONObject()
        .put("id", a.id).put("email", a.email).put("password", a.password)
        .put("imapHost", a.imapHost).put("imapPort", a.imapPort)
        .put("smtpHost", a.smtpHost).put("smtpPort", a.smtpPort)
        .put("signature", a.signature).put("notify", a.notify).put("oauth", a.oauth)

    private fun accountFrom(o: JSONObject) = Account(
        id = o.getString("id"),
        email = o.getString("email"),
        password = o.getString("password"),
        imapHost = o.getString("imapHost"),
        imapPort = o.optInt("imapPort", 993),
        smtpHost = o.getString("smtpHost"),
        smtpPort = o.optInt("smtpPort", 465),
        signature = o.optString("signature", ""),
        notify = o.optBoolean("notify", true),
        oauth = o.optBoolean("oauth", false),
    )

    // ----------------------------------------------------------------- settings

    @Synchronized
    fun loadSettings(): AppSettings {
        val json = secure?.getString("settings", null) ?: return AppSettings()
        return try {
            val o = JSONObject(json)
            val rules = o.optJSONArray("rules") ?: JSONArray()
            AppSettings(
                theme = enumOr(o.optString("theme"), ThemeMode.SYSTEM),
                appLock = o.optBoolean("appLock", false),
                undoSeconds = o.optInt("undoSeconds", 5),
                threading = o.optBoolean("threading", false),
                backgroundSync = o.optBoolean("backgroundSync", true),
                instantNotify = o.optBoolean("instantNotify", false),
                loadRemoteImages = o.optBoolean("loadRemoteImages", false),
                claudeKey = o.optString("claudeKey", ""),
                claudeModel = o.optString("claudeModel", "claude-sonnet-5-6").ifBlank { "claude-sonnet-5-6" },
                rules = (0 until rules.length()).map { ruleFrom(rules.getJSONObject(it)) },
            )
        } catch (e: Exception) {
            AppSettings()
        }
    }

    @Synchronized
    fun saveSettings(s: AppSettings) {
        val o = JSONObject()
            .put("theme", s.theme.name)
            .put("appLock", s.appLock)
            .put("undoSeconds", s.undoSeconds)
            .put("threading", s.threading)
            .put("backgroundSync", s.backgroundSync)
            .put("instantNotify", s.instantNotify)
            .put("loadRemoteImages", s.loadRemoteImages)
            .put("claudeKey", s.claudeKey)
            .put("claudeModel", s.claudeModel)
            .put("rules", JSONArray().also { arr -> s.rules.forEach { arr.put(ruleTo(it)) } })
        secure?.edit()?.putString("settings", o.toString())?.apply()
    }

    private inline fun <reified E : Enum<E>> enumOr(name: String, default: E): E =
        enumValues<E>().firstOrNull { it.name == name } ?: default

    private fun ruleTo(r: Rule) = JSONObject()
        .put("id", r.id).put("name", r.name).put("enabled", r.enabled)
        .put("accountId", r.accountId).put("field", r.field.name).put("text", r.text)
        .put("action", r.action.name).put("target", r.target)

    private fun ruleFrom(o: JSONObject) = Rule(
        id = o.getString("id"),
        name = o.optString("name", ""),
        enabled = o.optBoolean("enabled", true),
        accountId = o.optString("accountId", ""),
        field = enumOr(o.optString("field"), RuleField.FROM),
        text = o.optString("text", ""),
        action = enumOr(o.optString("action"), RuleAction.MOVE),
        target = o.optString("target", ""),
    )

    // --------------------------------------------------------------- sync state

    /** -1 means this account has never been synced. */
    fun lastUid(accountId: String): Long = plain.getLong("lastUid_$accountId", -1L)

    fun setLastUid(accountId: String, uid: Long) {
        plain.edit().putLong("lastUid_$accountId", uid).apply()
    }

    fun unread(accountId: String): Int = plain.getInt("unread_$accountId", 0)

    fun setUnread(accountId: String, n: Int) {
        plain.edit().putInt("unread_$accountId", n).apply()
    }

    fun recents(accountId: String): List<String> =
        (plain.getString("recent_$accountId", "") ?: "").split('\n').filter { it.isNotBlank() }

    fun setRecents(accountId: String, lines: List<String>) {
        plain.edit().putString("recent_$accountId", lines.joinToString("\n")).apply()
    }

    fun clearAccountState(accountId: String) {
        plain.edit()
            .remove("lastUid_$accountId").remove("unread_$accountId").remove("recent_$accountId")
            .apply()
    }

    var askedNotificationPermission: Boolean
        get() = plain.getBoolean("askedNotif", false)
        set(v) {
            plain.edit().putBoolean("askedNotif", v).apply()
        }

    /** False when Android's Keystore could not open the encrypted storage. */
    val storageAvailable: Boolean get() = secure != null

    companion object {
        const val STORAGE_ERROR = "Secure storage is unavailable, so nothing was saved. Restart the phone and try again."

        @Volatile
        private var instance: Prefs? = null

        fun get(ctx: Context): Prefs =
            instance ?: synchronized(this) {
                instance ?: Prefs(ctx.applicationContext).also { instance = it }
            }
    }
}
