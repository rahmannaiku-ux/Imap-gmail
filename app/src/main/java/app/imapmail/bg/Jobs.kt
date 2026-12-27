package app.imapmail.bg

import android.content.Context
import app.imapmail.data.Account
import app.imapmail.data.AppDb
import app.imapmail.data.AttachmentsJson
import app.imapmail.data.FolderRole
import app.imapmail.data.MailFilter
import app.imapmail.data.MailHeader
import app.imapmail.data.MessageBuilder
import app.imapmail.data.OutboxState
import app.imapmail.data.OutgoingMessage
import app.imapmail.data.Prefs
import app.imapmail.data.Repos
import app.imapmail.data.RuleEngine
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import javax.mail.internet.InternetAddress

/** One-way channel for messages that background code wants the foreground UI to show as a toast. */
object AppEvents {
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
}

object MailSync {

    private const val INBOX = "INBOX"

    /**
     * Looks for mail that arrived since the last check, applies the user's rules to it and, when
     * [notify] is true, posts a notification for what is left. The first check for an account only
     * records where the mailbox stands, so installing the app never floods the user with alerts.
     */
    suspend fun check(ctx: Context, account: Account, notify: Boolean = true) {
        val prefs = Prefs.get(ctx)
        val repo = Repos.get(account)
        val last = prefs.lastUid(account.id)
        if (last < 0) {
            prefs.setLastUid(account.id, repo.maxUid(INBOX))
            refreshWidgetData(ctx, account)
            return
        }
        val fresh = repo.newMessagesSince(INBOX, last)
        if (fresh.items.isNotEmpty()) {
            val rules = prefs.loadSettings().rules
            val toNotify = mutableListOf<MailHeader>()
            for (h in fresh.items) {
                val handled = runCatching { RuleEngine.apply(repo, rules, h) }.getOrDefault(false)
                if (!handled && !h.seen) toNotify += h
            }
            if (notify && account.notify) Notifier.newMail(ctx, account, toNotify)
        }
        prefs.setLastUid(account.id, maxOf(last, fresh.maxUid))
        refreshWidgetData(ctx, account)
    }

    /** Runs the rules over the newest messages already in the Inbox. Returns how many were changed. */
    suspend fun applyRulesToInbox(ctx: Context, account: Account): Int {
        val rules = Prefs.get(ctx).loadSettings().rules
        if (rules.none { it.enabled }) return 0
        val repo = Repos.get(account)
        val page = repo.loadHeaders(INBOX, 0, 300, "", MailFilter.ALL)
        var changed = 0
        for (h in page.items) {
            if (RuleEngine.apply(repo, rules, h)) changed++
        }
        refreshWidgetData(ctx, account)
        return changed
    }

    suspend fun refreshWidgetData(ctx: Context, account: Account) {
        runCatching {
            val prefs = Prefs.get(ctx)
            val page = Repos.get(account).loadHeaders(INBOX, 0, 3, "", MailFilter.UNREAD)
            prefs.setUnread(account.id, page.unread)
            prefs.setRecents(account.id, page.items.map { "${it.from}: ${it.subject}" })
            UnreadWidget.update(ctx)
        }
    }
}

object OutboxProcessor {
    private val lock = Mutex()

    /** True while a send is in progress in this process. */
    val isBusy: Boolean get() = lock.isLocked

    /** Sends every queued message whose time has come. Safe to call from several places at once. */
    suspend fun processDue(ctx: Context) = lock.withLock {
        val dao = AppDb.get(ctx).dao()
        val prefs = Prefs.get(ctx)
        for (item in dao.dueOutbox(System.currentTimeMillis())) {
            if (dao.claimOutbox(item.id) == 0) continue
            val account = prefs.loadAccounts().firstOrNull { it.id == item.accountId }
            if (account == null) {
                dao.setOutboxState(item.id, OutboxState.FAILED, "This account was removed")
                continue
            }
            val attachments = runCatching { AttachmentsJson.read(item.attachments) }.getOrDefault(emptyList())
            try {
                val repo = Repos.get(account)
                val msg = OutgoingMessage(
                    fromEmail = account.email,
                    to = item.toAddrs,
                    cc = item.cc,
                    bcc = item.bcc,
                    subject = item.subject,
                    body = item.body,
                    inReplyTo = item.inReplyTo,
                    references = item.refs,
                    attachments = attachments,
                    messageId = MessageBuilder.newMessageId(account.email),
                )
                repo.send(msg, runCatching { repo.folderByRole(FolderRole.SENT) }.getOrNull())
                dao.deleteOutbox(item.id)
                if (item.draftFolder != null && item.draftMessageId != null) {
                    runCatching { repo.deleteDraft(item.draftFolder, item.draftMessageId) }
                }
                attachments.forEach { runCatching { cleanup(it.path) } }
                rememberRecipients(dao, item.toAddrs + "," + item.cc + "," + item.bcc)
                AppEvents.messages.tryEmit("Message sent")
            } catch (e: Exception) {
                val reason = e.message?.lineSequence()?.firstOrNull()?.take(200) ?: "Couldn't send"
                dao.setOutboxState(item.id, OutboxState.FAILED, reason)
                Notifier.simple(
                    ctx, 2000 + item.id.toInt(), "Couldn't send message",
                    "${item.subject.ifBlank { "(no subject)" }}: $reason",
                )
                AppEvents.messages.tryEmit("Couldn't send \"${item.subject.ifBlank { "(no subject)" }}\"")
            }
        }
        Scheduler.rescheduleOutbox(ctx)
    }

    private suspend fun rememberRecipients(dao: app.imapmail.data.MailDao, raw: String) {
        runCatching {
            InternetAddress.parse(raw, false).forEach { dao.bumpContact(it.address.orEmpty(), it.personal.orEmpty(), 3) }
        }
    }

    /** Deletes an attachment copy and its folder when that folder is empty. */
    fun cleanup(path: String) {
        val f = File(path)
        f.delete()
        f.parentFile?.takeIf { it.list().isNullOrEmpty() }?.delete()
    }
}

object Snoozes {
    /** Brings back every snoozed message whose time has come: marks it unread and notifies. */
    suspend fun wakeDue(ctx: Context) {
        val dao = AppDb.get(ctx).dao()
        val accounts = Prefs.get(ctx).loadAccounts()
        for (s in dao.dueSnoozes(System.currentTimeMillis())) {
            val account = accounts.firstOrNull { it.id == s.accountId }
            if (account != null) {
                runCatching { Repos.get(account).setSeen(s.folder, listOf(s.uid), false) }
                Notifier.simple(ctx, 3000 + s.id.toInt(), "Snoozed message is back", "${s.from}: ${s.subject}")
            }
            dao.deleteSnooze(s.id)
        }
        Scheduler.rescheduleSnooze(ctx)
    }
}
