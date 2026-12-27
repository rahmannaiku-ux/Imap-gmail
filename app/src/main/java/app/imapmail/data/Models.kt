package app.imapmail.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import org.json.JSONArray
import org.json.JSONObject

// ------------------------------------------------------------------ accounts

data class Account(
    val id: String,
    val email: String,
    val password: String,
    val imapHost: String,
    val imapPort: Int = 993,
    val smtpHost: String,
    val smtpPort: Int = 465,
    val signature: String = "",
    val notify: Boolean = true,
    /** Signed in with Google: [password] then holds the OAuth refresh token. */
    val oauth: Boolean = false,
)

/** Turns a refresh token into a current access token. Set when the app starts. */
object OAuthTokens {
    @Volatile
    var provider: ((String) -> String)? = null

    /** The password to send to the mail server for this account. */
    fun secret(a: Account): String =
        if (a.oauth) checkNotNull(provider) { "Google sign-in is not set up" }(a.password) else a.password
}

enum class FolderRole { INBOX, DRAFTS, SENT, ARCHIVE, JUNK, TRASH, OTHER }

data class FolderInfo(
    val fullName: String,
    val displayName: String,
    val role: FolderRole,
)

/** Identifies one message across accounts and folders. */
data class MsgKey(val accountId: String, val folder: String, val uid: Long)

// ------------------------------------------------------------------ messages

@Entity(tableName = "headers", primaryKeys = ["accountId", "folder", "uid"])
data class MailHeader(
    val accountId: String,
    val folder: String,
    val uid: Long,
    val from: String,
    val fromAddress: String,
    val toAddrs: String,
    val subject: String,
    val dateMillis: Long,
    val seen: Boolean,
    val flagged: Boolean,
    val hasAttachment: Boolean,
) {
    val key: MsgKey get() = MsgKey(accountId, folder, uid)
    val listKey: String get() = "$accountId/$folder/$uid"
}

data class HeaderPage(
    val items: List<MailHeader>,
    val hasMore: Boolean,
    val rawCount: Int,
    val unread: Int,
)

data class AttachmentInfo(
    val index: Int,
    val name: String,
    val mime: String,
    val size: Int,
    /** Normalised Content-ID, when the part has one. Parts the HTML references by cid are inline images. */
    val contentId: String? = null,
    val isInline: Boolean = false,
)

/**
 * An inline image/resource the message HTML refers to (`cid:` or Content-Location). The bytes live in
 * the app's cache directory ([file] is relative to it), never in the database.
 */
data class InlineResource(
    val cid: String,
    val mime: String,
    val file: String,
    val size: Int,
    val location: String? = null,
)

data class MailBody(
    val header: MailHeader,
    val fromAddress: String,
    val replyToAddress: String,
    val to: List<String>,
    val cc: List<String>,
    val bcc: List<String>,
    val messageId: String?,
    val inReplyTo: String?,
    val references: String?,
    val html: String?,
    val text: String?,
    val attachments: List<AttachmentInfo>,
    val inlineResources: List<InlineResource> = emptyList(),
) {
    fun toJson(): String = JSONObject().apply {
        put("fromAddress", fromAddress)
        put("replyTo", replyToAddress)
        put("to", JSONArray(to))
        put("cc", JSONArray(cc))
        put("bcc", JSONArray(bcc))
        put("messageId", messageId ?: JSONObject.NULL)
        put("inReplyTo", inReplyTo ?: JSONObject.NULL)
        put("references", references ?: JSONObject.NULL)
        put("html", html ?: JSONObject.NULL)
        put("text", text ?: JSONObject.NULL)
        put("attachments", JSONArray().also { arr ->
            attachments.forEach {
                arr.put(
                    JSONObject().put("i", it.index).put("n", it.name).put("m", it.mime).put("s", it.size)
                        .put("c", it.contentId ?: JSONObject.NULL).put("il", it.isInline)
                )
            }
        })
        put("inline", JSONArray().also { arr ->
            inlineResources.forEach {
                arr.put(
                    JSONObject().put("c", it.cid).put("m", it.mime).put("f", it.file).put("s", it.size)
                        .put("l", it.location ?: JSONObject.NULL)
                )
            }
        })
    }.toString()

    companion object {
        fun fromJson(header: MailHeader, json: String): MailBody {
            val o = JSONObject(json)
            fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }
            fun optStr(k: String): String? = if (o.isNull(k)) null else o.getString(k)
            val atts = o.getJSONArray("attachments")
            return MailBody(
                header = header,
                fromAddress = o.optString("fromAddress"),
                replyToAddress = o.optString("replyTo"),
                to = strings(o.getJSONArray("to")),
                cc = strings(o.getJSONArray("cc")),
                bcc = o.optJSONArray("bcc")?.let { strings(it) } ?: emptyList(),
                messageId = optStr("messageId"),
                inReplyTo = optStr("inReplyTo"),
                references = optStr("references"),
                html = optStr("html"),
                text = optStr("text"),
                attachments = (0 until atts.length()).map {
                    val a = atts.getJSONObject(it)
                    AttachmentInfo(
                        a.getInt("i"), a.getString("n"), a.getString("m"), a.getInt("s"),
                        contentId = if (a.isNull("c")) null else a.optString("c").ifEmpty { null },
                        isInline = a.optBoolean("il", false),
                    )
                },
                // Absent in messages cached by older versions of the app.
                inlineResources = o.optJSONArray("inline")?.let { arr ->
                    (0 until arr.length()).map {
                        val r = arr.getJSONObject(it)
                        InlineResource(
                            cid = r.optString("c"),
                            mime = r.optString("m", "image/png"),
                            file = r.getString("f"),
                            size = r.optInt("s", 0),
                            location = if (r.isNull("l")) null else r.optString("l").ifEmpty { null },
                        )
                    }
                } ?: emptyList(),
            )
        }
    }
}

