package app.imapmail.ui

import app.imapmail.data.tr
import android.app.Application
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.imapmail.bg.AppEvents
import app.imapmail.bg.MailSync
import app.imapmail.bg.OutboxProcessor
import app.imapmail.bg.Scheduler
import app.imapmail.bg.Snoozes
import app.imapmail.bg.UnreadWidget
import app.imapmail.data.Account
import app.imapmail.data.AiClient
import app.imapmail.data.AppDb
import app.imapmail.data.AppSettings
import app.imapmail.data.AttachmentsJson
import app.imapmail.data.CachedBody
import app.imapmail.data.ComposeState
import app.imapmail.data.Contact
import app.imapmail.data.FolderInfo
import app.imapmail.data.FolderRole
import app.imapmail.data.MailBody
import app.imapmail.data.MailFilter
import app.imapmail.data.MailHeader
import app.imapmail.data.LoginHelper
import app.imapmail.data.MailHtml
import app.imapmail.data.MessageBuilder
import app.imapmail.data.MsgKey
import app.imapmail.data.OutAttachment
import app.imapmail.data.OutboxItem
import app.imapmail.data.OutboxState
import app.imapmail.data.OutgoingMessage
import app.imapmail.data.Prefs
import app.imapmail.data.Repos
import app.imapmail.data.Rule
import app.imapmail.data.Snooze
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import javax.mail.internet.AddressException
import javax.mail.internet.InternetAddress

// --------------------------------------------------------------------- composing

internal fun MailViewModel.sigBlock(a: Account?): String =
    if (a == null || a.signature.isBlank()) "" else "\n-- \n${a.signature.trim()}"

internal fun MailViewModel.defaultAccount(): Account? {
    val s = _state.value
    return accountFor(s.activeAccountId ?: "") ?: s.accounts.firstOrNull()
}

internal fun MailViewModel.startCompose(c: ComposeState) {
    autosaveJob?.cancel()
    _state.update { it.copy(compose = c, suggestions = emptyList()) }
    if (_state.value.screen != Screen.COMPOSE) push(Screen.COMPOSE)
}

fun MailViewModel.newMail() {
    val a = defaultAccount() ?: return
    startCompose(ComposeState(accountId = a.id, body = "\n" + sigBlock(a)))
}

internal fun MailViewModel.quoted(m: MailBody): String {
    val header = "On ${formatFullDate(m.header.dateMillis)}, ${m.header.from} wrote:"
    val body = plainBody(m).trim().lines().joinToString("\n") { "> $it" }
    return "\n\n$header\n$body"
}

fun MailViewModel.reply(all: Boolean, intro: String = "") {
    val s = _state.value
    val m = s.message ?: return
    val account = accountFor(m.header.accountId) ?: defaultAccount() ?: return
    val mine = s.accounts.map { it.email.lowercase() }
    val subject = m.header.subject.let { if (it.startsWith("re:", ignoreCase = true)) it else "Re: $it" }
    val cc = if (all) {
        (m.to + m.cc).filter { addr ->
            val low = addr.lowercase()
            mine.none { low.contains(it) } && !low.contains(m.replyToAddress.lowercase())
        }
    } else {
        emptyList()
    }
    val top = if (intro.isBlank()) "\n" else intro.trim() + "\n"
    startCompose(
        ComposeState(
            accountId = account.id,
            to = m.replyToAddress,
            cc = cc.joinToString(", "),
            showBcc = false,
            subject = subject,
            body = top + sigBlock(account) + quoted(m),
            inReplyTo = m.messageId,
            references = listOfNotNull(m.references, m.messageId).joinToString(" "),
        )
    )
}

