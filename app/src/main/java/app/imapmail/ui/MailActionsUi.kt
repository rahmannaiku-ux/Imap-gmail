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

// ------------------------------------------------- delete / move, with undo

internal fun MailViewModel.removeFromView(keys: List<MsgKey>) {
    val set = keys.toSet()
    _state.update { st ->
        st.copy(
            headers = st.headers.filterNot { it.key in set },
            thread = st.thread.filterNot { it.key in set },
            selected = st.selected - set,
        )
    }
    val st = _state.value
    if (st.screen == Screen.THREAD && st.thread.isEmpty()) pop { it }
}

internal fun MailViewModel.startPending(kind: PendKind, keys: List<MsgKey>, dest: String?, label: String) {
    if (keys.isEmpty()) return
    flushPending()
    val p = Pending(nextId++, kind, keys, dest)
    removeFromView(keys)
    val ms = _state.value.settings.undoSeconds * 1000L
    if (ms <= 0) {
        viewModelScope.launch { commit(p) }
        return
    }
    pending = p
    _state.update { it.copy(undo = UndoInfo(p.id, label, UndoKind.PENDING_OP)) }
    p.job = viewModelScope.launch {
        delay(ms)
        commit(p)
    }
}

fun MailViewModel.flushPending() {
    val p = pending ?: return
    p.job?.cancel()
    viewModelScope.launch { commit(p) }
}

internal suspend fun MailViewModel.commit(p: Pending) {
    if (pending?.id == p.id) pending = null
    _state.update {
        val u = it.undo
        if (u != null && u.kind == UndoKind.PENDING_OP && u.id == p.id) it.copy(undo = null) else it
    }
    var failed = false
    for ((g, ks) in p.keys.groupBy { it.accountId to it.folder }) {
        val account = accountFor(g.first) ?: continue
        val repo = Repos.get(account)
        val uids = ks.map { it.uid }
        try {
            when (p.kind) {
                PendKind.DELETE -> repo.delete(g.second, uids)
                PendKind.MOVE -> repo.move(g.second, uids, p.dest ?: continue)
                PendKind.ARCHIVE -> {
                    val dest = repo.folderByRole(FolderRole.ARCHIVE)
                    if (dest == null) {
                        toast("No Archive folder on ${account.email}")
                        failed = true
                        continue
                    }
                    repo.move(g.second, uids, dest)
                }
            }
            dao.deleteHeaders(g.first, g.second, uids)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            toast(friendly(e))
            failed = true
        }
    }
    if (failed) reload()
}

fun MailViewModel.deleteKeys(keys: List<MsgKey>) = startPending(PendKind.DELETE, keys, null, tr("Deleted"))

fun MailViewModel.archiveKeys(keys: List<MsgKey>) = startPending(PendKind.ARCHIVE, keys, null, tr("Archived"))

fun MailViewModel.moveKeys(keys: List<MsgKey>, dest: String) = startPending(PendKind.MOVE, keys, dest, tr("Moved"))

fun MailViewModel.deleteSelected() = deleteKeys(selectedKeys())

fun MailViewModel.moveSelected(dest: String) = moveKeys(selectedKeys(), dest)

fun MailViewModel.undo() {
    val u = _state.value.undo ?: return
    when (u.kind) {
        UndoKind.PENDING_OP -> {
            val p = pending
            if (p != null && p.id == u.id) {
                p.job?.cancel()
                pending = null
                _state.update { it.copy(undo = null) }
                reload()
            }
        }
        UndoKind.SEND -> editQueued(u.id)
    }
}

// ---------------------------------------------------------------------- snooze

fun MailViewModel.snooze(keys: List<MsgKey>, until: Long) {
    if (keys.isEmpty()) return
    val headers = keys.associateWith { headerFor(it) }
    viewModelScope.launch {
        keys.forEach { k ->
            val h = headers[k]
            dao.insertSnooze(
                Snooze(
                    accountId = k.accountId, folder = k.folder, uid = k.uid, until = until,
                    from = h?.from.orEmpty(), subject = h?.subject.orEmpty(),
                )
            )
        }
        removeFromView(keys)
        Scheduler.rescheduleSnooze(ctx)
        toast("Snoozed until ${formatFullDate(until)}")
        launch {
            delay(maxOf(0L, until - System.currentTimeMillis()))
            runCatching { Snoozes.wakeDue(ctx) }
            if (_state.value.screen == Screen.MAILBOX) reload()
        }
    }
}

