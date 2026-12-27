package app.imapmail.ui

import app.imapmail.data.tr
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.ReplyAll
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.imapmail.data.AttachmentInfo
import app.imapmail.data.MailBody
import app.imapmail.data.MailHtml
import app.imapmail.data.MailLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessageScreen(state: UiState, vm: MailViewModel) {
    val m = state.message
    val context = LocalContext.current
    var showMove by remember { mutableStateOf(false) }
    var showSnooze by remember { mutableStateOf(false) }
    var showTone by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }

    if (showMove && m != null) {
        FolderPickerDialog(
            folders = state.folders[m.header.accountId].orEmpty(),
            currentFolder = m.header.folder,
            onPick = {
                showMove = false
                vm.moveCurrent(it)
            },
            onDismiss = { showMove = false },
        )
    }
    if (showSnooze) {
        ScheduleDialog(
            title = tr("Snooze until"),
            context = context,
            onPick = { vm.snoozeCurrent(it) },
            onDismiss = { showSnooze = false },
        )
    }
    if (showTone) {
        AlertDialog(
            onDismissRequest = { showTone = false },
            title = { Text(tr("Suggest a reply with Claude")) },
            text = {
                Column {
                    listOf("Friendly", "Formal", "Brief and direct").forEach { tone ->
                        Text(
                            tone,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showTone = false
                                    vm.suggestReply(tone.lowercase())
                                }
                                .padding(vertical = 14.dp),
                        )
                    }
                    Text(
                        tr("The message text is sent to Anthropic using your API key."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showTone = false }) { Text(tr("Cancel")) } },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    IconButton(onClick = vm::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Back")) }
                },
                actions = {
                    if (m != null) {
                        IconButton(onClick = vm::toggleStarCurrent) {
                            Icon(
                                if (m.header.flagged) Icons.Default.Star else Icons.Default.StarBorder,
                                tr("Star"),
                                tint = if (m.header.flagged) Color(0xFFF4B400) else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        IconButton(onClick = vm::summarizeMessage) { Icon(Icons.Default.AutoAwesome, tr("Summarize")) }
                        IconButton(onClick = vm::deleteCurrent) { Icon(Icons.Default.Delete, tr("Delete")) }
                        Box {
                            IconButton(onClick = { showMenu = true }) { Icon(Icons.Default.MoreVert, tr("More")) }
                            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text(tr("Suggest a reply (Claude)")) },
                                    onClick = { showMenu = false; showTone = true },
                                )
                                if (vm.hasArchive(m.header.accountId)) {
                                    DropdownMenuItem(
                                        text = { Text(tr("Archive")) },
                                        onClick = { showMenu = false; vm.archiveCurrent() },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text(tr("Snooze…")) },
                                    onClick = { showMenu = false; showSnooze = true },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("Move to…")) },
                                    onClick = { showMenu = false; showMove = true },
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("Mark as unread")) },
                                    onClick = { showMenu = false; vm.markCurrentUnread() },
                                )
                            }
                        }
                    }
                },
            )
        },
        bottomBar = {
            if (m != null) {
                BottomAppBar {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(onClick = { vm.reply(false) }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.AutoMirrored.Filled.Reply, null, Modifier.size(18.dp))
                            Text("  Reply")
                        }
                        OutlinedButton(onClick = { vm.reply(true) }, modifier = Modifier.weight(1f)) {
                            Icon(Icons.AutoMirrored.Filled.ReplyAll, null, Modifier.size(18.dp))
                            Text("  All")
                        }
                        OutlinedButton(onClick = vm::forward, modifier = Modifier.weight(1f)) {
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, null, Modifier.size(18.dp))
                            Text("  Fwd")
                        }
                    }
                }
            }
        },

    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                m == null || state.messageLoading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                else -> MessageContent(m, state, vm)
            }
        }
    }
}

/**
 * The whole message is one native scrolling column: header, optional AI card, then the body drawn by
 * [MailBodyView]. Nothing is rendered by a browser, so header and body share one surface and one theme.
 */