fun MailViewModel.forward() {
    val m = _state.value.message ?: return
    val account = accountFor(m.header.accountId) ?: defaultAccount() ?: return
    val subject = m.header.subject.let { if (it.startsWith("fwd:", ignoreCase = true)) it else "Fwd: $it" }
    val intro = buildString {
        append("\n").append(sigBlock(account)).append("\n\n")
        append("---------- Forwarded message ----------\n")
        append("From: ${m.header.from} <${m.fromAddress}>\n")
        append("Date: ${formatFullDate(m.header.dateMillis)}\n")
        append("Subject: ${m.header.subject}\n")
        append("To: ${m.to.joinToString(", ")}\n\n")
        append(plainBody(m))
    }
    startCompose(ComposeState(accountId = account.id, subject = subject, body = intro))
}

fun MailViewModel.updateCompose(change: (ComposeState) -> ComposeState) {
    _state.update { it.copy(compose = change(it.compose)) }
    scheduleAutosave()
}

fun MailViewModel.setComposeAccount(id: String) {
    val s = _state.value
    val old = accountFor(s.compose.accountId)
    val new = accountFor(id) ?: return
    if (old?.id == new.id) return
    updateCompose { c ->
        val oldSig = sigBlock(old)
        val body = if (oldSig.isNotEmpty() && c.body.contains(oldSig)) {
            c.body.replace(oldSig, sigBlock(new))
        } else {
            c.body
        }
        // A server draft belongs to the old account, so start a fresh one.
        c.copy(accountId = id, body = body, draftMessageId = null)
    }
}

fun MailViewModel.suggest(token: String) {
    suggestJob?.cancel()
    val q = token.trim()
    if (q.length < 2) {
        _state.update { it.copy(suggestions = emptyList()) }
        return
    }
    suggestJob = viewModelScope.launch {
        val list = dao.suggest(q)
        _state.update { it.copy(suggestions = list) }
    }
}

fun MailViewModel.clearSuggestions() = _state.update { it.copy(suggestions = emptyList()) }

// ---- attachments

internal fun MailViewModel.safeName(name: String): String =
    name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").ifBlank { "file" }

internal fun MailViewModel.newOutboxDir(): File = File(ctx.filesDir, "outbox/${UUID.randomUUID()}").also { it.mkdirs() }

fun MailViewModel.addAttachments(uris: List<Uri>) {
    if (uris.isEmpty()) return
    op {
        val resolver = ctx.contentResolver
        val added = withContext(Dispatchers.IO) {
            val dir = newOutboxDir()
            uris.mapIndexedNotNull { i, uri ->
                var name = "file-${i + 1}"
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0)?.let { name = it }
                }
                val mime = resolver.getType(uri)
                    ?: MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                    ?: "application/octet-stream"
                val file = File(dir, "${i + 1}-${safeName(name)}")
                resolver.openInputStream(uri)?.use { input -> file.outputStream().use { input.copyTo(it) } }
                    ?: return@mapIndexedNotNull null
                OutAttachment(file.absolutePath, name, mime, file.length())
            }
        }
        val total = _state.value.compose.attachments.sumOf { it.size } + added.sumOf { it.size }
        if (total > MAX_ATTACHMENT_BYTES) {
            added.forEach { OutboxProcessor.cleanup(it.path) }
            toast("Attachments are limited to 20 MB in total")
        } else {
            updateCompose { it.copy(attachments = it.attachments + added) }
        }
    }
}

fun MailViewModel.removeAttachment(a: OutAttachment) {
    OutboxProcessor.cleanup(a.path)
    updateCompose { it.copy(attachments = it.attachments.filterNot { x -> x.path == a.path }) }
}

// ---- drafts

internal fun MailViewModel.scheduleAutosave() {
    autosaveJob?.cancel()
    autosaveJob = viewModelScope.launch {
        delay(AUTOSAVE_MS)
        saveDraft(_state.value.compose, silent = true)?.let { saved ->
            _state.update {
                if (it.screen == Screen.COMPOSE) {
                    it.copy(compose = it.compose.copy(draftMessageId = saved.draftMessageId, savedAt = saved.savedAt))
                } else {
                    it
                }
            }
        }
    }
}

internal fun MailViewModel.isEffectivelyBlank(c: ComposeState): Boolean {
    val sig = sigBlock(accountFor(c.accountId))
    val bodyOnlySignature = c.body.trim() == sig.trim()
    return c.to.isBlank() && c.cc.isBlank() && c.bcc.isBlank() && c.subject.isBlank() &&
        c.attachments.isEmpty() && (c.body.isBlank() || bodyOnlySignature)
}

