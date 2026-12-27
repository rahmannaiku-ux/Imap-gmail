package app.imapmail.bg

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.imapmail.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Puts the background work back after the phone restarts or the app is updated (an update stops the
 * instant-notification service): the periodic check, the instant-notification service, queued and
 * scheduled messages, and snoozed messages that are due.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                val prefs = Prefs.get(app)
                val accounts = prefs.loadAccounts()
                if (accounts.isNotEmpty()) {
                    try {
                        Scheduler.applySettings(app, accounts, prefs.loadSettings())
                    } catch (_: Exception) {
                        // Newer Android versions can refuse to start a foreground service straight after boot.
                        // The 15-minute background check was already scheduled above and keeps working;
                        // the instant service starts the next time the app is opened.
                    }
                    runCatching { Scheduler.rescheduleOutbox(app) }
                    runCatching { Scheduler.rescheduleSnooze(app) }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
