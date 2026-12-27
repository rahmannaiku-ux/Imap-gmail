package app.imapmail.ui

import app.imapmail.data.tr
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.imapmail.data.Rule
import app.imapmail.data.RuleAction
import app.imapmail.data.RuleField
import java.util.UUID

private fun describe(rule: Rule, accountEmail: String?): String {
    val field = when (rule.field) {
        RuleField.FROM -> tr("From")
        RuleField.TO -> tr("To")
        RuleField.SUBJECT -> tr("Subject")
    }
    val action = when (rule.action) {
        RuleAction.MOVE -> "move to ${rule.target.ifBlank { "…" }}"
        RuleAction.MARK_READ -> "mark as read"
        RuleAction.STAR -> "star"
        RuleAction.DELETE -> "delete"
    }
    return "$field contains \"${rule.text}\" → $action  ·  ${accountEmail ?: "all accounts"}"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RulesScreen(state: UiState, vm: MailViewModel) {
    var editing by remember { mutableStateOf<Rule?>(null) }

    editing?.let { rule ->
        RuleDialog(
            initial = rule,
            state = state,
            vm = vm,
            onSave = {
                vm.saveRule(it)
                editing = null
            },
            onDismiss = { editing = null },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tr("Mail rules")) },
                navigationIcon = {
                    IconButton(onClick = vm::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) }
                },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { editing = Rule(id = UUID.randomUUID().toString()) },
                icon = { Icon(Icons.Default.Add, null) },
                text = { Text(tr("Add rule")) },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            Text(
                tr("Rules run on new mail when background checks are on. You can also run them on your Inbox now."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            OutlinedButton(
                onClick = vm::applyRulesNow,
                modifier = Modifier.padding(horizontal = 16.dp),
                enabled = state.settings.rules.any { it.enabled },
            ) { Text(tr("Apply to Inbox now")) }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (state.settings.rules.isEmpty()) {
                    Text(
                        tr("No rules yet."),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.Center),
                    )
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(state.settings.rules, key = { it.id }) { rule ->
                            val accountEmail = state.accounts.firstOrNull { it.id == rule.accountId }?.email
                            Row(
                                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(rule.name.ifBlank { tr("Rule") }, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        describe(rule, accountEmail),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row {
                                        TextButton(onClick = { editing = rule }) { Text(tr("Edit")) }
                                        TextButton(onClick = { vm.deleteRule(rule.id) }) { Text(tr("Delete")) }
                                    }
                                }
                                Switch(
                                    checked = rule.enabled,
                                    onCheckedChange = { vm.saveRule(rule.copy(enabled = it)) },
                                )
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RuleDialog(
    initial: Rule,
    state: UiState,
    vm: MailViewModel,
    onSave: (Rule) -> Unit,
    onDismiss: () -> Unit,
) {
    var rule by remember { mutableStateOf(initial) }
    var folderMenu by remember { mutableStateOf(false) }

    LaunchedEffect(rule.accountId) {
        if (rule.accountId.isNotEmpty()) vm.ensureFolders(rule.accountId)
    }

    val folders = state.folders[rule.accountId].orEmpty()
    val needsAccount = rule.action == RuleAction.MOVE && rule.accountId.isEmpty()
    val canSave = rule.text.isNotBlank() &&
        (rule.action != RuleAction.MOVE || (rule.accountId.isNotEmpty() && rule.target.isNotBlank()))

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (state.settings.rules.any { it.id == rule.id }) tr("Edit rule") else tr("New rule")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = rule.name,
                    onValueChange = { rule = rule.copy(name = it) },
                    label = { Text(tr("Name (optional)")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(tr("Account"), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = rule.accountId.isEmpty(),
                        onClick = { rule = rule.copy(accountId = "", target = "") },
                        label = { Text(tr("All")) },
                    )
                }
                state.accounts.forEach { a ->
                    FilterChip(
                        selected = rule.accountId == a.id,
                        onClick = { rule = rule.copy(accountId = a.id, target = "") },
                        label = { Text(a.email) },
                    )
                }
                Text(tr("When"), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RuleField.entries.forEach { f ->
                        FilterChip(
                            selected = rule.field == f,
                            onClick = { rule = rule.copy(field = f) },
                            label = {
                                Text(
                                    when (f) {
                                        RuleField.FROM -> tr("From")
                                        RuleField.TO -> tr("To")
                                        RuleField.SUBJECT -> tr("Subject")
                                    }
                                )
                            },
                        )
                    }
                }
                OutlinedTextField(
                    value = rule.text,
                    onValueChange = { rule = rule.copy(text = it) },
                    label = { Text(tr("contains")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(tr("Then"), style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        RuleAction.MOVE to tr("Move"),
                        RuleAction.MARK_READ to tr("Read"),
                        RuleAction.STAR to tr("Star"),
                        RuleAction.DELETE to tr("Delete"),
                    ).forEach { (a, label) ->
                        FilterChip(
                            selected = rule.action == a,
                            onClick = { rule = rule.copy(action = a) },
                            label = { Text(label) },
                        )
                    }
                }
                if (rule.action == RuleAction.MOVE) {
                    if (needsAccount) {
                        Text(
                            tr("Choose an account above to pick a folder."),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Box {
                            OutlinedButton(onClick = { folderMenu = true }) {
                                Text(if (rule.target.isBlank()) tr("Choose folder") else rule.target)
                            }
                            DropdownMenu(expanded = folderMenu, onDismissRequest = { folderMenu = false }) {
                                folders.forEach { f ->
                                    DropdownMenuItem(
                                        text = { Text(f.displayName) },
                                        onClick = {
                                            rule = rule.copy(target = f.fullName)
                                            folderMenu = false
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(rule) }, enabled = canSave) { Text(tr("Save")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } },
    )
}