fun MailViewModel.snoozeSelected(until: Long) = snooze(selectedKeys(), until)

fun MailViewModel.unsnooze(id: Long) {
    viewModelScope.launch {
        dao.deleteSnooze(id)
        Scheduler.rescheduleSnooze(ctx)
        reload()
    }
}

// ----------------------------------------------------------------- threads & messages

fun MailViewModel.openThread(group: List<MailHeader>) {
    aiJob?.cancel()
    _state.update { it.copy(thread = group.sortedByDescending { h -> h.dateMillis }, ai = AiState()) }
    push(Screen.THREAD)
}

fun MailViewModel.openMessage(h: MailHeader) {
    if (roleOf(h.accountId, h.folder) == FolderRole.DRAFTS) {
        openDraft(h)
        return
    }
    aiJob?.cancel()
    _state.update { it.copy(message = null, messageLoading = true, showImages = false, ai = AiState()) }
    push(Screen.MESSAGE)
    viewModelScope.launch {
        val account = accountFor(h.accountId)
        if (account == null) {
            back()
            return@launch
        }
        try {
            val body = Repos.get(account).loadMessage(h.folder, h.uid, File(ctx.cacheDir, "inline"))
            // A Room row larger than the 2 MB cursor window cannot be read back, which would break
            // the offline fallback below, so oversized bodies are simply not cached.
            val json = body.toJson()
            if (json.toByteArray().size < 1_500_000) {
                dao.putBody(CachedBody(h.accountId, h.folder, h.uid, json, System.currentTimeMillis()))
                dao.trimBodies()
            }
            dao.setSeen(h.accountId, h.folder, listOf(h.uid), true)
            _state.update { it.copy(message = body, messageLoading = false) }
            patchHeaders(setOf(h.key)) { it.copy(seen = true) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val cached = runCatching { dao.body(h.accountId, h.folder, h.uid) }.getOrNull()
            if (cached != null) {
                val body = MailBody.fromJson(h.copy(seen = true), cached.json)
                _state.update { it.copy(message = body, messageLoading = false, toast = "Offline. Showing the saved copy.") }
            } else {
                _state.update { it.copy(messageLoading = false, toast = friendly(e)) }
                back()
            }
        }
    }
}

fun MailViewModel.setShowImages(show: Boolean) = _state.update { it.copy(showImages = show) }

fun MailViewModel.toggleStarCurrent() {
    val m = _state.value.message ?: return
    setStar(listOf(m.header.key), !m.header.flagged)
}

fun MailViewModel.markCurrentUnread() {
    val m = _state.value.message ?: return
    markSeen(listOf(m.header.key), false)
    back()
}

fun MailViewModel.deleteCurrent() {
    val m = _state.value.message ?: return
    back()
    deleteKeys(listOf(m.header.key))
}

fun MailViewModel.archiveCurrent() {
    val m = _state.value.message ?: return
    back()
    archiveKeys(listOf(m.header.key))
}

fun MailViewModel.moveCurrent(dest: String) {
    val m = _state.value.message ?: return
    back()
    moveKeys(listOf(m.header.key), dest)
}

fun MailViewModel.snoozeCurrent(until: Long) {
    val m = _state.value.message ?: return
    back()
    snooze(listOf(m.header.key), until)
}

fun MailViewModel.downloadAttachment(index: Int) {
    val m = _state.value.message ?: return
    val account = accountFor(m.header.accountId) ?: return
    op {
        val resolver = ctx.contentResolver
        var savedUri: Uri? = null
        val name = Repos.get(account).streamAttachment(m.header.folder, m.header.uid, index) { n, mime ->
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, n)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Couldn't create the file in Downloads")
            savedUri = uri
            resolver.openOutputStream(uri) ?: throw IllegalStateException("Couldn't write the file")
        }
        savedUri?.let {
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(it, done, null, null)
        }
        toast("Saved $name to Downloads")
    }
}
