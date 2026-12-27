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

internal enum class PendKind { DELETE, MOVE, ARCHIVE }

internal class Pending(
    val id: Long,
    val kind: PendKind,
    val keys: List<MsgKey>,
    val dest: String?,
) {
    var job: Job? = null
}

internal const val PAGE_SIZE = 30
internal const val AUTOSAVE_MS = 4_000L
internal const val LOCK_GRACE_MS = 20_000L
internal const val MAX_ATTACHMENT_BYTES = 20L * 1024 * 1024

class MailViewModel(app: Application) : AndroidViewModel(app) {

    internal val prefs = Prefs.get(app)
    internal val dao = AppDb.get(app).dao()
    internal val ctx: Application get() = getApplication()

    internal val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    internal var listJob: Job? = null
    internal var autosaveJob: Job? = null
    internal var aiJob: Job? = null
    internal var suggestJob: Job? = null
    internal var serverLoaded = 0
    internal var stoppedAt = 0L



    internal var pending: Pending? = null
    internal var nextId = 1L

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

    internal fun friendly(e: Throwable): String = LoginHelper.friendly(e)

    internal fun toast(msg: String) = _state.update { it.copy(toast = msg) }

    fun consumeToast() = _state.update { it.copy(toast = null) }

    internal fun op(block: suspend () -> Unit) {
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

    internal fun trySave(save: () -> Unit): Boolean =
        runCatching(save).onFailure { toast(it.message ?: Prefs.STORAGE_ERROR) }.isSuccess

    internal fun accountFor(id: String): Account? = _state.value.accounts.firstOrNull { it.id == id }

    internal fun folderOf(accountId: String, role: FolderRole): String? =
        _state.value.folders[accountId]?.firstOrNull { it.role == role }?.fullName

    internal fun roleOf(accountId: String, folder: String): FolderRole? =
        _state.value.folders[accountId]?.firstOrNull { it.fullName == folder }?.role

    fun hasArchive(accountId: String): Boolean = folderOf(accountId, FolderRole.ARCHIVE) != null

    fun accountEmail(accountId: String): String = accountFor(accountId)?.email.orEmpty()

    internal fun loadFolders(account: Account) {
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

    internal fun push(s: Screen) = _state.update { it.copy(stack = it.stack + it.screen, screen = s) }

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

    internal fun pop(change: (UiState) -> UiState) {
        _state.update {
            if (it.stack.isEmpty()) change(it)
            else change(it).copy(screen = it.stack.last(), stack = it.stack.dropLast(1))
        }
    }

    internal fun goToMailbox() = _state.update {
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
            toast(tr("Sign in to an account first"))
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
            toast(if (changed == 0) tr("No messages matched your rules") else "Rules changed $changed message(s)")
            reload()
        }
    }

    internal var unifiedCount = PAGE_SIZE
}
