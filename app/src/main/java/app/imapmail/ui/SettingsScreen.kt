package app.imapmail.ui

import app.imapmail.data.tr
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.imapmail.data.Account
import app.imapmail.data.ThemeMode

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 6.dp),
    )
}

@Composable
private fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: UiState, vm: MailViewModel) {
    val s = state.settings
    var signatureFor by remember { mutableStateOf<Account?>(null) }
    var removeFor by remember { mutableStateOf<Account?>(null) }
    var apiKey by remember(s.claudeKey) { mutableStateOf(s.claudeKey) }
    var model by remember(s.claudeModel) { mutableStateOf(s.claudeModel) }

    signatureFor?.let { account ->
        var text by remember(account.id) { mutableStateOf(account.signature) }
        AlertDialog(
            onDismissRequest = { signatureFor = null },
            title = { Text("Signature for ${account.email}") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(tr("Best regards, Your name")) },
                    supportingText = { Text("Formatting: **bold**, __italic__, [link text](https://example.com)") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.updateAccount(account.copy(signature = text))
                    signatureFor = null
                }) { Text(tr("Save")) }
            },
            dismissButton = { TextButton(onClick = { signatureFor = null }) { Text(tr("Cancel")) } },
        )
    }
    removeFor?.let { account ->
        AlertDialog(
            onDismissRequest = { removeFor = null },
            title = { Text("Remove ${account.email}?") },
            text = { Text(tr("The account and its saved messages are removed from this phone. Your mail stays on the server.")) },
            confirmButton = {
                TextButton(onClick = {
                    vm.removeAccount(account.id)
                    removeFor = null
                }) { Text(tr("Remove")) }
            },
            dismissButton = { TextButton(onClick = { removeFor = null }) { Text(tr("Cancel")) } },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tr("Settings")) },
                navigationIcon = {
                    IconButton(onClick = vm::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) {

            SectionTitle(tr("Accounts"))
            state.accounts.forEach { a ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Text(a.email, style = MaterialTheme.typography.bodyLarge)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { signatureFor = a }) {
                            Text(if (a.signature.isBlank()) tr("Add signature") else tr("Edit signature"))
                        }
                        TextButton(onClick = { removeFor = a }) { Text(tr("Remove")) }
                    }
                }
                SwitchRow(
                    title = tr("Notify for new mail"),
                    subtitle = null,
                    checked = a.notify,
                    onChange = { vm.updateAccount(a.copy(notify = it)) },
                )
                HorizontalDivider()
            }
            OutlinedButton(
                onClick = { vm.open(Screen.LOGIN) },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            ) { Text(tr("Add account")) }

            SectionTitle(tr("Appearance"))
            Row(
                Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ThemeMode.entries.forEach { mode ->
                    FilterChip(
                        selected = s.theme == mode,
                        onClick = { vm.updateSettings { it.copy(theme = mode) } },
                        label = {
                            Text(
                                when (mode) {
                                    ThemeMode.SYSTEM -> tr("System")
                                    ThemeMode.LIGHT -> tr("Light")
                                    ThemeMode.DARK -> tr("Dark")
                                }
                            )
                        },
                    )
                }
            }

            SectionTitle(tr("Language"))
            val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
            Row(
                Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(false to "English", true to "বাংলা").forEach { (bangla, label) ->
                    FilterChip(
                        selected = app.imapmail.data.L10n.bangla == bangla,
                        onClick = {
                            activity?.let {
                                app.imapmail.data.L10n.setBangla(it, bangla)
                                it.recreate()
                            }
                        },
                        label = { Text(label) },
                    )
                }
            }

            SectionTitle(tr("Security"))
            SwitchRow(
                title = tr("App lock"),
                subtitle = tr("Ask for your fingerprint, face or screen lock when you open the app. Also hides it in the app switcher."),
                checked = s.appLock,
                onChange = { vm.updateSettings { st -> st.copy(appLock = it) } },
            )

            SectionTitle(tr("Mailbox"))
            SwitchRow(
                title = tr("Group by conversation"),
                subtitle = tr("Messages with the same subject appear as one row."),
                checked = s.threading,
                onChange = { vm.updateSettings { st -> st.copy(threading = it) } },
            )
            SwitchRow(
                title = tr("Always load remote images"),
                subtitle = tr("Off by default. Remote images can tell the sender that you opened the message. You can still load them for a single message."),
                checked = s.loadRemoteImages,
                onChange = { vm.updateSettings { st -> st.copy(loadRemoteImages = it) } },
            )
            Text(
                tr("Undo delay for send, delete and move"),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
            )
            Row(
                Modifier.padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(0, 5, 10, 30).forEach { secs ->
                    FilterChip(
                        selected = s.undoSeconds == secs,
                        onClick = { vm.updateSettings { st -> st.copy(undoSeconds = secs) } },
                        label = { Text(if (secs == 0) tr("Off") else "${secs}s") },
                    )
                }
            }

            SectionTitle(tr("Notifications and sync"))
            SwitchRow(
                title = tr("Check for mail in the background"),
                subtitle = tr("About every 15 minutes. Also runs your rules and wakes snoozed messages."),
                checked = s.backgroundSync,
                onChange = { vm.updateSettings { st -> st.copy(backgroundSync = it) } },
            )
            SwitchRow(
                title = tr("Instant notifications"),
                subtitle = tr("Keeps a connection open so mail arrives within seconds. Shows a quiet, permanent notification and uses more battery."),
                checked = s.instantNotify,
                onChange = { vm.updateSettings { st -> st.copy(instantNotify = it) } },
            )

            SectionTitle(tr("Automation"))
            OutlinedButton(
                onClick = { vm.open(Screen.RULES) },
                modifier = Modifier.padding(horizontal = 16.dp),
            ) { Text("Mail rules (${s.rules.size})") }

            SectionTitle(tr("Updates"))
            UpdateSettings()

            SectionTitle("Claude")
            Text(
                "Summaries and reply drafts use your own Claude API key. When you use them, the text of the " +
                    "message is sent to Anthropic. Nothing is sent otherwise.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text(tr("API key")) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            OutlinedTextField(
                value = model,
                onValueChange = { model = it },
                label = { Text(tr("Model")) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
            Button(
                onClick = {
                    vm.updateSettings { st -> st.copy(claudeKey = apiKey.trim(), claudeModel = model.trim()) }
                },
                modifier = Modifier.padding(16.dp),
            ) { Text(tr("Save Claude settings")) }
        }
    }
}
