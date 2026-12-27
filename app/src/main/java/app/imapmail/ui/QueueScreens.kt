package app.imapmail.ui

import app.imapmail.data.tr
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.imapmail.data.OutboxState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OutboxScreen(state: UiState, vm: MailViewModel) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tr("Outbox")) },
                navigationIcon = {
                    IconButton(onClick = vm::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) }
                },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (state.outbox.isEmpty()) {
                Text(
                    tr("Nothing waiting to be sent."),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(state.outbox, key = { it.id }) { item ->
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Text(
                                item.subject.ifBlank { tr("(no subject)") },
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                            )
                            Text(
                                "To: ${item.toAddrs}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                            val status = when (item.state) {
                                OutboxState.SENDING -> tr("Sending…")
                                OutboxState.FAILED -> "Failed: ${item.error ?: "couldn't send"}"
                                else -> if (item.sendAt > System.currentTimeMillis() + 60_000) {
                                    "Scheduled for ${formatFullDate(item.sendAt)}"
                                } else {
                                    tr("Waiting to send")
                                }
                            }
                            Text(
                                status,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (item.state == OutboxState.FAILED) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.primary,
                            )
                            if (item.state != OutboxState.SENDING) {
                                Row {
                                    TextButton(onClick = { vm.editQueued(item.id) }) { Text(tr("Edit")) }
                                    if (item.state == OutboxState.FAILED) {
                                        TextButton(onClick = { vm.retryQueued(item.id) }) { Text(tr("Retry")) }
                                    }
                                    TextButton(onClick = { vm.deleteQueued(item.id) }) { Text(tr("Delete")) }
                                }
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SnoozedScreen(state: UiState, vm: MailViewModel) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tr("Snoozed")) },
                navigationIcon = {
                    IconButton(onClick = vm::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) }
                },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (state.snoozes.isEmpty()) {
                Text(
                    tr("No snoozed messages."),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(state.snoozes, key = { it.id }) { s ->
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(s.subject.ifBlank { tr("(no subject)") }, maxLines = 1)
                                Text(
                                    "${s.from} · back ${formatFullDate(s.until)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                            TextButton(onClick = { vm.unsnooze(s.id) }) { Text(tr("Unsnooze")) }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    }
                }
            }
        }
    }
}
