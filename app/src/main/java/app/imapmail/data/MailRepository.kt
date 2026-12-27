package app.imapmail.data

import com.sun.mail.imap.IMAPFolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.util.Properties
import javax.mail.Address
import javax.mail.Authenticator
import javax.mail.FetchProfile
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.FolderClosedException
import javax.mail.Message
import javax.mail.MessagingException
import javax.mail.Part
import javax.mail.PasswordAuthentication
import javax.mail.Session
import javax.mail.Store
import javax.mail.StoreClosedException
import javax.mail.Transport
import javax.mail.UIDFolder
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeUtility
import javax.mail.search.AndTerm
import javax.mail.search.BodyTerm
import javax.mail.search.FlagTerm
import javax.mail.search.FromStringTerm
import javax.mail.search.HeaderTerm
import javax.mail.search.OrTerm
import javax.mail.search.RecipientStringTerm
import javax.mail.search.SearchTerm
import javax.mail.search.SubjectTerm

data class NewMail(val maxUid: Long, val items: List<MailHeader>)

/**
 * All IMAP/SMTP work for one account lives here. Every call runs on Dispatchers.IO and is
 * serialised with a mutex, because a single IMAP connection must not be used concurrently.
 * Folders are opened per call and closed afterwards, which keeps state simple and robust.
 */
class MailRepository(val account: Account) {

    private val mutex = Mutex()
    private var store: Store? = null
    private var folderCache: List<FolderInfo>? = null

    // ---------------------------------------------------------------- connection

    private fun ensureStore(): Store {
        val current = store
        if (current != null && current.isConnected) return current
        val fresh = newStore(account)
        store = fresh
        return fresh
    }

    private fun resetStore() {
        try {
            store?.close()
        } catch (_: Exception) {
        }
        store = null
    }

    private fun isConnectionError(e: Exception): Boolean =
        e is StoreClosedException || e is FolderClosedException || e is IllegalStateException ||
            (e is MessagingException && e.cause is java.io.IOException)

