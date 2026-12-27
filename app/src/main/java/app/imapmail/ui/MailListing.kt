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

// --------------------------------------------------------------------- listing

fun MailViewModel.openView(accountId: String?, folder: String) {
    _state.update {
        it.copy(
            activeAccountId = accountId,
            folder = folder,
            headers = emptyList(),
            hasMore = false,
            query = "",
            filter = MailFilter.ALL,
            selected = emptySet(),
            offline = false,
        )
    }
    reload()
}

fun MailViewModel.reload() = fetchPage(reset = true)

fun MailViewModel.loadMore() {
    val s = _state.value
    if (s.hasMore && !s.listLoading) fetchPage(reset = false)
}

private class UnifiedPart(val items: List<MailHeader>, val offline: Boolean, val hasMore: Boolean = false)


/** How many messages per account the combined Inbox currently loads. Grows by one page each time the list ends. */

internal fun MailViewModel.fetchPage(reset: Boolean) {
    listJob?.cancel()
    val s = _state.value
    if (s.accounts.isEmpty()) return
    listJob = viewModelScope.launch {
        _state.update { it.copy(listLoading = true) }
        try {
            if (s.activeAccountId == null) loadUnified(s, reset) else loadSingle(s, reset)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(listLoading = false, toast = friendly(e)) }
        }
    }
}

internal suspend fun MailViewModel.cachedFor(accountId: String, folder: String, s: UiState): List<MailHeader> {
    val hidden = dao.snoozedUids(accountId, folder).toSet()
    val q = s.query.trim().lowercase()
    return dao.headers(accountId, folder)
        .filter { it.uid !in hidden }
        .filter {
            when (s.filter) {
                MailFilter.ALL -> true
                MailFilter.UNREAD -> !it.seen
                MailFilter.FLAGGED -> it.flagged
            }
        }
        .filter {
            q.isEmpty() || it.subject.lowercase().contains(q) || it.from.lowercase().contains(q) ||
                it.fromAddress.lowercase().contains(q)
        }
}

internal suspend fun MailViewModel.rememberContacts(items: List<MailHeader>, folderRole: FolderRole?) {
    if (folderRole == FolderRole.SENT || folderRole == FolderRole.DRAFTS) return
    runCatching {
        items.map { it.fromAddress to it.from }.distinct().forEach { (addr, name) ->
            dao.bumpContact(addr, name, 1)
        }
    }
}