@Composable
private fun MessageContent(m: MailBody, state: UiState, vm: MailViewModel) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val widthDp = LocalConfiguration.current.screenWidthDp
    val allowRemote = state.showImages || state.settings.loadRemoteImages
    val inlineRoot = remember { File(context.cacheDir, "inline") }

    // Images the HTML shows inline (cid:) are not downloadable attachments.
    val referenced = remember(m) { m.html?.let { MailHtml.referencedCids(it) }.orEmpty() }
    val embeddedCids = remember(m) { m.inlineResources.map { it.cid }.toSet() }
    val visibleAttachments = remember(m) {
        m.attachments.filterNot { att ->
            val cid = att.contentId
            cid != null && (cid in referenced || cid in embeddedCids || (att.isInline && att.mime.startsWith("image/")))
        }
    }

    val localFiles = remember(m) {
        val map = HashMap<String, File>()
        m.inlineResources.forEach { r ->
            val f = File(inlineRoot, r.file)
            if (f.isFile) {
                if (r.cid.isNotEmpty()) map["cid:" + r.cid] = f
                r.location?.let { map[it.lowercase()] = f }
            }
        }
        map
    }
    val env = remember(allowRemote, localFiles, scheme.outline) {
        MailEnv(
            allowRemote = allowRemote,
            local = { src ->
                if (src.startsWith("cid:", ignoreCase = true)) localFiles["cid:" + MailHtml.normCid(src)]
                else localFiles[src.trim().lowercase()]
            },
            onLink = { raw -> openLink(context, raw) },
            mutedColor = scheme.outline,
        )
    }

    // Plain text goes through the same engine, so links are tappable and quotes are drawn as quotes.
    val source = remember(m) { m.html ?: MailHtml.textToHtml(m.text ?: "(no content)") }
    val surface = scheme.background.toArgb()
    val onSurface = scheme.onBackground.toArgb()
    val muted = scheme.outline.toArgb()
    val laidOut by produceState<MailLayout.Doc?>(null, m, surface, widthDp) {
        value = withContext(Dispatchers.Default) {
            MailLayout.build(
                source,
                MailLayout.Options(surface, onSurface, muted, availableWidthPx = (widthDp - 32).coerceAtLeast(200).toFloat()),
            )
        }
    }
    val doc = laidOut

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        MessageHeader(
            m = m,
            attachments = visibleAttachments,
            offerImages = doc?.hasRemoteImages == true && !allowRemote,
            onAttachment = vm::downloadAttachment,
            onLoadImages = { vm.setShowImages(true) },
        )
        AiCard(state.ai, onDismiss = vm::dismissAi)
        if (doc != null) {
            SelectionContainer {
                MailBodyView(doc, env, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
        } else {
            Box(Modifier.fillMaxWidth().height(160.dp)) { CircularProgressIndicator(Modifier.align(Alignment.Center)) }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun MessageHeader(
    m: MailBody,
    attachments: List<AttachmentInfo>,
    offerImages: Boolean,
    onAttachment: (Int) -> Unit,
    onLoadImages: () -> Unit,
) {
    var showDetails by remember(m) { mutableStateOf(false) }
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            m.header.subject,
            style = MaterialTheme.typography.titleLarge,
            maxLines = if (showDetails) 8 else 3,
            overflow = TextOverflow.Ellipsis,
        )
        Column(Modifier.fillMaxWidth().clickable { showDetails = !showDetails }.padding(top = 6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    m.header.from,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    "  \u00B7  " + formatFullDate(m.header.dateMillis),
                    style = MaterialTheme.typography.bodySmall,
                    color = dim,
                    maxLines = 1,
                )
            }
            if (!showDetails) {
                val first = m.to.firstOrNull().orEmpty()
                val more = if (m.to.size + m.cc.size > 1) " +${m.to.size + m.cc.size - 1}" else ""
                Text("to $first$more  \u25BE", style = MaterialTheme.typography.bodySmall, color = dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            } else {
                Text("From: ${m.header.from} <${m.fromAddress}>", style = MaterialTheme.typography.bodySmall, color = dim)
                if (m.to.isNotEmpty()) Text("To: ${m.to.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = dim)
                if (m.cc.isNotEmpty()) Text("Cc: ${m.cc.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = dim)
                if (m.bcc.isNotEmpty()) Text("Bcc: ${m.bcc.joinToString(", ")}", style = MaterialTheme.typography.bodySmall, color = dim)
                Text("\u25B4", style = MaterialTheme.typography.bodySmall, color = dim)
            }
        }
        if (attachments.isNotEmpty() || offerImages) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                attachments.forEach { a ->
                    AssistChip(
                        onClick = { onAttachment(a.index) },
                        label = { Text(a.name, maxLines = 1) },
                        leadingIcon = { Icon(Icons.Default.AttachFile, null, Modifier.size(18.dp)) },
                    )
                }
                if (offerImages) {
                    AssistChip(onClick = onLoadImages, label = { Text(tr("Load remote images")) })
                }
            }
        }
    }
}

/** Only ordinary web, mail and phone links are ever opened from a message. */
private fun openLink(context: android.content.Context, raw: String) {
    val trimmed = raw.trim()
    val uri = Uri.parse(if (trimmed.startsWith("//")) "https:$trimmed" else trimmed)
    when (uri.scheme?.lowercase()) {
        "http", "https", "mailto", "tel", "sms" -> try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
        }
    }
}
