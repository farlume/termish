package dev.termish.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Monitor
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.ui.theme.Corners
import dev.termish.ui.theme.Sizes
import dev.termish.ui.theme.Spacing
import dev.termish.ui.theme.StatusColors
import dev.termish.util.monospaceFontFamily
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun WorkspaceScreen(
    state: WorkspaceState,
    hosts: List<Host>,
    repository: HostRepository,
    sessions: List<HostSessionItem>,
    foreground: Boolean,
    onAddHost: () -> Unit,
    onConnect: (Host) -> Unit,
    onManage: (Host) -> Unit,
    onScreen: (Host) -> Unit,
    onPreview: (WorkspaceTarget) -> Unit,
    onAttach: (WorkspaceTarget) -> Unit,
    onOpen: (HostSessionItem) -> Unit,
    onClose: (HostSessionItem) -> Unit,
) {
    val s = LocalAppStrings.current
    val w = s.workspace
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val selected = hosts.firstOrNull { it.id == state.selectedHost }
    val visible = if (selected == null) hosts else listOf(selected)
    val filtered = sessions.filter { selected == null || it.hostId == selected.id }
    val controllers = sessions.filterIsInstance<HostSessionItem.Terminal>().map { it.controller }
    var search by remember(state.connections) { mutableStateOf(state.query.isNotEmpty()) }
    var refresh by remember { mutableIntStateOf(0) }
    var create by remember { mutableStateOf<Pair<Host, NewTerminalTarget>?>(null) }
    val sources = hosts.associate { host -> host.id to state.source(host, controllers) }
    val connected = visible.filter { sources[it.id] != null }
    val targets = workspaceTargets(connected, state.snapshots, selected?.id, state.query)
    val alerts = targets.filter { it.attention }
    val colors = MaterialTheme.colorScheme

    // 每台主机各自轮询。一个超时的 NAS 不会阻塞其他主机；切后台与预览时暂停。
    if (foreground && !state.connections && !state.busy) {
        connected.forEach { host ->
            val source = sources[host.id] ?: return@forEach
            key(host.id) {
                var handledRefresh by remember(source) { mutableIntStateOf(refresh) }
                LaunchedEffect(source, refresh) {
                    // 重进 Tab 只补到下一次轮询，手动刷新立刻执行。
                    if (handledRefresh == refresh) delay(state.refreshIn(host, source))
                    handledRefresh = refresh
                    if (state.snapshots[host.id] == null) state.snapshots[host.id] = WorkspaceSnapshot(loading = true)
                    while (true) {
                        try {
                            val rows = state.inspect(source)
                            if (source !== state.source(host, controllers)) break
                            state.update(host, source, rows)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (source !== state.source(host, controllers)) break
                            state.snapshots[host.id] = WorkspaceSnapshot(failure = e.message.orEmpty())
                            break
                        }
                        delay(WORKSPACE_REFRESH_MS)
                    }
                }
            }
        }
    }
    if (search) {
        PlatformBackHandler(enabled = true) {
            search = false
            state.query = ""
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            TermishLargeHeader(w.title) {
                IconButton(onClick = {
                    search = !search
                    state.query = ""
                }) {
                    Icon(if (search) Icons.Default.Close else Icons.Default.Search, w.search)
                }
                if (!state.connections) {
                    IconButton(onClick = { refresh++ }) { Icon(Icons.Default.Refresh, w.refresh) }
                }
            }
            Column(Modifier.padding(horizontal = Spacing.Lg)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Corners.Md))
                        .background(colors.surfaceVariant)
                        .padding(Spacing.Xs),
                ) {
                    fun switch(connections: Boolean) {
                        state.connections = connections
                        state.query = ""
                        search = false
                    }
                    WorkspaceSegment(s.hostsActionHerdrApp, !state.connections) { switch(false) }
                    WorkspaceSegment(w.connections + " · " + filtered.size, state.connections) { switch(true) }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    WorkspaceHostPicker(hosts, selected, modifier = Modifier.weight(1f)) {
                        state.selectedHost = it?.id
                    }
                    if (!state.connections && connected.isNotEmpty()) {
                        Text("${w.online} ${connected.size}", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    }
                }
                if (search) {
                    OutlinedTextField(
                        state.query,
                        { state.query = it },
                        singleLine = true,
                        placeholder = { Text(if (state.connections) s.connSearch else w.search) },
                        modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.Sm),
                    )
                }
            }
            if (state.connections) {
                ConnectionsScreen(
                    sessions = filtered,
                    query = state.query,
                    onOpen = onOpen,
                    onClose = onClose,
                )
            } else {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = Spacing.Lg, end = Spacing.Lg, bottom = Spacing.Xl),
                    verticalArrangement = Arrangement.spacedBy(Spacing.Sm),
                ) {
                    if (alerts.isNotEmpty()) {
                        item { WorkspaceLabel(w.attention, alerts.size) }
                        items(alerts, key = { "alert:${it.host.id}:${it.item.address}" }) { target ->
                            AttentionRow(target) { onPreview(target) }
                        }
                    }
                    if (connected.isEmpty() && state.query.isBlank()) {
                        item {
                            Text(
                                w.emptyHelp,
                                color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(vertical = Spacing.Md),
                            )
                        }
                    }
                    if (hosts.isEmpty()) {
                        item { Button(onClick = onAddHost) { Text(s.hostsAdd) } }
                    }
                    if (state.query.isNotBlank() && targets.isEmpty() && visible.none { it.displayName.contains(state.query, true) }) {
                        item { Text(s.connNoMatch, color = colors.onSurfaceVariant) }
                    }
                    connected.forEach { host ->
                        val snapshot = state.snapshots[host.id]
                        val list = targets.filter { it.host.id == host.id }
                        val ctrl = controllers.lastOrNull { it.launchHerdrApp && it.host.id == host.id }
                        if (state.query.isNotBlank() && list.isEmpty()) return@forEach
                        item("host:${host.id}") {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Dns, null, Modifier.size(Sizes.IconSmall), tint = colors.primary)
                                Text(
                                    host.displayName,
                                    modifier = Modifier.weight(1f).padding(start = Spacing.Sm),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val screen = sessions.filterIsInstance<HostSessionItem.Screen>().firstOrNull { it.hostId == host.id }
                                if (host.jumpHostId == null || screen != null) {
                                    IconButton(onClick = { if (screen != null) onOpen(screen) else onScreen(host) }) {
                                        Icon(
                                            Icons.Default.Monitor,
                                            "${host.displayName} · ${s.screen.menuLabel}",
                                            tint = if (screen?.isConnected == true) colors.primary else colors.onSurfaceVariant,
                                        )
                                    }
                                }
                                when {
                                    snapshot == null || snapshot.loading -> CircularProgressIndicator(Modifier.size(Sizes.IconSmall))
                                    snapshot.failure != null -> TextButton(onClick = { onManage(host) }) { Text(w.manage) }
                                    else ->
                                        TextButton(onClick = { create = host to NewTerminalTarget(null, null, "~", "1") }) {
                                            Icon(Icons.Default.Add, null, Modifier.size(Sizes.IconSmall))
                                            Text(w.newProject)
                                        }
                                }
                                if (state.control(host) != null) {
                                    IconButton(onClick = { state.release(host.id) }) { Icon(Icons.Default.LinkOff, s.connDisconnect) }
                                }
                            }
                        }
                        if (snapshot?.failure != null || (snapshot?.loading == false && list.isEmpty())) {
                            item {
                                val value =
                                    when (snapshot.failure) {
                                        "HC_MISSING" -> w.missing
                                        null -> w.empty
                                        else -> w.unavailable
                                    }
                                Text(value, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                            }
                        }
                        val projects = list.groupBy { it.item.spaceId.ifBlank { it.item.spaceName } }
                        projects.forEach { (id, project) ->
                            item("project:${host.id}:$id") {
                                ProjectCard(project, ctrl?.herdrAppAddress, onPreview, onAttach) {
                                    val lead = project.first().item
                                    create = host to
                                        NewTerminalTarget(
                                            lead.spaceName,
                                            lead.spaceId.ifEmpty { null },
                                            lead.cwd.ifBlank { "~" },
                                            "${project.size + 1}",
                                        )
                                }
                            }
                        }
                    }
                    val others = visible.filter { sources[it.id] == null && (it.displayName.contains(state.query, true) || it.hostname.contains(state.query, true)) }
                    if (connected.isNotEmpty() && others.isNotEmpty()) item { WorkspaceLabel(w.disconnected, others.size) }
                    items(others, key = { "offline:${it.id}" }) { host ->
                        val pending = state.connecting == host.id
                        val failed = state.snapshots[host.id]?.failure != null
                        val old = controllers.lastOrNull { it.launchHerdrApp && it.host.id == host.id }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(Corners.Md))
                                .background(colors.surface)
                                .padding(start = Spacing.Md, end = Spacing.Xs, top = Spacing.Sm, bottom = Spacing.Sm),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Default.Dns, null, Modifier.size(Sizes.IconSmall), tint = colors.onSurfaceVariant)
                            Column(Modifier.weight(1f).padding(horizontal = Spacing.Md)) {
                                Text(host.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    if (failed) w.unavailable else "${host.username}@${host.hostname}:${host.port}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (failed) colors.error else colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (pending) {
                                CircularProgressIndicator(Modifier.size(Sizes.IconSmall))
                            } else {
                                if (old?.herdrAppAddress != null) {
                                    TextButton(onClick = { onOpen(HostSessionItem.Terminal(old)) }) {
                                        Text(w.resume)
                                    }
                                }
                                TextButton(onClick = { onConnect(host) }, enabled = state.connecting == null && !state.busy) {
                                    Text(
                                        if (host.jumpHostId != null) {
                                            w.openTerminal
                                        } else if (failed) {
                                            s.screen.reconnect
                                        } else {
                                            w.connect
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (state.busy) {
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(250)
                slow = true
            }
            if (slow) LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth())
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
    }
    create?.let { (host, target) ->
        NewHerdrSessionDialog(host, target, state.busy, onDismiss = { create = null }) { space, tab, cwd, cmd ->
            if (state.busy) return@NewHerdrSessionDialog
            val ssh = sources[host.id] ?: return@NewHerdrSessionDialog
            state.busy = true
            create = null
            scope.launch {
                val result =
                    try {
                        HerdrCoreManager
                            .spawnTerminal(
                                host,
                                repository,
                                cwd,
                                cmd,
                                space,
                                tab,
                                target.fixedSpaceId,
                                activeSession = ssh,
                            ).getOrThrow()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        scope.launch { snack.showSnackbar(e.message ?: w.unavailable) }
                        return@launch
                    } finally {
                        state.busy = false
                    }
                if (ssh !== state.source(host, controllers)) return@launch
                state.update(host, ssh, result.terminals)
                val opened = result.createdItem
                if (opened != null) onAttach(WorkspaceTarget(host, opened)) else refresh++
            }
        }
    }
}

@Composable
private fun RowScope.WorkspaceSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .weight(1f)
            .clip(RoundedCornerShape(Corners.Sm))
            .background(if (selected) colors.surface else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = Spacing.Sm),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) colors.primary else colors.onSurfaceVariant,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
internal fun WorkspaceHostPicker(
    hosts: List<Host>,
    selected: Host?,
    modifier: Modifier = Modifier,
    onSelect: (Host?) -> Unit,
) {
    val w = LocalAppStrings.current.workspace
    WorkspaceHostMenu(hosts, selected, modifier, onSelect) { show ->
        Row(
            Modifier.heightIn(min = Sizes.TouchTarget).clickable(onClick = show),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                selected?.displayName ?: w.allHosts,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Icon(Icons.Default.ExpandMore, w.allHosts, Modifier.size(Sizes.IconSmall))
        }
    }
}

@Composable
internal fun WorkspaceHostMenu(
    hosts: List<Host>,
    selected: Host?,
    modifier: Modifier,
    onSelect: (Host?) -> Unit,
    trigger: @Composable (() -> Unit) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val w = LocalAppStrings.current.workspace
    Box(modifier) {
        trigger { menu = true }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            (listOf<Host?>(null) + hosts).forEach { host ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(host?.displayName ?: w.allHosts, fontWeight = FontWeight.Medium)
                            if (host != null) Text("${host.username}@${host.hostname}:${host.port}", style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    trailingIcon = { if (selected?.id == host?.id) Icon(Icons.Default.Check, null) },
                    onClick = {
                        menu = false
                        onSelect(host)
                    },
                )
            }
        }
    }
}

