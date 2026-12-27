package app.imapmail.bg

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.content.ContextCompat
import app.imapmail.data.Account
import app.imapmail.data.MailRepository
import app.imapmail.data.Prefs
import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.IMAPStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.mail.AuthenticationFailedException
import javax.mail.Folder
import javax.mail.Store

/**
 * Keeps one IMAP IDLE connection per account open, so new mail is noticed within seconds.
 * Runs as a foreground service with a quiet, low-priority notification.
 */
class SyncService : Service() {

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stores = java.util.Collections.synchronizedList(mutableListOf<Store>())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            Notifier.SERVICE_ID,
            Notifier.serviceNotification(this),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        restartLoops()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        closeStores()
        super.onDestroy()
    }

    private fun closeStores() {
        synchronized(stores) {
            stores.forEach { runCatching { it.close() } }
            stores.clear()
        }
    }

    private fun restartLoops() {
        scope.cancel()
        closeStores()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        Prefs.get(this).loadAccounts().filter { it.notify }.forEach { account ->
            scope.launch { idleLoop(account) }
        }
    }

    private suspend fun idleLoop(account: Account) {
        val ctx = applicationContext
        var retryMs = FIRST_RETRY_MS
        while (scope.isActive) {
            var store: Store? = null
            try {
                store = MailRepository.newStore(account, idle = true)
                stores += store
                val supportsIdle = (store as? IMAPStore)?.hasCapability("IDLE") == true
                val inbox = store.getFolder("INBOX") as IMAPFolder
                inbox.open(Folder.READ_ONLY)
                retryMs = FIRST_RETRY_MS
                while (scope.isActive) {
                    runCatching { MailSync.check(ctx, account) }
                    if (supportsIdle) {
                        val started = System.currentTimeMillis()
                        inbox.idle(true)
                        // Guard against a server that returns from IDLE immediately, over and over.
                        if (System.currentTimeMillis() - started < 2_000) delay(5_000)
                    } else {
                        delay(120_000)
                    }
                }
            } catch (e: AuthenticationFailedException) {
                // Retrying a refused password can get the account locked. The loop restarts
                // when the account or settings change.
                return
            } catch (e: Exception) {
                if (scope.isActive) delay(retryMs)
                retryMs = (retryMs * 2).coerceAtMost(MAX_RETRY_MS)
            } finally {
                store?.let {
                    stores.remove(it)
                    runCatching { it.close() }
                }
            }
        }
    }

    companion object {
        private const val FIRST_RETRY_MS = 30_000L
        private const val MAX_RETRY_MS = 30 * 60_000L

        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, SyncService::class.java))
            } catch (_: Exception) {
                // Starting a foreground service from the background can be refused; the periodic sync still runs.
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, SyncService::class.java))
        }
    }
}