internal fun MailViewModel.toOutgoing(c: ComposeState, account: Account, messageId: String?) = OutgoingMessage(
    fromEmail = account.email,
    to = c.to,
    cc = c.cc,
    bcc = c.bcc,
    subject = c.subject,
    body = c.body,
    inReplyTo = c.inReplyTo,
    references = c.references,
    attachments = c.attachments,
    messageId = messageId,
)

/** Stores the draft on the server. Returns the compose state with the new draft id, or null on failure. */
internal suspend fun MailViewModel.saveDraft(c: ComposeState, silent: Boolean): ComposeState? {
    if (isEffectivelyBlank(c)) return null
    val account = accountFor(c.accountId) ?: return null
    val drafts = folderOf(account.id, FolderRole.DRAFTS)
    if (drafts == null) {
        if (!silent) toast("Draft not saved: no Drafts folder found")
        return null
    }
    val newId = MessageBuilder.newMessageId(account.email)
    return try {
        Repos.get(account).saveDraft(toOutgoing(c, account, newId), drafts, c.draftMessageId)
        c.copy(draftMessageId = newId, savedAt = System.currentTimeMillis())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!silent) toast("Couldn't save the draft: ${friendly(e)}")
        null
    }
}

internal fun MailViewModel.leaveCompose() {
    autosaveJob?.cancel()
    val c = _state.value.compose
    pop { it.copy(compose = ComposeState(), suggestions = emptyList()) }
    if (isEffectivelyBlank(c)) {
        c.attachments.forEach { OutboxProcessor.cleanup(it.path) }
        return
    }
    viewModelScope.launch {
        val saved = saveDraft(c, silent = false)
        if (saved != null) toast(tr("Draft saved"))
        // The attachment copies are now inside the stored draft; reopening it downloads them again.
        if (saved != null) c.attachments.forEach { OutboxProcessor.cleanup(it.path) }
    }
}

fun MailViewModel.discardDraft() {
    autosaveJob?.cancel()
    val c = _state.value.compose
    pop { it.copy(compose = ComposeState(), suggestions = emptyList()) }
    c.attachments.forEach { OutboxProcessor.cleanup(it.path) }
    val account = accountFor(c.accountId)
    val drafts = account?.let { folderOf(it.id, FolderRole.DRAFTS) }
    val id = c.draftMessageId
    if (account != null && drafts != null && id != null) {
        op { Repos.get(account).deleteDraft(drafts, id) }
    }
    toast(tr("Draft discarded"))
}

internal fun MailViewModel.openDraft(h: MailHeader) {
    val account = accountFor(h.accountId) ?: return
    viewModelScope.launch {
        _state.update { it.copy(listLoading = true) }
        try {
            val repo = Repos.get(account)
            val m = repo.loadMessage(h.folder, h.uid)
            val dir = newOutboxDir()
            val files = mutableListOf<OutAttachment>()
            for (a in m.attachments) {
                var usedName = a.name
                var usedMime = a.mime
                val file = File(dir, "${a.index}-${safeName(a.name)}")
                repo.streamAttachment(h.folder, h.uid, a.index) { n, mime ->
                    usedName = n
                    usedMime = mime
                    file.outputStream()
                }
                files += OutAttachment(file.absolutePath, usedName, usedMime, file.length())
            }
            val c = ComposeState(
                accountId = account.id,
                to = m.to.joinToString(", "),
                cc = m.cc.joinToString(", "),
                bcc = m.bcc.joinToString(", "),
                showBcc = m.bcc.isNotEmpty(),
                subject = if (m.header.subject == tr("(no subject)")) "" else m.header.subject,
                body = plainBody(m),
                attachments = files,
                inReplyTo = m.inReplyTo,
                references = m.references,
                draftMessageId = m.messageId,
            )
            _state.update { it.copy(listLoading = false) }
            startCompose(c)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(listLoading = false, toast = friendly(e)) }
        }
    }
}

