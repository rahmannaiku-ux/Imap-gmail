package app.imapmail.ui

import app.imapmail.data.tr
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FormatBold
import androidx.compose.material.icons.filled.FormatItalic
import androidx.compose.material.icons.filled.FormatListBulleted
import androidx.compose.material.icons.filled.InsertLink
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import app.imapmail.data.RichText
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Shows **bold** as bold, __italic__ as italic and links as links, with the typed markers dimmed. Text length never changes. */
private class RichTransformation(private val marker: Color, private val link: Color) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val styled = AnnotatedString.Builder(text.text)
        for (sp in RichText.spans(text.text)) {
            val style = when (sp.kind) {
                RichText.Kind.MARKER -> SpanStyle(color = marker)
                RichText.Kind.BOLD -> SpanStyle(fontWeight = FontWeight.Bold)
                RichText.Kind.ITALIC -> SpanStyle(fontStyle = FontStyle.Italic)
                RichText.Kind.LINK_TEXT -> SpanStyle(color = link, textDecoration = TextDecoration.Underline)
                RichText.Kind.LINK_URL -> SpanStyle(color = marker)
            }
            styled.addStyle(style, sp.start, sp.end)
        }
        return TransformedText(styled.toAnnotatedString(), OffsetMapping.Identity)
    }
}

private fun lastToken(s: String): String = s.substringAfterLast(',').substringAfterLast(';').trim()

