package app.imapmail.ui

import app.imapmail.data.tr
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.imapmail.data.Update
import app.imapmail.data.Updater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
private fun UpdateDialog(update: Update, onClose: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var percent by remember { mutableStateOf<Int?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { if (percent == null) onClose() },
        title = { Text(tr("Update available")) },
        text = {
            Text(
                error ?: percent?.let { "Downloading $it%" }
                    ?: (update.name + "\n\n" + update.notes.take(600)).trim()
            )
        },
        confirmButton = {
            TextButton(
                enabled = percent == null,
                onClick = {
                    error = null
                    percent = 0
                    scope.launch {
                        try {
                            Updater.downloadAndInstall(ctx, update) { percent = it }
                            onClose()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = e.message ?: tr("Update failed")
                            percent = null
                        }
                    }
                },
            ) { Text(tr("Install")) }
        },
        dismissButton = { TextButton(enabled = percent == null, onClick = onClose) { Text(tr("Later")) } },
    )
}

/** Checks once a day at start and stays silent unless there is a newer version. */
@Composable
fun UpdatePrompt() {
    val ctx = LocalContext.current.applicationContext
    var update by remember { mutableStateOf<Update?>(null) }
    LaunchedEffect(Unit) {
        if (Updater.repo(ctx).isNotBlank() && Updater.dueForCheck(ctx)) {
            update = runCatching { Updater.check(ctx) }.getOrNull()
        }
    }
    update?.let { UpdateDialog(it) { update = null } }
}

@Composable
fun UpdateSettings() {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var repo by remember { mutableStateOf(Updater.repo(ctx)) }
    var status by remember { mutableStateOf<String?>(null) }
    var update by remember { mutableStateOf<Update?>(null) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        OutlinedTextField(
            value = repo,
            onValueChange = { repo = it },
            label = { Text(tr("Update repository (owner/name)")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                Updater.setRepo(ctx, repo)
                status = tr("Checking")
                scope.launch {
                    try {
                        update = Updater.check(ctx)
                        status = if (update == null) tr("You have the latest version") else null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        status = e.message ?: tr("Could not check")
                    }
                }
            },
            modifier = Modifier.padding(top = 8.dp),
        ) { Text(tr("Check for updates")) }
        status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
    update?.let { UpdateDialog(it) { update = null } }
}
