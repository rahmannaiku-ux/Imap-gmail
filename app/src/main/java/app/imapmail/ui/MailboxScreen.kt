package app.imapmail.ui

import app.imapmail.data.tr
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AllInbox
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Drafts
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Outbox
import androidx.compose.material.icons.filled.Report
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Snooze
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.imapmail.data.FolderRole
import app.imapmail.data.MailFilter
import app.imapmail.data.MailHeader
import app.imapmail.data.MsgKey
import kotlinx.coroutines.launch

private fun roleIcon(role: FolderRole): ImageVector = when (role) {
    FolderRole.INBOX -> Icons.Default.Inbox
    FolderRole.DRAFTS -> Icons.Default.Drafts
    FolderRole.SENT -> Icons.AutoMirrored.Filled.Send
    FolderRole.ARCHIVE -> Icons.Default.Archive
    FolderRole.JUNK -> Icons.Default.Report
    FolderRole.TRASH -> Icons.Default.Delete
    FolderRole.OTHER -> Icons.Default.Folder
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MailboxScreen(state: UiState, vm: MailViewModel) {
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var searching by remember { mutableStateOf(false) }
    var showMove by remember { mutableStateOf(false) }
    var showSnooze by remember { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }
    val selecting = state.selected.isNotEmpty()
    val unified = state.activeAccountId == null

    BackHandler(enabled = drawerState.isOpen || selecting || searching) {
        when {
            drawerState.isOpen -> scope.launch { drawerState.close() }
            selecting -> vm.clearSelection()
            searching -> {
                searching = false
                if (state.query.isNotEmpty()) vm.clearSearch()
            }
        }
    }

    val selectedAccounts = state.selected.map { it.accountId }.distinct()
    if (showMove && selectedAccounts.size == 1) {
        FolderPickerDialog(
            folders = state.folders[selectedAccounts[0]].orEmpty(),
            currentFolder = state.folder,
            onPick = {
                showMove = false
                vm.moveSelected(it)
            },
            onDismiss = { showMove = false },
        )
    }
    if (showSnooze) {
        ScheduleDialog(
            title = tr("Snooze until"),
            context = context,
            onPick = { vm.snoozeSelected(it) },
            onDismiss = { showSnooze = false },
        )
    }

    val activeFolders = state.activeAccountId?.let { state.folders[it] }.orEmpty()
    val currentFolder = activeFolders.firstOrNull { it.fullName == state.folder }
    val title = when {
        unified -> tr("All inboxes")
        else -> currentFolder?.displayName ?: tr("Inbox")
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = !selecting,
        drawerContent = {
            ModalDrawerSheet {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PatronoraLogo(
                        height = 40.dp,
                        modifier = Modifier.padding(start = 28.dp, end = 28.dp, top = 28.dp, bottom = 20.dp),
                    )
                    if (state.accounts.size > 1) {
                        NavigationDrawerItem(
                            icon = { Icon(Icons.Default.AllInbox, null) },
                            label = { Text(tr("All inboxes")) },
                            selected = unified,
                            onClick = {
                                scope.launch { drawerState.close() }
                                searching = false
                                vm.openView(null, "INBOX")
                            },
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                    }
                    state.accounts.forEach { a ->
                        NavigationDrawerItem(
                            label = { Text(a.email, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            icon = { Icon(Icons.Default.Inbox, null) },
                            selected = state.activeAccountId == a.id && state.folder.equals("INBOX", true),
                            onClick = {
                                scope.launch { drawerState.close() }
                                searching = false
                                vm.openView(a.id, "INBOX")
                            },
                            modifier = Modifier.padding(horizontal = 12.dp),
                        )
                    }
                    if (!unified) {
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        activeFolders.filter { it.role != FolderRole.INBOX }.forEach { f ->
                            NavigationDrawerItem(
                                icon = { Icon(roleIcon(f.role), null) },
                                label = { Text(f.displayName) },
                                selected = f.fullName == state.folder,
                                onClick = {
                                    scope.launch { drawerState.close() }
                                    searching = false
                                    vm.openView(state.activeAccountId, f.fullName)
                                },
                                modifier = Modifier.padding(horizontal = 12.dp),
                            )
                        }
                    }
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    NavigationDrawerItem(
                        icon = { Icon(Icons.Default.Outbox, null) },
                        label = { Text(tr("Outbox") + if (state.outbox.isNotEmpty()) " (${state.outbox.size})" else "") },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            vm.open(Screen.OUTBOX)
                        },
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                    NavigationDrawerItem(
                        icon = { Icon(Icons.Default.Snooze, null) },
                        label = { Text(tr("Snoozed") + if (state.snoozes.isNotEmpty()) " (${state.snoozes.size})" else "") },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            vm.open(Screen.SNOOZED)
                        },
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                    NavigationDrawerItem(
                        icon = { Icon(Icons.Default.Settings, null) },
                        label = { Text(tr("Settings")) },
                        selected = false,
                        onClick = {
                            scope.launch { drawerState.close() }
                            vm.open(Screen.SETTINGS)
                        },
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                    Spacer(Modifier.height(16.dp))
                }
            }
        },
    ) {
        Scaffold(
            topBar = {
                when {
                    selecting -> TopAppBar(
                        title = { Text("${state.selected.size} selected") },
                        navigationIcon = {
                            IconButton(onClick = vm::clearSelection) { Icon(Icons.Default.Close, tr("Cancel selection")) }
                        },
                        actions = {
                            if (state.selected.all { vm.hasArchive(it.accountId) }) {
                                IconButton(onClick = { vm.archiveKeys(state.selected.toList()) }) {
                                    Icon(Icons.Default.Archive, tr("Archive"))
                                }
                            }
                            IconButton(onClick = vm::deleteSelected) { Icon(Icons.Default.Delete, tr("Delete")) }
                            Box {
                                IconButton(onClick = { showMore = true }) { Icon(Icons.Default.MoreVert, tr("More")) }
                                DropdownMenu(expanded = showMore, onDismissRequest = { showMore = false }) {
                                    DropdownMenuItem(
                                        text = { Text(tr("Select all")) },
                                        onClick = { showMore = false; vm.selectAll() },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(tr("Mark as read")) },
                                        onClick = { showMore = false; vm.markSelectedSeen(true) },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(tr("Mark as unread")) },
                                        onClick = { showMore = false; vm.markSelectedSeen(false) },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(tr("Star or unstar")) },
                                        onClick = { showMore = false; vm.starSelected() },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(tr("Snooze…")) },
                                        onClick = { showMore = false; showSnooze = true },
                                    )
                                    if (selectedAccounts.size == 1) {
                                        DropdownMenuItem(
                                            text = { Text(tr("Move to…")) },
                                            onClick = { showMore = false; showMove = true },
                                        )
                                    }
                                }
                            }
                        },
                    )
                    searching -> {
                        val focus = remember { FocusRequester() }
                        LaunchedEffect(Unit) { focus.requestFocus() }
                        TopAppBar(
                            title = {
                                TextField(
                                    value = state.query,
                                    onValueChange = vm::setQuery,
                                    placeholder = { Text(tr("Search sender, subject")) },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    keyboardActions = KeyboardActions(onSearch = { vm.submitSearch() }),
                                    colors = TextFieldDefaults.colors(
                                        focusedContainerColor = Color.Transparent,
                                        unfocusedContainerColor = Color.Transparent,
                                        focusedIndicatorColor = Color.Transparent,
                                        unfocusedIndicatorColor = Color.Transparent,
                                    ),
                                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                                )
                            },
                            navigationIcon = {
                                IconButton(onClick = {
                                    searching = false
                                    if (state.query.isNotEmpty()) vm.clearSearch()
                                }) { Icon(Icons.Default.Close, tr("Close search")) }
                            },
                            actions = {
                                FilterChip(
                                    selected = state.searchBody,
                                    onClick = { vm.setSearchBody(!state.searchBody) },
                                    label = { Text(tr("Body")) },
                                    modifier = Modifier.padding(end = 8.dp),
                                )
                            },
                        )
                    }
                    else -> TopAppBar(
                        title = { Text(title) },
                        navigationIcon = {
                            IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                Icon(Icons.Default.Menu, tr("Folders"))
                            }
                        },
                        actions = {
                            IconButton(onClick = { searching = true }) { Icon(Icons.Default.Search, tr("Search")) }
                        },
                    )
                }
            },
            floatingActionButton = {
                if (!selecting) {
                    ExtendedFloatingActionButton(
                        onClick = vm::newMail,
                        icon = { Icon(Icons.Default.Edit, null) },
                        text = { Text(tr("Compose")) },
                    )
                }
            },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MailFilter.entries.forEach { f ->
                        FilterChip(
                            selected = state.filter == f,
                            onClick = { vm.setFilter(f) },
                            label = {
                                Text(
                                    when (f) {
                                        MailFilter.ALL -> tr("All")
                                        MailFilter.UNREAD -> tr("Unread")
                                        MailFilter.FLAGGED -> tr("Starred")
                                    }
                                )
                            },
                        )
                    }
                }

                if (state.offline) {
                    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.Default.CloudOff, null, Modifier.size(16.dp))
                            Text(tr("Offline. Showing saved messages."), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }

                val groups = remember(state.headers, state.settings.threading) {
                    groupThreads(state.headers, state.settings.threading)
                }

                PullToRefreshBox(
                    isRefreshing = state.listLoading && state.headers.isNotEmpty(),
                    onRefresh = vm::reload,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) {
                    if (state.headers.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            if (state.listLoading) {
                                CircularProgressIndicator()
                            } else {
                                Text(
                                    if (state.query.isNotEmpty() || state.filter != MailFilter.ALL) tr("No matching messages")
                                    else tr("This folder is empty"),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    } else {
                        LazyColumn(Modifier.fillMaxSize()) {
                            items(groups, key = { it.first().listKey }) { group ->
                                val keys = group.map { it.key }
                                MailRow(
                                    group = group,
                                    selected = keys.all { it in state.selected },
                                    selecting = selecting,
                                    accountLabel = if (unified && state.accounts.size > 1) {
                                        vm.accountEmail(group.first().accountId).substringBefore('@')
                                    } else {
                                        null
                                    },
                                    canArchive = vm.hasArchive(group.first().accountId),
                                    vm = vm,
                                    onClick = {
                                        when {
                                            selecting -> vm.toggleSelect(keys)
                                            group.size > 1 -> vm.openThread(group)
                                            else -> vm.openMessage(group.first())
                                        }
                                    },
                                    onLongClick = { vm.toggleSelect(keys) },
                                )
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                            }
                            if (state.hasMore) {
                                item {
                                    LaunchedEffect(state.headers.size) { vm.loadMore() }
                                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                    }
                                }
                            }
                            item { Spacer(Modifier.height(88.dp)) }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun MailRow(
    group: List<MailHeader>,
    selected: Boolean,
    selecting: Boolean,
    accountLabel: String?,
    canArchive: Boolean,
    vm: MailViewModel,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val current by rememberUpdatedState(group)
    val swipeState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            val keys: List<MsgKey> = current.map { it.key }
            when (value) {
                SwipeToDismissBoxValue.StartToEnd ->
                    if (canArchive) vm.archiveKeys(keys) else vm.markSeen(keys, current.any { !it.seen })
                SwipeToDismissBoxValue.EndToStart -> vm.deleteKeys(keys)
                SwipeToDismissBoxValue.Settled -> Unit
            }
            // The row leaves the list when the action removes it; otherwise it snaps back.
            false
        },
    )

    SwipeToDismissBox(
        state = swipeState,
        enableDismissFromStartToEnd = !selecting,
        enableDismissFromEndToStart = !selecting,
        backgroundContent = {
            val direction = swipeState.dismissDirection
            val (color, icon, align) = when (direction) {
                SwipeToDismissBoxValue.StartToEnd -> Triple(
                    MaterialTheme.colorScheme.primaryContainer,
                    if (canArchive) Icons.Default.Archive else Icons.Default.Check,
                    Alignment.CenterStart,
                )
                SwipeToDismissBoxValue.EndToStart -> Triple(
                    MaterialTheme.colorScheme.errorContainer,
                    Icons.Default.Delete,
                    Alignment.CenterEnd,
                )
                else -> Triple(Color.Transparent, Icons.Default.Check, Alignment.CenterStart)
            }
            Box(
                Modifier.fillMaxSize().background(color).padding(horizontal = 24.dp),
                contentAlignment = align,
            ) {
                if (direction != SwipeToDismissBoxValue.Settled) Icon(icon, null)
            }
        },
    ) {
        MailRowContent(group, selected, accountLabel, vm, onClick, onLongClick)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MailRowContent(
    group: List<MailHeader>,
    selected: Boolean,
    accountLabel: String?,
    vm: MailViewModel,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val h = group.first()
    val unread = group.any { !it.seen }
    val weight = if (unread) FontWeight.Bold else FontWeight.Normal
    val surface = MaterialTheme.colorScheme.surface
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else surface)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Avatar(h.from, selected)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    h.from + if (group.size > 1) "  (${group.size})" else "",
                    fontWeight = weight,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    formatListDate(h.dateMillis),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    h.subject,
                    fontWeight = weight,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (group.any { it.hasAttachment }) {
                    Icon(
                        Icons.Default.AttachFile,
                        contentDescription = tr("Has attachment"),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (accountLabel != null) {
                Text(
                    accountLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        val starred = group.any { it.flagged }
        IconButton(onClick = {
            vm.setStar(group.map { it.key }, !starred)
        }) {
            Icon(
                if (starred) Icons.Default.Star else Icons.Default.StarBorder,
                contentDescription = if (starred) tr("Remove star") else tr("Add star"),
                tint = if (starred) Color(0xFFF4B400) else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Avatar(name: String, selected: Boolean) {
    val palette = listOf(
        Color(0xFF5C6BC0), Color(0xFF26A69A), Color(0xFFEF6C00), Color(0xFF8E24AA),
        Color(0xFF3949AB), Color(0xFF00897B), Color(0xFFD81B60), Color(0xFF6D4C41),
    )
    val bg = if (selected) MaterialTheme.colorScheme.primary
    else palette[(name.hashCode() and Int.MAX_VALUE) % palette.size]
    Box(
        Modifier.size(40.dp).clip(CircleShape).background(bg),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.onPrimary)
        } else {
            Text(
                name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
            )
        }
    }
}