@Composable
private fun WorkspaceLabel(
    title: String,
    count: Int,
) {
    Text(
        "$title  $count",
        modifier = Modifier.padding(top = Spacing.Sm),
        fontWeight = FontWeight.SemiBold,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun AttentionRow(
    target: WorkspaceTarget,
    onClick: () -> Unit,
) {
    val w = LocalAppStrings.current.workspace
    val colors = MaterialTheme.colorScheme
    val tint = attentionTint(target.item)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Corners.Md))
            .background(colors.surface)
            .clickable(onClick = onClick)
            .padding(Spacing.Md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.Md),
    ) {
        Icon(Icons.Default.ErrorOutline, null, Modifier.size(Sizes.IconMedium), tint = tint)
        Column(Modifier.weight(1f)) {
            Text(target.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                "${target.host.displayName} · ${target.item.agent} · ${w.status(target.item.effectiveStatus)}",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(w.view, color = colors.primary, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun attentionTint(item: HerdrTerminalItem) =
    when (item.effectiveStatus.lowercase()) {
        "blocked" -> StatusColors.Warning
        "error" -> MaterialTheme.colorScheme.error
        "working" -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

@Composable
private fun ProjectCard(
    project: List<WorkspaceTarget>,
    lastAddress: String?,
    onPreview: (WorkspaceTarget) -> Unit,
    onAttach: (WorkspaceTarget) -> Unit,
    onAdd: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val w = LocalAppStrings.current.workspace
    val lead = project.first().item
    var open by rememberSaveable { mutableStateOf(true) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(Corners.Md)).background(colors.surface)) {
        Row(
            Modifier.fillMaxWidth().clickable { open = !open }.padding(start = Spacing.Md),
            horizontalArrangement = Arrangement.spacedBy(Spacing.Sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.FolderOpen, null, Modifier.size(Sizes.IconSmall), tint = colors.primary)
            Text(
                lead.spaceName,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.SemiBold,
            )
            Text(project.size.toString(), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, Modifier.size(Sizes.IconSmall))
            IconButton(onClick = onAdd) { Icon(Icons.Default.Add, w.newSession, Modifier.size(Sizes.IconSmall)) }
        }
        if (open) {
            project.forEach { target ->
                val item = target.item
                HorizontalDivider(Modifier.padding(start = Spacing.Md), color = colors.outlineVariant)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { if (target.attention) onPreview(target) else onAttach(target) }
                        .padding(start = Spacing.Lg, top = Spacing.Xs, bottom = Spacing.Xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.Sm),
                ) {
                    Box(Modifier.size(Spacing.Sm).clip(CircleShape).background(attentionTint(item)))
                    Column(Modifier.weight(1f)) {
                        Text(
                            item.tabName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = monospaceFontFamily(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            listOfNotNull(item.agent.takeIf { it.isNotBlank() }, w.lastUsed.takeIf { item.address == lastAddress })
                                .joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(w.status(item.effectiveStatus), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    IconButton(onClick = { onPreview(target) }) {
                        Icon(Icons.Default.Visibility, w.readOnly, Modifier.size(Sizes.IconSmall), tint = colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