internal suspend fun MailViewModel.loadSingle(s: UiState, reset: Boolean) {
    val account = accountFor(s.activeAccountId ?: return) ?: return
    val repo = Repos.get(account)
    val offset = if (reset) 0 else serverLoaded
    val isInbox = s.folder.equals("INBOX", ignoreCase = true)
    try {
        val page = repo.loadHeaders(s.folder, offset, PAGE_SIZE, s.query, s.filter, s.searchBody)
        serverLoaded = offset + page.rawCount
        val hidden = dao.snoozedUids(account.id, s.folder).toSet()
        val items = page.items.filter { it.uid !in hidden }
        if (s.query.isBlank() && s.filter == MailFilter.ALL) {
            if (reset) dao.replaceHeaders(account.id, s.folder, items) else dao.upsertHeaders(items)
        }
        if (reset) {
            rememberContacts(items, roleOf(account.id, s.folder))
            if (isInbox && s.query.isBlank() && s.filter == MailFilter.ALL) {
                prefs.setUnread(account.id, page.unread)
                UnreadWidget.update(ctx)
            }
        }
        _state.update {
            it.copy(
                headers = if (reset) items else it.headers + items,
                hasMore = page.hasMore,
                listLoading = false,
                offline = false,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (!reset) {
            _state.update { it.copy(listLoading = false, toast = friendly(e)) }
            return
        }
        val cached = cachedFor(account.id, s.folder, s)
        _state.update {
            it.copy(
                headers = cached,
                hasMore = false,
                listLoading = false,
                offline = true,
                toast = if (cached.isEmpty()) friendly(e) else null,
            )
        }
    }
}

internal suspend fun MailViewModel.loadUnified(s: UiState, reset: Boolean) {
    unifiedCount = if (reset) PAGE_SIZE else unifiedCount + PAGE_SIZE
    val count = unifiedCount
    val parts: List<UnifiedPart> = coroutineScope {
        s.accounts.map { account ->
            async {
                try {
                    val page = Repos.get(account)
                        .loadHeaders("INBOX", 0, count, s.query, s.filter, s.searchBody)
                    val hidden = dao.snoozedUids(account.id, "INBOX").toSet()
                    val items = page.items.filter { it.uid !in hidden }
                    if (s.query.isBlank() && s.filter == MailFilter.ALL) {
                        dao.replaceHeaders(account.id, "INBOX", items)
                        prefs.setUnread(account.id, page.unread)
                    }
                    rememberContacts(items, FolderRole.INBOX)
                    UnifiedPart(items, offline = false, hasMore = page.hasMore)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    UnifiedPart(cachedFor(account.id, "INBOX", s), offline = true)
                }
            }
        }.awaitAll()
    }
    UnreadWidget.update(ctx)
    val all = parts.flatMap { it.items }.sortedByDescending { it.dateMillis }
    // Each account is loaded to the same depth, but their messages interleave by date. Only show what is
    // newer than the oldest message of every account that still has more: below that line another
    // account's older messages could be missing, which would leave gaps in the middle of the list.
    val horizon = parts.filter { it.hasMore && it.items.isNotEmpty() }.maxOfOrNull { p -> p.items.minOf { it.dateMillis } } ?: Long.MIN_VALUE
    val merged = all.filter { it.dateMillis >= horizon }
    val anyOffline = parts.any { it.offline }
    _state.update {
        it.copy(
            headers = merged,
            hasMore = parts.any { p -> p.hasMore },
            listLoading = false,
            offline = anyOffline,
            toast = if (merged.isEmpty() && anyOffline) "Can't reach the server" else null,
        )
    }
}

fun MailViewModel.setQuery(q: String) = _state.update { it.copy(query = q) }

fun MailViewModel.setSearchBody(on: Boolean) {
    _state.update { it.copy(searchBody = on) }
    if (_state.value.query.isNotBlank()) reload()
}

fun MailViewModel.submitSearch() = reload()

fun MailViewModel.clearSearch() {
    _state.update { it.copy(query = "") }
    reload()
}

fun MailViewModel.setFilter(f: MailFilter) {
    if (_state.value.filter == f) return
    _state.update { it.copy(filter = f, selected = emptySet()) }
    reload()
}

// ------------------------------------------------------------------- selection

fun MailViewModel.toggleSelect(keys: List<MsgKey>) = _state.update {
    val all = keys.all { k -> k in it.selected }
    it.copy(selected = if (all) it.selected - keys.toSet() else it.selected + keys)
}

fun MailViewModel.clearSelection() = _state.update { it.copy(selected = emptySet()) }

fun MailViewModel.selectAll() = _state.update { st -> st.copy(selected = st.headers.map { it.key }.toSet()) }

internal fun MailViewModel.selectedKeys(): List<MsgKey> = _state.value.selected.toList()

// ------------------------------------------------------------------ flag actions

internal fun MailViewModel.headerFor(key: MsgKey): MailHeader? {
    val s = _state.value
    return s.headers.firstOrNull { it.key == key }
        ?: s.thread.firstOrNull { it.key == key }
        ?: s.message?.header?.takeIf { it.key == key }
}

internal fun MailViewModel.patchHeaders(keys: Set<MsgKey>, change: (MailHeader) -> MailHeader) = _state.update { st ->
    st.copy(
        headers = st.headers.map { if (it.key in keys) change(it) else it },
        thread = st.thread.map { if (it.key in keys) change(it) else it },
        message = st.message?.let { m -> if (m.header.key in keys) m.copy(header = change(m.header)) else m },
    )
}

fun MailViewModel.markSeen(keys: List<MsgKey>, seen: Boolean, clearSelectionAfter: Boolean = true) {
    if (keys.isEmpty()) return
    op {
        for ((g, ks) in keys.groupBy { it.accountId to it.folder }) {
            val account = accountFor(g.first) ?: continue
            val uids = ks.map { it.uid }
            Repos.get(account).setSeen(g.second, uids, seen)
            dao.setSeen(g.first, g.second, uids, seen)
        }
        patchHeaders(keys.toSet()) { it.copy(seen = seen) }
        if (clearSelectionAfter) clearSelection()
    }
}

fun MailViewModel.setStar(keys: List<MsgKey>, flagged: Boolean) {
    if (keys.isEmpty()) return
    op {
        for ((g, ks) in keys.groupBy { it.accountId to it.folder }) {
            val account = accountFor(g.first) ?: continue
            val uids = ks.map { it.uid }
            Repos.get(account).setFlagged(g.second, uids, flagged)
            dao.setFlagged(g.first, g.second, uids, flagged)
        }
        patchHeaders(keys.toSet()) { it.copy(flagged = flagged) }
        clearSelection()
    }
}

fun MailViewModel.markSelectedSeen(seen: Boolean) = markSeen(selectedKeys(), seen)

fun MailViewModel.starSelected() {
    val keys = selectedKeys()
    val anyUnstarred = keys.any { headerFor(it)?.flagged == false }
    setStar(keys, anyUnstarred)
}

fun MailViewModel.toggleStar(h: MailHeader) = setStar(listOf(h.key), !h.flagged)