enum class MailFilter { ALL, UNREAD, FLAGGED }

// ------------------------------------------------------------------ composing

/** A file that will be attached to an outgoing message (a private copy on disk). */
data class OutAttachment(val path: String, val name: String, val mime: String, val size: Long)

data class OutgoingMessage(
    val fromEmail: String,
    val to: String,
    val cc: String,
    val bcc: String,
    val subject: String,
    val body: String,
    val inReplyTo: String?,
    val references: String?,
    val attachments: List<OutAttachment>,
    val messageId: String?,
)

data class ComposeState(
    val accountId: String = "",
    val to: String = "",
    val cc: String = "",
    val bcc: String = "",
    val showBcc: Boolean = false,
    val subject: String = "",
    val body: String = "",
    val attachments: List<OutAttachment> = emptyList(),
    val inReplyTo: String? = null,
    val references: String? = null,
    /** Message-ID of the copy of this draft stored on the server, if any. */
    val draftMessageId: String? = null,
    val savedAt: Long? = null,
) {
    val isBlank: Boolean
        get() = to.isBlank() && cc.isBlank() && bcc.isBlank() && subject.isBlank() &&
            body.isBlank() && attachments.isEmpty()
}

object AttachmentsJson {
    fun write(list: List<OutAttachment>): String = JSONArray().also { arr ->
        list.forEach {
            arr.put(JSONObject().put("p", it.path).put("n", it.name).put("m", it.mime).put("s", it.size))
        }
    }.toString()

    fun read(json: String): List<OutAttachment> {
        val arr = JSONArray(json)
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            OutAttachment(o.getString("p"), o.getString("n"), o.getString("m"), o.getLong("s"))
        }
    }
}

// ----------------------------------------------------------- local database

@Entity(tableName = "bodies", primaryKeys = ["accountId", "folder", "uid"])
data class CachedBody(
    val accountId: String,
    val folder: String,
    val uid: Long,
    val json: String,
    val cachedAt: Long,
)

object OutboxState {
    const val PENDING = "PENDING"
    const val SENDING = "SENDING"
    const val FAILED = "FAILED"
}

@Entity(tableName = "outbox")
data class OutboxItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: String,
    val toAddrs: String,
    val cc: String,
    val bcc: String,
    val subject: String,
    val body: String,
    val inReplyTo: String?,
    val refs: String?,
    val attachments: String,
    val sendAt: Long,
    val state: String,
    val error: String?,
    val draftFolder: String?,
    val draftMessageId: String?,
)

@Entity(tableName = "snoozes")
data class Snooze(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: String,
    val folder: String,
    val uid: Long,
    val until: Long,
    val from: String,
    val subject: String,
)

@Entity(tableName = "contacts")
data class Contact(
    @PrimaryKey val email: String,
    val name: String,
    val lastUsed: Long,
    val uses: Int,
)

// ------------------------------------------------------------------ settings

enum class ThemeMode { SYSTEM, LIGHT, DARK }
enum class RuleField { FROM, TO, SUBJECT }
enum class RuleAction { MOVE, MARK_READ, STAR, DELETE }

data class Rule(
    val id: String,
    val name: String = "",
    val enabled: Boolean = true,
    /** Empty means every account. */
    val accountId: String = "",
    val field: RuleField = RuleField.FROM,
    val text: String = "",
    val action: RuleAction = RuleAction.MOVE,
    /** Destination folder (full name) for MOVE rules. */
    val target: String = "",
)

data class AppSettings(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val appLock: Boolean = false,
    val undoSeconds: Int = 5,
    val threading: Boolean = false,
    val backgroundSync: Boolean = true,
    val instantNotify: Boolean = false,
    /** Load remote images and styles in HTML mail without asking. Off by default (tracking protection). */
    val loadRemoteImages: Boolean = false,
    val claudeKey: String = "",
    val claudeModel: String = "claude-sonnet-5-6",
    val rules: List<Rule> = emptyList(),
)

/** Best-guess server settings from an email address. The user can always edit them. */
object ServerGuess {
    data class Hosts(val imapHost: String, val imapPort: Int, val smtpHost: String, val smtpPort: Int)

    fun forEmail(email: String): Hosts? {
        val domain = email.substringAfter('@', "").trim().lowercase()
        if (domain.isEmpty() || !domain.contains('.')) return null
        return when {
            domain == "gmail.com" || domain == "googlemail.com" ->
                Hosts("imap.gmail.com", 993, "smtp.gmail.com", 465)
            domain in setOf("outlook.com", "hotmail.com", "live.com", "msn.com") ->
                Hosts("outlook.office365.com", 993, "smtp-mail.outlook.com", 587)
            domain.startsWith("yahoo.") ->
                Hosts("imap.mail.yahoo.com", 993, "smtp.mail.yahoo.com", 465)
            domain in setOf("icloud.com", "me.com", "mac.com") ->
                Hosts("imap.mail.me.com", 993, "smtp.mail.me.com", 587)
            domain == "zoho.com" ->
                Hosts("imap.zoho.com", 993, "smtp.zoho.com", 465)
            else -> Hosts("imap.$domain", 993, "smtp.$domain", 465)
        }
    }
}
