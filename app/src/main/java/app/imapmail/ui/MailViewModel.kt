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

enum class Screen { LOGIN, MAILBOX, THREAD, MESSAGE, COMPOSE, OUTBOX, SNOOZED, SETTINGS, RULES }

enum class UndoKind { PENDING_OP, SEND }

data class UndoInfo(val id: Long, val label: String, val kind: UndoKind)

data class AiState(
    val title: String = "",
    val text: String? = null,
    val loading: Boolean = false,
    val error: String? = null,
) {
    val visible: Boolean get() = loading || text != null || error != null
}

data class UiState(
    val accounts: List<Account> = emptyList(),
    /** Null means the combined Inbox of all accounts. */
    val activeAccountId: String? = null,
    val folders: Map<String, List<FolderInfo>> = emptyMap(),
    val folder: String = "INBOX",

    val screen: Screen = Screen.LOGIN,
    val stack: List<Screen> = emptyList(),
    val busy: Boolean = false,
    val loginError: String? = null,
    /** Wall-clock time until which the sign-in button stays disabled because the server blocked us. */
    val loginBlockedUntil: Long = 0L,

    val headers: List<MailHeader> = emptyList(),
    val hasMore: Boolean = false,
    val listLoading: Boolean = false,
    val offline: Boolean = false,
    val query: String = "",
    val searchBody: Boolean = false,
    val filter: MailFilter = MailFilter.ALL,
    val selected: Set<MsgKey> = emptySet(),

    val thread: List<MailHeader> = emptyList(),
    val message: MailBody? = null,
    val messageLoading: Boolean = false,
    val showImages: Boolean = false,
    val ai: AiState = AiState(),

    val compose: ComposeState = ComposeState(),
    val suggestions: List<Contact> = emptyList(),

    val settings: AppSettings = AppSettings(),
    val outbox: List<OutboxItem> = emptyList(),
    val snoozes: List<Snooze> = emptyList(),

    val locked: Boolean = false,
    val undo: UndoInfo? = null,
    val toast: String? = null,
)

class MailViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = Prefs.get(app)
    private val dao = AppDb.get(app).dao()
    private val ctx: Application get() = getApplication()

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var listJob: Job? = null
    private var autosaveJob: Job? = null
    private var aiJob: Job? = null
    private var suggestJob: Job? = null
    private var serverLoaded = 0
    private var stoppedAt = 0L

    private enum class PendKind { DELETE, MOVE, ARCHIVE }

    private class Pending(
        val id: Long,
        val kind: PendKind,
        val keys: List<MsgKey>,
        val dest: String?,
    ) {
        var job: Job? = null
    }

    private var pending: Pending? = null
    private var nextId = 1L

    init {
        val accounts = prefs.loadAccounts()
        val settings = prefs.loadSettings()
        _state.value = UiState(
            accounts = accounts,
            settings = settings,
            screen = if (accounts.isEmpty()) Screen.LOGIN else Screen.MAILBOX,
            activeAccountId = if (accounts.size == 1) accounts[0].id else null,
            locked = settings.appLock && accounts.isNotEmpty(),
        )

        if (!prefs.storageAvailable) toast(Prefs.STORAGE_ERROR)

        viewModelScope.launch { dao.outboxFlow().collect { list -> _state.update { it.copy(outbox = list) } } }
        viewModelScope.launch { dao.snoozesFlow().collect { list -> _state.update { it.copy(snoozes = list) } } }
        viewModelScope.launch { AppEvents.messages.collect { toast(it) } }

        viewModelScope.launch {
            if (!OutboxProcessor.isBusy) dao.failInterruptedSends()
            runCatching { Snoozes.wakeDue(ctx) }
            runCatching { OutboxProcessor.processDue(ctx) }
            Scheduler.rescheduleOutbox(ctx)
            Scheduler.rescheduleSnooze(ctx)
        }
        Scheduler.applySettings(ctx, accounts, settings)

        if (accounts.isNotEmpty()) {
            accounts.forEach { loadFolders(it) }
            reload()
        }
    }

    // ------------------------------------------------------------------- helpers

    private fun friendly(e: Throwable): String = LoginHelper.friendly(e)

    private fun toast(msg: String) = _state.update { it.copy(toast = msg) }

    fun consumeToast() = _state.update { it.copy(toast = null) }

    private fun op(block: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(friendly(e))
            }
        }
    }

    private fun trySave(save: () -> Unit): Boolean =
        runCatching(save).onFailure { toast(it.message ?: Prefs.STORAGE_ERROR) }.isSuccess

    private fun accountFor(id: String): Account? = _state.value.accounts.firstOrNull { it.id == id }

    private fun folderOf(accountId: String, role: FolderRole): String? =
        _state.value.folders[accountId]?.firstOrNull { it.role == role }?.fullName

    private fun roleOf(accountId: String, folder: String): FolderRole? =
        _state.value.folders[accountId]?.firstOrNull { it.fullName == folder }?.role

    fun hasArchive(accountId: String): Boolean = folderOf(accountId, FolderRole.ARCHIVE) != null

    fun accountEmail(accountId: String): String = accountFor(accountId)?.email.orEmpty()

    private fun loadFolders(account: Account) {
        viewModelScope.launch {
            try {
                val list = Repos.get(account).listFolders()
                _state.update { it.copy(folders = it.folders + (account.id to list)) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Offline: folder roles stay unknown until the next successful connection.
            }
        }
    }

    fun ensureFolders(accountId: String) {
        if (_state.value.folders[accountId] != null) return
        accountFor(accountId)?.let { loadFolders(it) }
    }

    // ------------------------------------------------------------------ navigation

    private fun push(s: Screen) = _state.update { it.copy(stack = it.stack + it.screen, screen = s) }

    fun open(s: Screen) = push(s)

    fun back() {
        val st = _state.value
        when (st.screen) {
            Screen.COMPOSE -> leaveCompose()
            Screen.MESSAGE -> {
                aiJob?.cancel()
                pop { it.copy(message = null, ai = AiState()) }
            }
            Screen.THREAD -> {
                aiJob?.cancel()
                pop { it.copy(thread = emptyList(), ai = AiState()) }
            }
            else -> pop { it }
        }
    }

    private fun pop(change: (UiState) -> UiState) {
        _state.update {
            if (it.stack.isEmpty()) change(it)
            else change(it).copy(screen = it.stack.last(), stack = it.stack.dropLast(1))
        }
    }

    private fun goToMailbox() = _state.update {
        it.copy(screen = Screen.MAILBOX, stack = emptyList(), message = null, thread = emptyList(), ai = AiState())
    }

    // --------------------------------------------------------------------- app lock

    fun onBackgrounded() {
        stoppedAt = System.currentTimeMillis()
        flushPending()
    }

    fun onForegrounded() {
        val s = _state.value
        if (s.settings.appLock && s.accounts.isNotEmpty() && !s.locked &&
            stoppedAt > 0 && System.currentTimeMillis() - stoppedAt > LOCK_GRACE_MS
        ) {
            _state.update { it.copy(locked = true) }
        }
    }

    fun unlock() {
        _state.update { it.copy(locked = false) }
        // A mailto: link or Share that arrived while the app was locked is opened now.
        pendingExternal?.let {
            pendingExternal = null
            composeFromExternal(it)
        }
    }

    private var pendingExternal: ExternalCompose? = null

    /** Opens the compose screen for a mailto: link or something shared from another app. */
    fun composeFromExternal(x: ExternalCompose) {
        val s = _state.value
        if (s.accounts.isEmpty()) {
            toast("Sign in to an account first")
            return
        }
        if (s.locked) {
            pendingExternal = x
            return
        }
        if (s.screen == Screen.COMPOSE && !s.compose.isBlank) {
            // Already writing something: add to it instead of replacing it.
            updateCompose { c ->
                c.copy(
                    to = c.to.ifBlank { x.to },
                    cc = c.cc.ifBlank { x.cc },
                    bcc = c.bcc.ifBlank { x.bcc },
                    showBcc = c.showBcc || x.bcc.isNotBlank(),
                    subject = c.subject.ifBlank { x.subject },
                    body = if (x.body.isBlank()) c.body else c.body.trimEnd() + "\n\n" + x.body.trim(),
                )
            }
        } else {
            val a = defaultAccount() ?: return
            val body = if (x.body.isBlank()) "\n" + sigBlock(a) else x.body.trim() + "\n" + sigBlock(a)
            startCompose(
                ComposeState(
                    accountId = a.id, to = x.to, cc = x.cc, bcc = x.bcc, showBcc = x.bcc.isNotBlank(),
                    subject = x.subject, body = body,
                )
            )
        }
        addAttachments(x.uris)
    }

    // ------------------------------------------------------------------- accounts

    fun addAccount(entered: Account) {
        viewModelScope.launch {
            if (System.currentTimeMillis() < _state.value.loginBlockedUntil) return@launch
            _state.update { it.copy(busy = true, loginError = null) }
            try {
                // Pasted passwords often carry an invisible trailing space; if the password as typed is
                // refused, try it once more cleaned up, and keep whichever one the server accepts.
                // A "blocked / too many attempts" reply stops everything at once and starts a cool-down.
                val (goodPassword, _) = LoginHelper.firstWorking(entered.password) { pw ->
                    Repos.get(entered.copy(password = pw)).connect()
                }
                val account = entered.copy(password = goodPassword)
                val repo = Repos.get(account)
                val folders = repo.listFolders()
                val list = _state.value.accounts.filterNot { it.id == account.id } + account
                prefs.saveAccounts(list)
                _state.update {
                    it.copy(
                        accounts = list,
                        folders = it.folders + (account.id to folders),
                        busy = false,
                    )
                }
                Scheduler.applySettings(ctx, list, _state.value.settings)
                runCatching { MailSync.check(ctx, account, notify = false) }
                goToMailbox()
                openView(account.id, "INBOX")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val blocked = generateSequence<Throwable>(e) { it.cause }
                    .any { it is javax.mail.AuthenticationFailedException && LoginHelper.looksBlocked(LoginHelper.serverReason(it)) }
                _state.update {
                    it.copy(
                        busy = false,
                        loginError = friendly(e),
                        loginBlockedUntil = if (blocked) System.currentTimeMillis() + LoginHelper.BLOCK_COOLDOWN_MS else it.loginBlockedUntil,
                    )
                }
            }
        }
    }

    fun updateAccount(account: Account) {
        val list = _state.value.accounts.map { if (it.id == account.id) account else it }
        if (!trySave { prefs.saveAccounts(list) }) return
        _state.update { it.copy(accounts = list) }
        Scheduler.applySettings(ctx, list, _state.value.settings)
    }

    fun removeAccount(id: String) {
        viewModelScope.launch {
            val list = _state.value.accounts.filterNot { it.id == id }
            if (!trySave { prefs.saveAccounts(list) }) return@launch
            prefs.clearAccountState(id)
            runCatching { dao.deleteAccountData(id) }
            Repos.forget(id)
            Scheduler.applySettings(ctx, list, _state.value.settings)
            UnreadWidget.update(ctx)
            if (list.isEmpty()) {
                _state.update {
                    UiState(settings = it.settings, screen = Screen.LOGIN, outbox = it.outbox, snoozes = it.snoozes)
                }
            } else {
                _state.update {
                    it.copy(accounts = list, folders = it.folders - id)
                }
                goToMailbox()
                openView(if (list.size == 1) list[0].id else null, "INBOX")
            }
        }
    }

    // --------------------------------------------------------------------- settings

    fun updateSettings(change: (AppSettings) -> AppSettings) {
        val s = change(_state.value.settings)
        prefs.saveSettings(s)
        _state.update { it.copy(settings = s, locked = if (s.appLock) it.locked else false) }
        Scheduler.applySettings(ctx, _state.value.accounts, s)
    }

    fun saveRule(rule: Rule) = updateSettings { s ->
        val exists = s.rules.any { it.id == rule.id }
        s.copy(rules = if (exists) s.rules.map { if (it.id == rule.id) rule else it } else s.rules + rule)
    }

    fun deleteRule(id: String) = updateSettings { s -> s.copy(rules = s.rules.filterNot { it.id == id }) }

    fun applyRulesNow() {
        val accounts = _state.value.accounts
        op {
            var changed = 0
            for (a in accounts) changed += MailSync.applyRulesToInbox(ctx, a)
            toast(if (changed == 0) "No messages matched your rules" else "Rules changed $changed message(s)")
            reload()
        }
    }

    // --------------------------------------------------------------------- listing

    fun openView(accountId: String?, folder: String) {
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

    fun reload() = fetchPage(reset = true)

    fun loadMore() {
        val s = _state.value
        if (s.hasMore && !s.listLoading) fetchPage(reset = false)
    }

    private class UnifiedPart(val items: List<MailHeader>, val offline: Boolean, val hasMore: Boolean = false)

    /** How many messages per account the combined Inbox currently loads. Grows by one page each time the list ends. */
    private var unifiedCount = PAGE_SIZE

    private fun fetchPage(reset: Boolean) {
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

    private suspend fun cachedFor(accountId: String, folder: String, s: UiState): List<MailHeader> {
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

    private suspend fun rememberContacts(items: List<MailHeader>, folderRole: FolderRole?) {
        if (folderRole == FolderRole.SENT || folderRole == FolderRole.DRAFTS) return
        runCatching {
            items.map { it.fromAddress to it.from }.distinct().forEach { (addr, name) ->
                dao.bumpContact(addr, name, 1)
            }
        }
    }

    private suspend fun loadSingle(s: UiState, reset: Boolean) {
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

    private suspend fun loadUnified(s: UiState, reset: Boolean) {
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

    fun setQuery(q: String) = _state.update { it.copy(query = q) }

    fun setSearchBody(on: Boolean) {
        _state.update { it.copy(searchBody = on) }
        if (_state.value.query.isNotBlank()) reload()
    }

    fun submitSearch() = reload()

    fun clearSearch() {
        _state.update { it.copy(query = "") }
        reload()
    }

    fun setFilter(f: MailFilter) {
        if (_state.value.filter == f) return
        _state.update { it.copy(filter = f, selected = emptySet()) }
        reload()
    }

    // ------------------------------------------------------------------- selection

    fun toggleSelect(keys: List<MsgKey>) = _state.update {
        val all = keys.all { k -> k in it.selected }
        it.copy(selected = if (all) it.selected - keys.toSet() else it.selected + keys)
    }

    fun clearSelection() = _state.update { it.copy(selected = emptySet()) }

    fun selectAll() = _state.update { st -> st.copy(selected = st.headers.map { it.key }.toSet()) }

    private fun selectedKeys(): List<MsgKey> = _state.value.selected.toList()

    // ------------------------------------------------------------------ flag actions

    private fun headerFor(key: MsgKey): MailHeader? {
        val s = _state.value
        return s.headers.firstOrNull { it.key == key }
            ?: s.thread.firstOrNull { it.key == key }
            ?: s.message?.header?.takeIf { it.key == key }
    }

    private fun patchHeaders(keys: Set<MsgKey>, change: (MailHeader) -> MailHeader) = _state.update { st ->
        st.copy(
            headers = st.headers.map { if (it.key in keys) change(it) else it },
            thread = st.thread.map { if (it.key in keys) change(it) else it },
            message = st.message?.let { m -> if (m.header.key in keys) m.copy(header = change(m.header)) else m },
        )
    }

    fun markSeen(keys: List<MsgKey>, seen: Boolean, clearSelectionAfter: Boolean = true) {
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

    fun setStar(keys: List<MsgKey>, flagged: Boolean) {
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

    fun markSelectedSeen(seen: Boolean) = markSeen(selectedKeys(), seen)

    fun starSelected() {
        val keys = selectedKeys()
        val anyUnstarred = keys.any { headerFor(it)?.flagged == false }
        setStar(keys, anyUnstarred)
    }

    fun toggleStar(h: MailHeader) = setStar(listOf(h.key), !h.flagged)

    // ------------------------------------------------- delete / move, with undo

    private fun removeFromView(keys: List<MsgKey>) {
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

    private fun startPending(kind: PendKind, keys: List<MsgKey>, dest: String?, label: String) {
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

    fun flushPending() {
        val p = pending ?: return
        p.job?.cancel()
        viewModelScope.launch { commit(p) }
    }

    private suspend fun commit(p: Pending) {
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

    fun deleteKeys(keys: List<MsgKey>) = startPending(PendKind.DELETE, keys, null, "Deleted")

    fun archiveKeys(keys: List<MsgKey>) = startPending(PendKind.ARCHIVE, keys, null, "Archived")

    fun moveKeys(keys: List<MsgKey>, dest: String) = startPending(PendKind.MOVE, keys, dest, "Moved")

    fun deleteSelected() = deleteKeys(selectedKeys())

    fun moveSelected(dest: String) = moveKeys(selectedKeys(), dest)

    fun undo() {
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

    fun snooze(keys: List<MsgKey>, until: Long) {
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

    fun snoozeSelected(until: Long) = snooze(selectedKeys(), until)

    fun unsnooze(id: Long) {
        viewModelScope.launch {
            dao.deleteSnooze(id)
            Scheduler.rescheduleSnooze(ctx)
            reload()
        }
    }

    // ----------------------------------------------------------------- threads & messages

    fun openThread(group: List<MailHeader>) {
        aiJob?.cancel()
        _state.update { it.copy(thread = group.sortedByDescending { h -> h.dateMillis }, ai = AiState()) }
        push(Screen.THREAD)
    }

    fun openMessage(h: MailHeader) {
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

    fun setShowImages(show: Boolean) = _state.update { it.copy(showImages = show) }

    fun toggleStarCurrent() {
        val m = _state.value.message ?: return
        setStar(listOf(m.header.key), !m.header.flagged)
    }

    fun markCurrentUnread() {
        val m = _state.value.message ?: return
        markSeen(listOf(m.header.key), false)
        back()
    }

    fun deleteCurrent() {
        val m = _state.value.message ?: return
        back()
        deleteKeys(listOf(m.header.key))
    }

    fun archiveCurrent() {
        val m = _state.value.message ?: return
        back()
        archiveKeys(listOf(m.header.key))
    }

    fun moveCurrent(dest: String) {
        val m = _state.value.message ?: return
        back()
        moveKeys(listOf(m.header.key), dest)
    }

    fun snoozeCurrent(until: Long) {
        val m = _state.value.message ?: return
        back()
        snooze(listOf(m.header.key), until)
    }

    fun downloadAttachment(index: Int) {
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

    // ------------------------------------------------------------------------ Claude

    private fun plainBody(m: MailBody): String =
        m.text ?: m.html?.let { MailHtml.toPlainText(it) } ?: ""

    private fun emailForAi(m: MailBody, limit: Int): String = buildString {
        append("From: ${m.header.from} <${m.fromAddress}>\n")
        append("To: ${m.to.joinToString(", ")}\n")
        append("Date: ${formatFullDate(m.header.dateMillis)}\n")
        append("Subject: ${m.header.subject}\n\n")
        append(plainBody(m).trim().take(limit))
    }

    private fun aiKey(): String? {
        val k = _state.value.settings.claudeKey
        if (k.isBlank()) {
            toast("Add your Claude API key in Settings first")
            return null
        }
        return k
    }

    private fun runAi(title: String, block: suspend (key: String, model: String) -> String) {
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

    fun dismissAi() {
        aiJob?.cancel()
        _state.update { it.copy(ai = AiState()) }
    }

    fun summarizeMessage() {
        val m = _state.value.message ?: return
        runAi("Summary") { key, model -> AiClient.summarize(key, model, emailForAi(m, 12_000)) }
    }

    fun summarizeThread() {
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

    private suspend fun loadBodyForAi(h: MailHeader): MailBody? {
        dao.body(h.accountId, h.folder, h.uid)?.let { return MailBody.fromJson(h, it.json) }
        val account = accountFor(h.accountId) ?: return null
        return runCatching { Repos.get(account).loadMessage(h.folder, h.uid) }.getOrNull()
    }

    fun suggestReply(tone: String) {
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

    // --------------------------------------------------------------------- composing

    private fun sigBlock(a: Account?): String =
        if (a == null || a.signature.isBlank()) "" else "\n-- \n${a.signature.trim()}"

    private fun defaultAccount(): Account? {
        val s = _state.value
        return accountFor(s.activeAccountId ?: "") ?: s.accounts.firstOrNull()
    }

    private fun startCompose(c: ComposeState) {
        autosaveJob?.cancel()
        _state.update { it.copy(compose = c, suggestions = emptyList()) }
        if (_state.value.screen != Screen.COMPOSE) push(Screen.COMPOSE)
    }

    fun newMail() {
        val a = defaultAccount() ?: return
        startCompose(ComposeState(accountId = a.id, body = "\n" + sigBlock(a)))
    }

    private fun quoted(m: MailBody): String {
        val header = "On ${formatFullDate(m.header.dateMillis)}, ${m.header.from} wrote:"
        val body = plainBody(m).trim().lines().joinToString("\n") { "> $it" }
        return "\n\n$header\n$body"
    }

    fun reply(all: Boolean, intro: String = "") {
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

    fun forward() {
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

    fun updateCompose(change: (ComposeState) -> ComposeState) {
        _state.update { it.copy(compose = change(it.compose)) }
        scheduleAutosave()
    }

    fun setComposeAccount(id: String) {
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

    fun suggest(token: String) {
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

    fun clearSuggestions() = _state.update { it.copy(suggestions = emptyList()) }

    // ---- attachments

    private fun safeName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").ifBlank { "file" }

    private fun newOutboxDir(): File = File(ctx.filesDir, "outbox/${UUID.randomUUID()}").also { it.mkdirs() }

    fun addAttachments(uris: List<Uri>) {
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

    fun removeAttachment(a: OutAttachment) {
        OutboxProcessor.cleanup(a.path)
        updateCompose { it.copy(attachments = it.attachments.filterNot { x -> x.path == a.path }) }
    }

    // ---- drafts

    private fun scheduleAutosave() {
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

    private fun isEffectivelyBlank(c: ComposeState): Boolean {
        val sig = sigBlock(accountFor(c.accountId))
        val bodyOnlySignature = c.body.trim() == sig.trim()
        return c.to.isBlank() && c.cc.isBlank() && c.bcc.isBlank() && c.subject.isBlank() &&
            c.attachments.isEmpty() && (c.body.isBlank() || bodyOnlySignature)
    }

    private fun toOutgoing(c: ComposeState, account: Account, messageId: String?) = OutgoingMessage(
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
    private suspend fun saveDraft(c: ComposeState, silent: Boolean): ComposeState? {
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

    private fun leaveCompose() {
        autosaveJob?.cancel()
        val c = _state.value.compose
        pop { it.copy(compose = ComposeState(), suggestions = emptyList()) }
        if (isEffectivelyBlank(c)) {
            c.attachments.forEach { OutboxProcessor.cleanup(it.path) }
            return
        }
        viewModelScope.launch {
            val saved = saveDraft(c, silent = false)
            if (saved != null) toast("Draft saved")
            // The attachment copies are now inside the stored draft; reopening it downloads them again.
            if (saved != null) c.attachments.forEach { OutboxProcessor.cleanup(it.path) }
        }
    }

    fun discardDraft() {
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
        toast("Draft discarded")
    }

    private fun openDraft(h: MailHeader) {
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
                    subject = if (m.header.subject == "(no subject)") "" else m.header.subject,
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

    private fun validRecipients(raw: String): Boolean = try {
        InternetAddress.parse(raw, true)
        true
    } catch (e: AddressException) {
        false
    }

    /** Queues the message. With [sendAt] null it goes out after the undo delay; otherwise at that time. */
    fun send(sendAt: Long? = null) {
        val s = _state.value
        val c = s.compose
        if (c.to.isBlank()) {
            toast("Add at least one recipient")
            return
        }
        if (!validRecipients(c.to) || (c.cc.isNotBlank() && !validRecipients(c.cc)) ||
            (c.bcc.isNotBlank() && !validRecipients(c.bcc))
        ) {
            toast("Check the recipient addresses")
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
                    undo = if (showUndo) UndoInfo(id, "Sending…", UndoKind.SEND) else it.undo,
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
    fun editQueued(id: Long) {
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

    fun retryQueued(id: Long) {
        viewModelScope.launch {
            dao.requeueOutbox(id, System.currentTimeMillis())
            OutboxProcessor.processDue(ctx)
        }
    }

    fun deleteQueued(id: Long) {
        viewModelScope.launch {
            val item = dao.outbox(id) ?: return@launch
            if (item.state == OutboxState.SENDING) return@launch
            dao.deleteOutbox(id)
            runCatching { AttachmentsJson.read(item.attachments).forEach { OutboxProcessor.cleanup(it.path) } }
            Scheduler.rescheduleOutbox(ctx)
        }
    }

    companion object {
        const val PAGE_SIZE = 30
        private const val AUTOSAVE_MS = 4_000L
        private const val LOCK_GRACE_MS = 20_000L
        private const val MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024
    }
}