private fun withSuggestion(current: String, email: String): String {
    val idx = current.lastIndexOfAny(charArrayOf(',', ';'))
    val head = if (idx >= 0) current.substring(0, idx + 1) + " " else ""
    return "$head$email, "
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComposeScreen(state: UiState, vm: MailViewModel) {
    val c = state.compose
    val context = LocalContext.current
    var focused by remember { mutableStateOf("to") }
    var showMenu by remember { mutableStateOf(false) }
    var showFrom by remember { mutableStateOf(false) }
    var showSchedule by remember { mutableStateOf(false) }
    var showLink by remember { mutableStateOf(false) }

    // The message field is edited as a TextFieldValue so the toolbar knows what is selected.
    var body by remember { mutableStateOf(TextFieldValue(c.body)) }
    LaunchedEffect(c.body) {
        // The text can also change from outside (switching the From account swaps the signature).
        if (c.body != body.text) {
            body = TextFieldValue(c.body, TextRange(minOf(body.selection.end, c.body.length)))
        }
    }
    fun applyEdit(e: RichText.Edit) {
        body = TextFieldValue(e.text, TextRange(e.selStart, e.selEnd))
        vm.updateCompose { it.copy(body = e.text) }
    }
    val richTransformation = RichTransformation(
        marker = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
        link = MaterialTheme.colorScheme.primary,
    )

    if (showLink) {
        var url by remember { mutableStateOf("https://") }
        AlertDialog(
            onDismissRequest = { showLink = false },
            title = { Text(tr("Add a link")) },
            text = {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it.trim() },
                    label = { Text(tr("Web address")) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = url.startsWith("http://") || url.startsWith("https://"),
                    onClick = {
                        showLink = false
                        applyEdit(RichText.insertLink(body.text, body.selection.start, body.selection.end, url))
                    },
                ) { Text(tr("Add")) }
            },
            dismissButton = { TextButton(onClick = { showLink = false }) { Text(tr("Cancel")) } },
        )
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        vm.addAttachments(uris)
    }

    if (showSchedule) {
        ScheduleDialog(
            title = tr("Send later"),
            context = context,
            onPick = { vm.send(sendAt = it) },
            onDismiss = { showSchedule = false },
        )
    }

    fun pickSuggestion(email: String) {
        vm.updateCompose {
            when (focused) {
                "cc" -> it.copy(cc = withSuggestion(it.cc, email))
                "bcc" -> it.copy(bcc = withSuggestion(it.bcc, email))
                else -> it.copy(to = withSuggestion(it.to, email))
            }
        }
        vm.clearSuggestions()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(tr("Compose")) },
                navigationIcon = {
                    IconButton(onClick = vm::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) }
                },
                actions = {
                    IconButton(onClick = { picker.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Default.AttachFile, tr("Attach files"))
                    }
                    IconButton(onClick = { vm.send() }) { Icon(Icons.AutoMirrored.Filled.Send, tr("Send")) }
                    Box {
                        IconButton(onClick = { showMenu = true }) { Icon(Icons.Default.MoreVert, tr("More")) }
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            DropdownMenuItem(
                                text = { Text(tr("Send later…")) },
                                onClick = { showMenu = false; showSchedule = true },
                            )
                            DropdownMenuItem(
                                text = { Text(if (c.showBcc) tr("Hide Bcc") else tr("Add Bcc")) },
                                onClick = { showMenu = false; vm.updateCompose { it.copy(showBcc = !it.showBcc) } },
                            )
                            DropdownMenuItem(
                                text = { Text(tr("Discard draft")) },
                                onClick = { showMenu = false; vm.discardDraft() },
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            if (state.accounts.size > 1) {
                Box {
                    TextButton(onClick = { showFrom = true }) {
                        Text("From: ${vm.accountEmail(c.accountId)}  ▾")
                    }
                    DropdownMenu(expanded = showFrom, onDismissRequest = { showFrom = false }) {
                        state.accounts.forEach { a ->
                            DropdownMenuItem(
                                text = { Text(a.email) },
                                onClick = { showFrom = false; vm.setComposeAccount(a.id) },
                            )
                        }
                    }
                }
            } else {
                Text(
                    "From: ${vm.accountEmail(c.accountId)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            OutlinedTextField(
                value = c.to,
                onValueChange = { v ->
                    focused = "to"
                    vm.updateCompose { it.copy(to = v) }
                    vm.suggest(lastToken(v))
                },
                label = { Text(tr("To (separate with commas)")) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            OutlinedTextField(
                value = c.cc,
                onValueChange = { v ->
                    focused = "cc"
                    vm.updateCompose { it.copy(cc = v) }
                    vm.suggest(lastToken(v))
                },
                label = { Text("Cc") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            if (c.showBcc) {
                OutlinedTextField(
                    value = c.bcc,
                    onValueChange = { v ->
                        focused = "bcc"
                        vm.updateCompose { it.copy(bcc = v) }
                        vm.suggest(lastToken(v))
                    },
                    label = { Text("Bcc") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }

            if (state.suggestions.isNotEmpty()) {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.suggestions.forEach { s ->
                        AssistChip(
                            onClick = { pickSuggestion(s.email) },
                            label = { Text(if (s.name.isNotBlank()) "${s.name} <${s.email}>" else s.email, maxLines = 1) },
                        )
                    }
                }
            }

            OutlinedTextField(
                value = c.subject,
                onValueChange = { v -> vm.updateCompose { it.copy(subject = v) } },
                label = { Text(tr("Subject")) },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )

            if (c.attachments.isNotEmpty()) {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    c.attachments.forEach { a ->
                        InputChip(
                            selected = false,
                            onClick = {},
                            label = { Text("${a.name} (${formatSize(a.size)})", maxLines = 1) },
                            trailingIcon = {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Remove ${a.name}",
                                    modifier = Modifier.size(18.dp).clickable { vm.removeAttachment(a) },
                                )
                            },
                        )
                    }
                }
            }

            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                IconButton(onClick = { applyEdit(RichText.toggleWrap(body.text, body.selection.start, body.selection.end, "**")) }) {
                    Icon(Icons.Default.FormatBold, tr("Bold"))
                }
                IconButton(onClick = { applyEdit(RichText.toggleWrap(body.text, body.selection.start, body.selection.end, "__")) }) {
                    Icon(Icons.Default.FormatItalic, tr("Italic"))
                }
                IconButton(onClick = { showLink = true }) { Icon(Icons.Default.InsertLink, tr("Add link")) }
                IconButton(onClick = { applyEdit(RichText.toggleBullets(body.text, body.selection.start, body.selection.end)) }) {
                    Icon(Icons.Default.FormatListBulleted, tr("Bulleted list"))
                }
            }
            OutlinedTextField(
                value = body,
                onValueChange = { v ->
                    body = v
                    if (v.text != c.body) vm.updateCompose { it.copy(body = v.text) }
                },
                label = { Text(tr("Message")) },
                visualTransformation = richTransformation,
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                minLines = 10,
            )

            c.savedAt?.let {
                Text(
                    "Draft saved ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(it))}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 6.dp).align(Alignment.End),
                )
            }
        }
    }
}