    /** Runs [block] on the IO dispatcher. Read-only calls retry once on a dropped connection. */
    private suspend fun <T> io(retry: Boolean = true, block: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                block()
            } catch (e: Exception) {
                if (retry && isConnectionError(e)) {
                    resetStore()
                    block()
                } else {
                    throw e
                }
            }
        }
    }

    private fun <T> inFolder(name: String, write: Boolean = true, block: (IMAPFolder) -> T): T {
        val folder = ensureStore().getFolder(name) as IMAPFolder
        folder.open(if (write) Folder.READ_WRITE else Folder.READ_ONLY)
        try {
            return block(folder)
        } finally {
            try {
                folder.close(false)
            } catch (_: Exception) {
            }
        }
    }

    suspend fun connect() = io {
        resetStore()
        ensureStore()
        Unit
    }

    suspend fun disconnect() = io(retry = false) { resetStore() }

    /** Closes the connection without waiting for in-flight work; used when the account's settings change. */
    fun closeNow() = resetStore()

    // ------------------------------------------------------------------- folders

    suspend fun listFolders(): List<FolderInfo> = io {
        val all = ensureStore().defaultFolder.list("*")
        val result = all.filter { (it.type and Folder.HOLDS_MESSAGES) != 0 }
            .map { f ->
                val attrs = try {
                    (f as IMAPFolder).attributes.map { it.lowercase() }
                } catch (_: Exception) {
                    emptyList()
                }
                val lower = f.fullName.lowercase()
                val role = when {
                    f.fullName.equals("INBOX", ignoreCase = true) -> FolderRole.INBOX
                    "\\sent" in attrs || lower.contains("sent") -> FolderRole.SENT
                    "\\drafts" in attrs || lower.contains("draft") -> FolderRole.DRAFTS
                    "\\trash" in attrs || lower.contains("trash") || lower.endsWith("bin") ||
                        lower.contains("deleted") -> FolderRole.TRASH
                    "\\junk" in attrs || lower.contains("junk") || lower.contains("spam") -> FolderRole.JUNK
                    "\\archive" in attrs || "\\all" in attrs || lower.contains("archive") -> FolderRole.ARCHIVE
                    else -> FolderRole.OTHER
                }
                FolderInfo(
                    fullName = f.fullName,
                    displayName = if (role == FolderRole.INBOX) "Inbox" else f.name,
                    role = role,
                )
            }
            .sortedWith(compareBy<FolderInfo>({ it.role.ordinal }, { it.displayName.lowercase() }))
        folderCache = result
        result
    }

    /** Cached folder list, fetched on first use. */
    suspend fun folders(): List<FolderInfo> = folderCache ?: listFolders()

    suspend fun folderByRole(role: FolderRole): String? =
        folders().firstOrNull { it.role == role }?.fullName

    // ------------------------------------------------------------------- listing

    private fun buildTerm(query: String, filter: MailFilter, searchBody: Boolean): SearchTerm? {
        val terms = mutableListOf<SearchTerm>()
        val q = query.trim()
        if (q.isNotEmpty()) {
            val any = mutableListOf<SearchTerm>(
                SubjectTerm(q),
                FromStringTerm(q),
                RecipientStringTerm(Message.RecipientType.TO, q),
            )
            if (searchBody) any += BodyTerm(q)
            terms += OrTerm(any.toTypedArray())
        }
        when (filter) {
            MailFilter.UNREAD -> terms += FlagTerm(Flags(Flags.Flag.SEEN), false)
            MailFilter.FLAGGED -> terms += FlagTerm(Flags(Flags.Flag.FLAGGED), true)
            MailFilter.ALL -> Unit
        }
        return when (terms.size) {
            0 -> null
            1 -> terms[0]
            else -> AndTerm(terms.toTypedArray())
        }
    }

    private fun envelopeProfile() = FetchProfile().apply {
        add(FetchProfile.Item.ENVELOPE)
        add(FetchProfile.Item.FLAGS)
        add(FetchProfile.Item.CONTENT_INFO)
        add(UIDFolder.FetchProfileItem.UID)
    }

    suspend fun loadHeaders(
        folder: String,
        offset: Int,
        pageSize: Int,
        query: String,
        filter: MailFilter,
        searchBody: Boolean = false,
    ): HeaderPage = io {
        inFolder(folder, write = false) { f ->
            val term = buildTerm(query, filter, searchBody)
            val total: Int
            val slice: Array<Message>
            if (term == null) {
                total = f.messageCount
                val end = total - offset
                slice = if (end < 1) emptyArray() else f.getMessages(maxOf(1, end - pageSize + 1), end)
            } else {
                val found = f.search(term)
                total = found.size
                val end = total - offset
                slice = if (end < 1) emptyArray() else found.copyOfRange(maxOf(0, end - pageSize), end)
            }
            if (slice.isNotEmpty()) f.fetch(slice, envelopeProfile())
            val items = slice.reversed().map { toHeader(f, folder, it) }
            val unread = if (offset == 0) runCatching { f.unreadMessageCount }.getOrDefault(0) else 0
            HeaderPage(
                items = items,
                hasMore = total - offset - slice.size > 0,
                rawCount = slice.size,
                unread = unread,
            )
        }
    }

    private fun displayName(a: Address?): String {
        val ia = a as? InternetAddress ?: return a?.toString() ?: ""
        val personal = ia.personal
        return if (!personal.isNullOrBlank()) personal else ia.address ?: ""
    }

    private fun fullAddress(a: Address): String {
        val ia = a as? InternetAddress ?: return a.toString()
        val personal = ia.personal
        return if (personal.isNullOrBlank()) ia.address ?: "" else "$personal <${ia.address}>"
    }

    private fun toHeader(f: IMAPFolder, folder: String, m: Message): MailHeader {
        val from = runCatching { m.from?.firstOrNull() }.getOrNull()
        val to = runCatching {
            m.getRecipients(Message.RecipientType.TO)
                ?.joinToString(", ") { (it as? InternetAddress)?.address ?: it.toString() }
        }.getOrNull().orEmpty()
        return MailHeader(
            accountId = account.id,
            folder = folder,
            uid = f.getUID(m),
            from = displayName(from).ifBlank { "(unknown sender)" },
            fromAddress = (from as? InternetAddress)?.address.orEmpty(),
            toAddrs = to,
            subject = runCatching { m.subject }.getOrNull().orEmpty().ifBlank { "(no subject)" },
            dateMillis = runCatching { (m.sentDate ?: m.receivedDate)?.time }.getOrNull() ?: 0L,
            seen = m.isSet(Flags.Flag.SEEN),
            flagged = m.isSet(Flags.Flag.FLAGGED),
            hasAttachment = runCatching { m.isMimeType("multipart/mixed") }.getOrDefault(false),
        )
    }

    suspend fun maxUid(folder: String): Long = io {
        inFolder(folder, write = false) { f -> f.uidNext - 1 }
    }

    /** Messages that arrived after [lastUid]. */
    suspend fun newMessagesSince(folder: String, lastUid: Long): NewMail = io {
        inFolder(folder, write = false) { f ->
            val max = f.uidNext - 1
            if (max <= lastUid) return@inFolder NewMail(maxOf(max, lastUid), emptyList())
            val msgs = f.getMessagesByUID(lastUid + 1, UIDFolder.LASTUID).filterNotNull().toTypedArray()
            if (msgs.isNotEmpty()) f.fetch(msgs, envelopeProfile())
            val items = msgs.map { toHeader(f, folder, it) }.filter { it.uid > lastUid }
            NewMail(max, items)
        }
    }

    // ------------------------------------------------------------------- reading

    private fun mimeOf(part: Part): String =
        runCatching { part.contentType.substringBefore(';').trim().lowercase() }
            .getOrDefault("application/octet-stream")

    private fun nameOf(part: Part, fallbackIndex: Int): String {
        val raw = runCatching { part.fileName }.getOrNull()
        val decoded = raw?.let { runCatching { MimeUtility.decodeText(it) }.getOrDefault(it) }
        if (!decoded.isNullOrBlank()) return decoded
        return if (part.isMimeType("message/rfc822")) "message.eml" else "attachment-$fallbackIndex"
    }

    /**
     * Loads and interprets one message. When [inlineCacheDir] is given, inline images that the HTML
     * references (cid: / Content-Location) are written under it so the message view can draw them; the
     * database only ever stores their relative file names.
     */
    suspend fun loadMessage(folder: String, uid: Long, inlineCacheDir: File? = null): MailBody = io {
        inFolder(folder) { f ->
            val m = f.getMessageByUID(uid) ?: throw MessagingException("This message no longer exists")
            f.fetch(arrayOf(m), envelopeProfile())

            val parsed = MailParser.parse(m)
            // Same enumeration streamAttachment() uses, so indexes stay valid for cached messages.
            val parts = MailParser.attachmentParts(m)
            val attachments = parts.mapIndexed { i, p ->
                AttachmentInfo(
                    index = i,
                    name = nameOf(p, i + 1),
                    mime = mimeOf(p),
                    size = runCatching { p.size }.getOrDefault(-1),
                    contentId = MailParser.contentId(p),
                    isInline = MailParser.isInlineDisposition(p),
                )
            }
            val inline = if (inlineCacheDir != null && parsed.html != null) {
                val key = MailParser.cacheKey(account.id, folder, uid)
                runCatching {
                    MailParser.materialize(parsed, parsed.html, File(inlineCacheDir, key), key)
                        .also { MailParser.trimCache(inlineCacheDir) }
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }

            if (!m.isSet(Flags.Flag.SEEN)) m.setFlag(Flags.Flag.SEEN, true)

            val from = runCatching { m.from?.firstOrNull() }.getOrNull()
            val replyTo = runCatching { m.replyTo?.firstOrNull() }.getOrNull() ?: from
            fun addrs(type: Message.RecipientType): List<String> =
                runCatching { m.getRecipients(type)?.map { fullAddress(it) } }.getOrNull().orEmpty()

            MailBody(
                header = toHeader(f, folder, m).copy(seen = true),
                fromAddress = (from as? InternetAddress)?.address ?: from?.toString().orEmpty(),
                replyToAddress = (replyTo as? InternetAddress)?.address ?: replyTo?.toString().orEmpty(),
                to = addrs(Message.RecipientType.TO),
                cc = addrs(Message.RecipientType.CC),
                bcc = addrs(Message.RecipientType.BCC),
                messageId = (m as? MimeMessage)?.messageID,
                inReplyTo = runCatching { (m as? MimeMessage)?.getHeader("In-Reply-To", " ") }.getOrNull(),
                references = runCatching { (m as? MimeMessage)?.getHeader("References", " ") }.getOrNull(),
                html = parsed.html,
                text = parsed.text,
                attachments = attachments,
                inlineResources = inline,
            )
        }
    }

    /**
     * Streams one attachment into the stream returned by [sink], so large files never sit in memory.
     * [sink] receives the attachment's name and MIME type. Returns the name that was used.
     */
    suspend fun streamAttachment(
        folder: String,
        uid: Long,
        index: Int,
        sink: (name: String, mime: String) -> OutputStream,
    ): String = io {
        inFolder(folder, write = false) { f ->
            val m = f.getMessageByUID(uid) ?: throw MessagingException("This message no longer exists")
            val parts = MailParser.attachmentParts(m)
            val p = parts.getOrNull(index) ?: throw MessagingException("Attachment not found")
            val name = nameOf(p, index + 1)
            sink(name, mimeOf(p)).use { out ->
                if (p.isMimeType("message/rfc822")) p.writeTo(out) else p.inputStream.use { it.copyTo(out) }
            }
            name
        }
    }

    // ----------------------------------------------------------------- organising

    private fun messagesFor(f: IMAPFolder, uids: List<Long>): Array<Message> =
        f.getMessagesByUID(uids.toLongArray()).filterNotNull().toTypedArray()

    suspend fun setSeen(folder: String, uids: List<Long>, seen: Boolean) = io {
        inFolder(folder) { f -> f.setFlags(messagesFor(f, uids), Flags(Flags.Flag.SEEN), seen) }
    }

    suspend fun setFlagged(folder: String, uids: List<Long>, flagged: Boolean) = io {
        inFolder(folder) { f -> f.setFlags(messagesFor(f, uids), Flags(Flags.Flag.FLAGGED), flagged) }
    }

    private fun moveInternal(from: String, uids: List<Long>, to: String) {
        inFolder(from) { f ->
            val ms = messagesFor(f, uids)
            if (ms.isEmpty()) return@inFolder
            f.copyMessages(ms, ensureStore().getFolder(to))
            f.setFlags(ms, Flags(Flags.Flag.DELETED), true)
            f.expunge(ms)
        }
    }

    suspend fun move(from: String, uids: List<Long>, to: String) = io(retry = false) {
        moveInternal(from, uids, to)
    }

    /** Moves to the Trash folder when there is one (and we're not already in it); otherwise deletes for good. */
    suspend fun delete(folder: String, uids: List<Long>) {
        val trash = folderByRole(FolderRole.TRASH)
        io(retry = false) {
            if (trash != null && trash != folder) {
                moveInternal(folder, uids, trash)
            } else {
                inFolder(folder) { f ->
                    val ms = messagesFor(f, uids)
                    f.setFlags(ms, Flags(Flags.Flag.DELETED), true)
                    f.expunge(ms)
                }
            }
        }
    }

    // ------------------------------------------------------------ drafts & sending

    private fun deleteByMessageId(f: IMAPFolder, messageId: String) {
        val found = f.search(HeaderTerm("Message-ID", messageId))
        if (found.isNotEmpty()) {
            f.setFlags(found, Flags(Flags.Flag.DELETED), true)
            f.expunge(found)
        }
    }

    /** Stores [m] in the Drafts folder, then removes the older copy identified by [replacesMessageId]. */
    suspend fun saveDraft(m: OutgoingMessage, draftsFolder: String, replacesMessageId: String?) =
        io(retry = false) {
            val msg = MessageBuilder.build(Session.getInstance(Properties()), m)
            msg.setFlag(Flags.Flag.DRAFT, true)
            msg.setFlag(Flags.Flag.SEEN, true)
            val f = ensureStore().getFolder(draftsFolder) as IMAPFolder
            f.open(Folder.READ_WRITE)
            try {
                f.appendMessages(arrayOf<Message>(msg))
                if (replacesMessageId != null) deleteByMessageId(f, replacesMessageId)
            } finally {
                try {
                    f.close(false)
                } catch (_: Exception) {
                }
            }
        }

    suspend fun deleteDraft(draftsFolder: String, messageId: String) = io(retry = false) {
        inFolder(draftsFolder) { f -> deleteByMessageId(f, messageId) }
    }

    private fun smtpSession(): Session {
        val a = account
        val props = Properties().apply {
            put("mail.smtp.host", a.smtpHost)
            put("mail.smtp.port", a.smtpPort.toString())
            put("mail.smtp.auth", "true")
            if (a.oauth) put("mail.smtp.auth.mechanisms", "XOAUTH2")
            // Refuse a certificate that was issued for a different server.
            put("mail.smtp.ssl.checkserveridentity", "true")
            put("mail.smtp.connectiontimeout", "15000")
            put("mail.smtp.timeout", "60000")
            put("mail.smtp.writetimeout", "60000")
            if (a.smtpPort == 465) {
                put("mail.smtp.ssl.enable", "true")
            } else {
                put("mail.smtp.starttls.enable", "true")
                put("mail.smtp.starttls.required", "true")
            }
        }
        return Session.getInstance(props, object : Authenticator() {
            override fun getPasswordAuthentication() = PasswordAuthentication(a.email, OAuthTokens.secret(a))
        })
    }

    /** Providers that file sent mail into Sent themselves; appending would create duplicates. */
    private fun serverSavesSent(): Boolean {
        val h = account.smtpHost.lowercase()
        return h.contains("gmail") || h.contains("office365") || h.contains("outlook")
    }

    suspend fun send(m: OutgoingMessage, sentFolder: String?) = io(retry = false) {
        val msg = MessageBuilder.build(smtpSession(), m)
        Transport.send(msg)
        if (sentFolder != null && !serverSavesSent()) {
            runCatching {
                val f = ensureStore().getFolder(sentFolder)
                f.open(Folder.READ_WRITE)
                try {
                    msg.setFlag(Flags.Flag.SEEN, true)
                    f.appendMessages(arrayOf<Message>(msg))
                } finally {
                    f.close(false)
                }
            }
        }
    }

    companion object {
        fun imapProps(a: Account, idle: Boolean = false) = Properties().apply {
            put("mail.store.protocol", "imaps")
            put("mail.imaps.host", a.imapHost)
            if (a.oauth) put("mail.imaps.auth.mechanisms", "XOAUTH2")
            put("mail.imaps.port", a.imapPort.toString())
            put("mail.imaps.ssl.enable", "true")
            put("mail.imaps.ssl.checkserveridentity", "true")
            put("mail.imaps.connectiontimeout", "15000")
            // A read timeout would kill a connection that is waiting in IDLE.
            if (!idle) {
                put("mail.imaps.timeout", "30000")
                put("mail.imaps.writetimeout", "30000")
            }
            // Reading a body must not mark it as read; we set \Seen explicitly.
            put("mail.imaps.peek", "true")
        }

        fun newStore(a: Account, idle: Boolean = false): Store {
            val s = Session.getInstance(imapProps(a, idle)).getStore("imaps")
            s.connect(a.imapHost, a.imapPort, a.email, OAuthTokens.secret(a))
            return s
        }
    }
}

/** One repository (and one IMAP connection) per account, shared by the UI and background jobs. */
object Repos {
    private val map = HashMap<String, MailRepository>()

    @Synchronized
    fun get(account: Account): MailRepository {
        val existing = map[account.id]
        if (existing != null && existing.account == account) return existing
        existing?.let { runCatching { it.closeNow() } }
        val fresh = MailRepository(account)
        map[account.id] = fresh
        return fresh
    }

    @Synchronized
    fun forget(accountId: String) {
        map.remove(accountId)?.let { runCatching { it.closeNow() } }
    }
}
