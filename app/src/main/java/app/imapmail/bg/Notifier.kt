package app.imapmail.bg

import app.imapmail.data.tr
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.imapmail.MainActivity
import app.imapmail.data.Account
import app.imapmail.data.MailHeader

object Notifier {
    const val CHANNEL_MAIL = "mail"
    const val CHANNEL_SERVICE = "service"
    const val SERVICE_ID = 1
    private const val MAX_SHOWN = 6

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_MAIL, "Mail", NotificationManager.IMPORTANCE_DEFAULT)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SERVICE, tr("Instant notifications"), NotificationManager.IMPORTANCE_MIN)
        )
    }

    private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx,
        0,
        Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun serviceNotification(ctx: Context): Notification {
        ensureChannels(ctx)
        return NotificationCompat.Builder(ctx, CHANNEL_SERVICE)
            .setSmallIcon(app.imapmail.R.drawable.ic_stat_patronora)
            .setContentTitle(tr("Watching for new mail"))
            .setContentIntent(openApp(ctx))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    /** Stable notification id for one message, kept clear of the small fixed ids used elsewhere. */
    private fun messageNotificationId(account: Account, uid: Long): Int =
        0x10000000 or ((account.id.hashCode() * 31 + uid.toInt()) and 0x0FFFFFFF)

    private fun summaryNotificationId(account: Account): Int = 1000 + (account.id.hashCode() and 0xFFFF)

    private fun actionIntent(
        ctx: Context,
        action: MailAction,
        account: Account,
        uids: List<Long>,
        cancelIds: IntArray,
    ): PendingIntent {
        val intent = Intent(ctx, MailActionReceiver::class.java)
            // A distinct data URI keeps every button's PendingIntent separate from the others.
            .setData(Uri.parse("patronora://mail/${account.id}/${uids.joinToString(",")}/${action.name}"))
            .putExtra(MailActions.EXTRA_ACTION, action.name)
            .putExtra(MailActions.EXTRA_ACCOUNT, account.id)
            .putExtra(MailActions.EXTRA_UIDS, uids.toLongArray())
            .putExtra(MailActions.EXTRA_CANCEL_IDS, cancelIds)
        return PendingIntent.getBroadcast(ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /**
     * One notification per new message (up to [MAX_SHOWN]) with Mark read / Archive / Delete buttons,
     * bundled under one summary per account, which has its own tr("Mark all read") button.
     */
    fun newMail(ctx: Context, account: Account, items: List<MailHeader>) {
        if (items.isEmpty()) return
        ensureChannels(ctx)
        val group = "mail:${account.id}"
        val newest = items.sortedByDescending { it.dateMillis }
        val shown = newest.take(MAX_SHOWN)
        val summaryId = summaryNotificationId(account)

        val childIds = shown.map { messageNotificationId(account, it.uid) }.toIntArray()
        shown.forEachIndexed { i, h ->
            val id = childIds[i]
            val only = listOf(h.uid)
            val n = NotificationCompat.Builder(ctx, CHANNEL_MAIL)
                .setSmallIcon(app.imapmail.R.drawable.ic_stat_patronora)
                .setContentTitle(h.from)
                .setContentText(h.subject.ifBlank { tr("(no subject)") })
                .setStyle(NotificationCompat.BigTextStyle().bigText(h.subject.ifBlank { tr("(no subject)") }).setSummaryText(account.email))
                .setWhen(h.dateMillis)
                .setShowWhen(true)
                .setGroup(group)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
                .setContentIntent(openApp(ctx))
                .setAutoCancel(true)
                .addAction(0, tr("Mark read"), actionIntent(ctx, MailAction.MARK_READ, account, only, intArrayOf(id)))
                .addAction(0, tr("Archive"), actionIntent(ctx, MailAction.ARCHIVE, account, only, intArrayOf(id)))
                .addAction(0, tr("Delete"), actionIntent(ctx, MailAction.DELETE, account, only, intArrayOf(id)))
                .build()
            show(ctx, id, n)
        }

        val allUids = items.map { it.uid }
        val inbox = NotificationCompat.InboxStyle().also { s ->
            newest.take(5).forEach { s.addLine("${it.from}: ${it.subject}") }
            s.setSummaryText(account.email)
        }
        val summary = NotificationCompat.Builder(ctx, CHANNEL_MAIL)
            .setSmallIcon(app.imapmail.R.drawable.ic_stat_patronora)
            .setContentTitle(if (items.size == 1) "1 new message" else "${items.size} new messages")
            .setContentText(account.email)
            .setStyle(inbox)
            .setGroup(group)
            .setGroupSummary(true)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_SUMMARY)
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .addAction(
                0, tr("Mark all read"),
                actionIntent(ctx, MailAction.MARK_READ, account, allUids, childIds + summaryId),
            )
            .build()
        show(ctx, summaryId, summary)
    }

    fun simple(ctx: Context, id: Int, title: String, text: String) {
        ensureChannels(ctx)
        val n = NotificationCompat.Builder(ctx, CHANNEL_MAIL)
            .setSmallIcon(app.imapmail.R.drawable.ic_stat_patronora)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
        show(ctx, id, n)
    }

    private fun show(ctx: Context, id: Int, n: Notification) {
        try {
            NotificationManagerCompat.from(ctx).notify(id, n)
        } catch (_: SecurityException) {
            // Notification permission not granted; nothing to show.
        }
    }
}
