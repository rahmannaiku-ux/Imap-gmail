package app.imapmail.ui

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

// ------------------------------------------------------------------------ Claude

internal fun MailViewModel.plainBody(m: MailBody): String =
    m.text ?: m.html?.let { MailHtml.toPlainText(it) } ?: ""

internal fun MailViewModel.emailForAi(m: MailBody, limit: Int): String = buildString {
    append("From: ${m.header.from} <${m.fromAddress}>\n")
    append("To: ${m.to.joinToString(", ")}\n")
    append("Date: ${formatFullDate(m.header.dateMillis)}\n")
    append("Subject: ${m.header.subject}\n\n")
    append(plainBody(m).trim().take(limit))
}

internal fun MailViewModel.aiKey(): String? {
    val k = _state.value.settings.claudeKey
    if (k.isBlank()) {
        toast("Add your Claude API key in Settings first")
        return null
    }
    return k
}

internal fun MailViewModel.runAi(title: String, block: suspend (key: String, model: String) -> String) {
    val key = aiKey() ?: return
    val model = _state.value.settings.claudeModel
    aiJob?.cancel()
    _state.update { it.copy(ai = AiState(title = title, loading = true)) }
    aiJob = viewModelScope.launch {
        try {
            val text = block(key, model)
            _state.update { it.copy(ai = AiState(title = title, text = text)) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(ai = AiState(title = title, error = friendly(e))) }
        }
    }
}

fun MailViewModel.dismissAi() {
    aiJob?.cancel()
    _state.update { it.copy(ai = AiState()) }
}

fun MailViewModel.summarizeMessage() {
    val m = _state.value.message ?: return
    runAi("Summary") { key, model -> AiClient.summarize(key, model, emailForAi(m, 12_000)) }
}

fun MailViewModel.summarizeThread() {
    val headers = _state.value.thread.sortedBy { it.dateMillis }.takeLast(8)
    if (headers.isEmpty()) return
    runAi("Conversation summary") { key, model ->
        val text = buildString {
            for (h in headers) {
                val body = loadBodyForAi(h)
                append("--- Message ---\n")
                append(if (body != null) emailForAi(body, 3_000) else "From: ${h.from}\nSubject: ${h.subject}")
                append("\n\n")
            }
        }
        AiClient.summarizeThread(key, model, text)
    }
}

internal suspend fun MailViewModel.loadBodyForAi(h: MailHeader): MailBody? {
    dao.body(h.accountId, h.folder, h.uid)?.let { return MailBody.fromJson(h, it.json) }
    val account = accountFor(h.accountId) ?: return null
    return runCatching { Repos.get(account).loadMessage(h.folder, h.uid) }.getOrNull()
}

fun MailViewModel.suggestReply(tone: String) {
    val m = _state.value.message ?: return
    val key = aiKey() ?: return
    val model = _state.value.settings.claudeModel
    aiJob?.cancel()
    _state.update { it.copy(ai = AiState(title = "Drafting a reply", loading = true)) }
    aiJob = viewModelScope.launch {
        try {
            val draftText = AiClient.draftReply(key, model, emailForAi(m, 12_000), tone)
            _state.update { it.copy(ai = AiState()) }
            reply(all = false, intro = draftText)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(ai = AiState(title = "Drafting a reply", error = friendly(e))) }
        }
    }
}
