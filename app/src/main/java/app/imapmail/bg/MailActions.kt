package app.imapmail.bg

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.Constraints
import androidx.work.workDataOf
import app.imapmail.data.FolderRole
import app.imapmail.data.Prefs
import app.imapmail.data.Repos
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit

/** What the buttons on a new-mail notification can do. */
enum class MailAction { MARK_READ, ARCHIVE, DELETE;
    companion object {
        fun from(name: String?): MailAction? = values().firstOrNull { it.name == name }
    }
}

object MailActions {
    const val EXTRA_ACTION = "action"
    const val EXTRA_ACCOUNT = "account"
    const val EXTRA_UIDS = "uids"
    const val EXTRA_CANCEL_IDS = "cancelIds"
    private const val INBOX = "INBOX"

    /** Does the action on the server. Throws when the server can't be reached, so callers can retry. */
    suspend fun perform(ctx: Context, action: MailAction, accountId: String, uids: List<Long>) {
        if (uids.isEmpty()) return
        val account = Prefs.get(ctx).loadAccounts().firstOrNull { it.id == accountId } ?: return
        val repo = Repos.get(account)
        when (action) {
            MailAction.MARK_READ -> repo.setSeen(INBOX, uids, true)
            MailAction.ARCHIVE -> {
                val archive = repo.folderByRole(FolderRole.ARCHIVE)
                // Accounts without an Archive folder (some IMAP servers) just get the message marked as read.
                if (archive != null) repo.move(INBOX, uids, archive) else repo.setSeen(INBOX, uids, true)
            }
            MailAction.DELETE -> repo.delete(INBOX, uids)
        }
        MailSync.refreshWidgetData(ctx, account)
    }

    fun enqueueRetry(ctx: Context, action: MailAction, accountId: String, uids: List<Long>) {
        val req = OneTimeWorkRequestBuilder<MailActionWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .setInputData(
                workDataOf(
                    EXTRA_ACTION to action.name,
                    EXTRA_ACCOUNT to accountId,
                    EXTRA_UIDS to uids.toLongArray(),
                )
            )
            .build()
        WorkManager.getInstance(ctx).enqueue(req)
    }
}

/**
 * Handles the Mark read / Archive / Delete buttons on notifications. The notification disappears at once;
 * the server call runs right away, and if it can't finish (no network, slow server) it is queued and retried.
 */
class MailActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = MailAction.from(intent.getStringExtra(MailActions.EXTRA_ACTION)) ?: return
        val accountId = intent.getStringExtra(MailActions.EXTRA_ACCOUNT) ?: return
        val uids = intent.getLongArrayExtra(MailActions.EXTRA_UIDS)?.toList() ?: return
        val cancel = intent.getIntArrayExtra(MailActions.EXTRA_CANCEL_IDS) ?: IntArray(0)
        val app = context.applicationContext

        val nm = NotificationManagerCompat.from(app)
        cancel.forEach { nm.cancel(it) }

        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                withTimeout(8_000) { MailActions.perform(app, action, accountId, uids) }
            } catch (_: Exception) {
                MailActions.enqueueRetry(app, action, accountId, uids)
            } finally {
                pending.finish()
            }
        }
    }
}

class MailActionWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val action = MailAction.from(inputData.getString(MailActions.EXTRA_ACTION)) ?: return Result.failure()
        val accountId = inputData.getString(MailActions.EXTRA_ACCOUNT) ?: return Result.failure()
        val uids = inputData.getLongArray(MailActions.EXTRA_UIDS)?.toList() ?: return Result.failure()
        return try {
            MailActions.perform(applicationContext, action, accountId, uids)
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount >= 5) Result.failure() else Result.retry()
        }
    }
}