// ---- sending

internal fun MailViewModel.validRecipients(raw: String): Boolean = try {
    InternetAddress.parse(raw, true)
    true
} catch (e: AddressException) {
    false
}

/** Queues the message. With [sendAt] null it goes out after the undo delay; otherwise at that time. */
fun MailViewModel.send(sendAt: Long? = null) {
    val s = _state.value
    val c = s.compose
    if (c.to.isBlank()) {
        toast(tr("Add at least one recipient"))
        return
    }
    if (!validRecipients(c.to) || (c.cc.isNotBlank() && !validRecipients(c.cc)) ||
        (c.bcc.isNotBlank() && !validRecipients(c.bcc))
    ) {
        toast(tr("Check the recipient addresses"))
        return
    }
    val account = accountFor(c.accountId) ?: return
    val undoMs = s.settings.undoSeconds * 1000L
    val at = sendAt ?: (System.currentTimeMillis() + undoMs)
    autosaveJob?.cancel()
    viewModelScope.launch {
        val id = dao.insertOutbox(
            OutboxItem(
                accountId = account.id,
                toAddrs = c.to, cc = c.cc, bcc = c.bcc,
                subject = c.subject, body = c.body,
                inReplyTo = c.inReplyTo, refs = c.references,
                attachments = AttachmentsJson.write(c.attachments),
                sendAt = at, state = OutboxState.PENDING, error = null,
                draftFolder = folderOf(account.id, FolderRole.DRAFTS),
                draftMessageId = c.draftMessageId,
            )
        )
        val showUndo = sendAt == null && undoMs > 0
        pop {
            it.copy(
                compose = ComposeState(),
                suggestions = emptyList(),
                undo = if (showUndo) UndoInfo(id, tr("Sending…"), UndoKind.SEND) else it.undo,
                toast = if (sendAt != null) "Scheduled for ${formatFullDate(at)}" else it.toast,
            )
        }
        Scheduler.rescheduleOutbox(ctx)
        delay(maxOf(0L, at - System.currentTimeMillis()))
        _state.update {
            val u = it.undo
            if (u != null && u.kind == UndoKind.SEND && u.id == id) it.copy(undo = null) else it
        }
        OutboxProcessor.processDue(ctx)
    }
}

/** Takes a queued message back out of the outbox and reopens it for editing. */
fun MailViewModel.editQueued(id: Long) {
    viewModelScope.launch {
        val item = dao.outbox(id) ?: return@launch
        if (item.state == OutboxState.SENDING) {
            toast("This message is being sent")
            return@launch
        }
        dao.deleteOutbox(id)
        Scheduler.rescheduleOutbox(ctx)
        val c = ComposeState(
            accountId = item.accountId,
            to = item.toAddrs, cc = item.cc, bcc = item.bcc, showBcc = item.bcc.isNotBlank(),
            subject = item.subject, body = item.body,
            attachments = runCatching { AttachmentsJson.read(item.attachments) }.getOrDefault(emptyList()),
            inReplyTo = item.inReplyTo, references = item.refs,
            draftMessageId = item.draftMessageId,
        )
        _state.update { it.copy(undo = null) }
        if (_state.value.screen == Screen.COMPOSE) {
            _state.update { it.copy(compose = c) }
        } else {
            startCompose(c)
        }
    }
}

fun MailViewModel.retryQueued(id: Long) {
    viewModelScope.launch {
        dao.requeueOutbox(id, System.currentTimeMillis())
        OutboxProcessor.processDue(ctx)
    }
}

fun MailViewModel.deleteQueued(id: Long) {
    viewModelScope.launch {
        val item = dao.outbox(id) ?: return@launch
        if (item.state == OutboxState.SENDING) return@launch
        dao.deleteOutbox(id)
        runCatching { AttachmentsJson.read(item.attachments).forEach { OutboxProcessor.cleanup(it.path) } }
        Scheduler.rescheduleOutbox(ctx)
    }
}
