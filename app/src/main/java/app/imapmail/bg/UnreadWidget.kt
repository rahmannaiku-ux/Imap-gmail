package app.imapmail.bg

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import app.imapmail.MainActivity
import app.imapmail.R
import app.imapmail.data.Prefs

/** Home-screen widget showing the unread count and the newest unread messages. */
class UnreadWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { manager.updateAppWidget(it, build(context)) }
    }

    companion object {
        fun update(ctx: Context) {
            val manager = AppWidgetManager.getInstance(ctx)
            val ids = manager.getAppWidgetIds(ComponentName(ctx, UnreadWidget::class.java))
            if (ids.isEmpty()) return
            val views = build(ctx)
            ids.forEach { manager.updateAppWidget(it, views) }
        }

        private fun build(ctx: Context): RemoteViews {
            val prefs = Prefs.get(ctx)
            val accounts = prefs.loadAccounts()
            val total = accounts.sumOf { prefs.unread(it.id) }
            val lines = accounts.flatMap { prefs.recents(it.id) }.take(3)

            val v = RemoteViews(ctx.packageName, R.layout.widget_unread)
            v.setTextViewText(R.id.widget_count, if (accounts.isEmpty()) "" else total.toString())
            v.setTextViewText(R.id.widget_label, if (accounts.isEmpty()) "Open Patronora mail to sign in" else "unread")
            v.setTextViewText(R.id.widget_line1, lines.getOrElse(0) { "" })
            v.setTextViewText(R.id.widget_line2, lines.getOrElse(1) { "" })
            v.setTextViewText(R.id.widget_line3, lines.getOrElse(2) { "" })

            val open = PendingIntent.getActivity(
                ctx,
                0,
                Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            v.setOnClickPendingIntent(R.id.widget_root, open)
            return v
        }
    }
}
