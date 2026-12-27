package app.imapmail.bg

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.imapmail.data.Account
import app.imapmail.data.AppDb
import app.imapmail.data.AppSettings
import app.imapmail.data.Prefs
import java.util.concurrent.TimeUnit

object Scheduler {

    private val needsNetwork = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Applies the sync-related settings: the 15-minute background check and the instant-notification service. */
    fun applySettings(ctx: Context, accounts: List<Account>, settings: AppSettings) {
        val wm = WorkManager.getInstance(ctx)
        if (settings.backgroundSync && accounts.isNotEmpty()) {
            val req = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(needsNetwork)
                .build()
            wm.enqueueUniquePeriodicWork("sync", ExistingPeriodicWorkPolicy.UPDATE, req)
        } else {
            wm.cancelUniqueWork("sync")
        }
        if (settings.instantNotify && accounts.any { it.notify }) SyncService.start(ctx) else SyncService.stop(ctx)
    }

    /** Schedules one worker for the earliest queued message; it reschedules itself for the next one. */
    suspend fun rescheduleOutbox(ctx: Context) {
        val next = AppDb.get(ctx).dao().nextOutboxTime()
        val wm = WorkManager.getInstance(ctx)
        if (next == null) {
            wm.cancelUniqueWork("outbox")
            return
        }
        val req = OneTimeWorkRequestBuilder<OutboxWorker>()
            .setInitialDelay(maxOf(0L, next - System.currentTimeMillis()), TimeUnit.MILLISECONDS)
            .setConstraints(needsNetwork)
            .build()
        wm.enqueueUniqueWork("outbox", ExistingWorkPolicy.REPLACE, req)
    }

    suspend fun rescheduleSnooze(ctx: Context) {
        val next = AppDb.get(ctx).dao().nextSnoozeTime()
        val wm = WorkManager.getInstance(ctx)
        if (next == null) {
            wm.cancelUniqueWork("snooze")
            return
        }
        val req = OneTimeWorkRequestBuilder<SnoozeWorker>()
            .setInitialDelay(maxOf(0L, next - System.currentTimeMillis()), TimeUnit.MILLISECONDS)
            .setConstraints(needsNetwork)
            .build()
        wm.enqueueUniqueWork("snooze", ExistingWorkPolicy.REPLACE, req)
    }
}

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val prefs = Prefs.get(applicationContext)
        if (!prefs.loadSettings().backgroundSync) return Result.success()
        for (a in prefs.loadAccounts()) {
            runCatching { MailSync.check(applicationContext, a, notify = a.notify) }
        }
        runCatching { Snoozes.wakeDue(applicationContext) }
        runCatching { OutboxProcessor.processDue(applicationContext) }
        return Result.success()
    }
}

class OutboxWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        runCatching { OutboxProcessor.processDue(applicationContext) }
        return Result.success()
    }
}

class SnoozeWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        runCatching { Snoozes.wakeDue(applicationContext) }
        return Result.success()
    }
}
