package app.imapmail.ui

import app.imapmail.data.tr
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.ContextWrapper
import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import app.imapmail.data.FolderInfo
import app.imapmail.data.MailHeader
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Short label for the message list: time today, "d MMM" this year, otherwise with the year. */
fun formatListDate(ms: Long): String {
    if (ms <= 0L) return ""
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = ms }
    val pattern = when {
        now.get(Calendar.YEAR) != then.get(Calendar.YEAR) -> "d MMM yyyy"
        now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR) -> "HH:mm"
        else -> "d MMM"
    }
    return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(ms))
}

fun formatFullDate(ms: Long): String {
    if (ms <= 0L) return ""
    return SimpleDateFormat("EEE, d MMM yyyy 'at' HH:mm", Locale.getDefault()).format(Date(ms))
}

fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(Locale.getDefault(), "%.1f MB", bytes / 1024.0 / 1024.0)
}

tailrec fun Context.findActivity(): FragmentActivity? = when (this) {
    is FragmentActivity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

// ------------------------------------------------------------------- threading

private val subjectPrefix = Regex("^(re|fwd?|fw|aw|sv)\\s*:\\s*", RegexOption.IGNORE_CASE)

fun normalizeSubject(subject: String): String {
    var t = subject.trim()
    while (true) {
        val m = subjectPrefix.find(t) ?: break
        t = t.substring(m.range.last + 1).trim()
    }
    return t.lowercase()
}

/** Groups messages that share an account and a subject (ignoring Re:/Fwd:), keeping list order. */
fun groupThreads(headers: List<MailHeader>, enabled: Boolean): List<List<MailHeader>> {
    if (!enabled) return headers.map { listOf(it) }
    val groups = LinkedHashMap<String, MutableList<MailHeader>>()
    for (h in headers) {
        val subject = normalizeSubject(h.subject)
        val key = if (subject.isEmpty() || subject == tr("(no subject)")) h.listKey else "${h.accountId}|$subject"
        groups.getOrPut(key) { mutableListOf() }.add(h)
    }
    return groups.values.map { it.toList() }
}

// --------------------------------------------------------------------- scheduling

private fun atHour(base: Calendar, hour: Int): Calendar =
    (base.clone() as Calendar).apply {
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

private fun quickTimes(): List<Pair<String, Long>> {
    val now = Calendar.getInstance()
    val fmtTime = SimpleDateFormat("HH:mm", Locale.getDefault())
    val fmtDay = SimpleDateFormat("EEE HH:mm", Locale.getDefault())

    val later = (now.clone() as Calendar).apply { add(Calendar.HOUR_OF_DAY, 3) }
    val tomorrow = atHour(now, 8).apply { add(Calendar.DAY_OF_YEAR, 1) }
    val monday = atHour(now, 8).apply {
        do {
            add(Calendar.DAY_OF_YEAR, 1)
        } while (get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY)
    }
    return listOf(
        "In 3 hours  ·  ${fmtTime.format(later.time)}" to later.timeInMillis,
        "Tomorrow morning  ·  ${fmtDay.format(tomorrow.time)}" to tomorrow.timeInMillis,
        "Next week  ·  ${fmtDay.format(monday.time)}" to monday.timeInMillis,
    )
}

fun pickDateTime(ctx: Context, onPicked: (Long) -> Unit) {
    val now = Calendar.getInstance()
    DatePickerDialog(
        ctx,
        { _, y, m, d ->
            TimePickerDialog(
                ctx,
                { _, h, min ->
                    val c = Calendar.getInstance().apply {
                        set(y, m, d, h, min, 0)
                        set(Calendar.MILLISECOND, 0)
                    }
                    onPicked(maxOf(c.timeInMillis, System.currentTimeMillis() + 60_000))
                },
                now.get(Calendar.HOUR_OF_DAY),
                now.get(Calendar.MINUTE),
                DateFormat.is24HourFormat(ctx),
            ).show()
        },
        now.get(Calendar.YEAR),
        now.get(Calendar.MONTH),
        now.get(Calendar.DAY_OF_MONTH),
    ).show()
}

@Composable
fun ScheduleDialog(
    title: String,
    context: Context,
    onPick: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                quickTimes().forEach { (label, time) ->
                    Text(
                        label,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onDismiss()
                                onPick(time)
                            }
                            .padding(vertical = 14.dp),
                    )
                }
                Text(
                    "Pick date and time…",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onDismiss()
                            pickDateTime(context, onPick)
                        }
                        .padding(vertical = 14.dp),
                )
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

// ------------------------------------------------------------------------ dialogs

@Composable
fun FolderPickerDialog(
    folders: List<FolderInfo>,
    currentFolder: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Move to")) },
        text = {
            LazyColumn {
                items(folders.filter { it.fullName != currentFolder }, key = { it.fullName }) { f ->
                    Text(
                        text = f.displayName,
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(f.fullName) }
                            .padding(vertical = 14.dp),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}

/** Result card for the Claude features: a spinner, the answer, or an error. */
@Composable
fun AiCard(ai: AiState, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    if (!ai.visible) return
    Card(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(start = 14.dp, top = 8.dp, bottom = 12.dp, end = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Default.AutoAwesome, null, Modifier.size(18.dp))
                Text(ai.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, tr("Dismiss")) }
            }
            when {
                ai.loading -> CircularProgressIndicator(Modifier.padding(8.dp).size(22.dp), strokeWidth = 2.dp)
                ai.error != null -> Text(ai.error, color = MaterialTheme.colorScheme.error)
                ai.text != null -> SelectionContainer {
                    Text(ai.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(end = 10.dp))
                }
            }
        }
    }
}
