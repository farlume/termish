package dev.termish.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.ssh.AuthPrompt
import dev.termish.ssh.SshSession
import dev.termish.ui.theme.Sizes
import dev.termish.ui.theme.Spacing
import dev.termish.ui.theme.StatusColors
import dev.termish.ui.theme.TerminalTheme
import dev.termish.util.monospaceFontFamily
import kotlinx.coroutines.launch

/** 从当前终端主题推导 Herdr App 顶栏与 switch 面板配色，深浅终端主题自动融合。 */
private data class HerdrSurfacePalette(
    val barBg: Color,
    val panelBg: Color,
    val selectedBg: Color,
    val buttonBg: Color,
    val divider: Color,
    val rowDivider: Color,
    val primaryText: Color,
    val secondaryText: Color,
    val mutedText: Color,
    val accent: Color,
    val danger: Color,
)

@Composable
private fun rememberHerdrPalette(theme: TerminalTheme): HerdrSurfacePalette {
    val bg = theme.background()
    val fg = theme.foreground()
    val accent = MaterialTheme.colorScheme.primary
    val danger = MaterialTheme.colorScheme.error
    val isDark = bg.luminance() < 0.5f
    return remember(bg, fg, accent, danger, isDark) {
        HerdrSurfacePalette(
            barBg = lerp(bg, fg, if (isDark) 0.07f else 0.05f),
            panelBg = lerp(bg, fg, if (isDark) 0.035f else 0.025f),
            selectedBg = fg.copy(alpha = if (isDark) 0.11f else 0.09f),
            buttonBg = fg.copy(alpha = if (isDark) 0.06f else 0.05f),
            divider = fg.copy(alpha = 0.12f),
            rowDivider = fg.copy(alpha = 0.07f),
            primaryText = fg.copy(alpha = 0.94f),
            secondaryText = fg.copy(alpha = 0.62f),
            mutedText = fg.copy(alpha = 0.42f),
            accent = accent,
            danger = danger,
        )
    }
}

private fun herdrStatusDotColor(
    status: String,
    palette: HerdrSurfacePalette,
): Color =
    when (status.lowercase()) {
        "blocked" -> StatusColors.Warning
        "error" -> StatusColors.Error
        "working" -> StatusColors.Connected
        else -> palette.mutedText
    }

private fun spacePriorityStatus(items: List<HerdrTerminalItem>): String {
    var best = ""
    var bestRank = 0
    for (item in items) {
        val st = item.effectiveStatus.lowercase()
        val rank =
            when (st) {
                "blocked" -> 4
                "error" -> 3
                "working" -> 2
                else -> 1
            }
        if (rank > bestRank) {
            bestRank = rank
            best = st
        }
    }
    return best
}

/**
 * 终端页 Tab 栏正下方的 Herdr App 状态条：
 * - 收起态：左侧两行紧凑信息（`● workspace` + `tab`、全局活跃 agent 汇总 `1 working`），右侧通高 `switch` 大热区按钮；
 * - 展开态：左侧 `switch`、右侧 `close ×`。
 * 配色跟随当前 [TerminalTheme]。
 */
@Composable
fun HerdrInlineStatusBar(
    spaceName: String,
    tabName: String,
    activeStatus: String,
    summary: HerdrAgentSummary,
    theme: TerminalTheme,
    isSwitchOpen: Boolean = false,
    sizeMismatch: Boolean = false,
    onFit: () -> Unit = {},
    host: Host,
    hosts: List<Host>,
    onWorkspace: (Host?) -> Unit,
    onSwitch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val w = LocalAppStrings.current.workspace
    val palette = rememberHerdrPalette(theme)
    val mono = monospaceFontFamily()
    Column(modifier.fillMaxWidth().background(palette.barBg)) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isSwitchOpen) {
                Box(
                    Modifier
                        .weight(1f)
                        .padding(horizontal = Spacing.Md, vertical = Spacing.Md),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = w.sessions,
                        color = palette.primaryText,
                        style = MaterialTheme.typography.labelLarge,
                        fontFamily = mono,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            } else {
                WorkspaceHostMenu(hosts, host, Modifier.weight(1f), onWorkspace) { show ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clickable(onClick = show)
                            .padding(horizontal = Spacing.Md, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier
                                    .size(Spacing.Sm)
                                    .clip(CircleShape)
                                    .background(herdrStatusDotColor(activeStatus, palette)),
                            )
                            Spacer(Modifier.width(Spacing.Sm))
                            Text(
                                text = spaceName,
                                color = palette.primaryText,
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = mono,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (tabName.isNotEmpty()) {
                                Spacer(Modifier.width(Spacing.Sm))
                                Text(
                                    text = tabName,
                                    color = palette.secondaryText,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = mono,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (summary.total > 0 || host.displayName.isNotBlank()) {
                            val summaryColor =
                                when {
                                    summary.blocked > 0 -> StatusColors.Warning
                                    summary.error > 0 -> StatusColors.Error
                                    summary.working > 0 -> StatusColors.Connected
                                    else -> palette.secondaryText
                                }
                            Text(
                                text = listOf("${host.displayName} ▾", w.summary(summary)).filter { it.isNotBlank() }.joinToString(" · "),
                                color = summaryColor,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = mono,
                                fontWeight = if (summary.hasAlert || summary.hasWorking) FontWeight.Medium else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            if (!isSwitchOpen && sizeMismatch) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .width(Sizes.BorderThin)
                        .background(palette.divider),
                )
                Box(
                    Modifier
                        .fillMaxHeight()
                        .background(StatusColors.Warning.copy(alpha = 0.14f))
                        .clickable(onClick = onFit)
                        .padding(horizontal = Spacing.Md, vertical = Spacing.Sm),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = w.fit,
                        color = StatusColors.Warning,
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = mono,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
            Box(
                Modifier
                    .fillMaxHeight()
                    .width(Sizes.BorderThin)
                    .background(palette.divider),
            )
            Box(
                Modifier
                    .fillMaxHeight()
                    .background(palette.buttonBg)
                    .clickable(onClick = onSwitch)
                    .padding(horizontal = Spacing.Lg, vertical = Spacing.Sm),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (isSwitchOpen) w.close else w.switch,
                    color = if (isSwitchOpen) palette.danger else palette.accent,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = mono,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
        HorizontalDivider(color = palette.divider)
    }
}

internal data class NewTerminalTarget(
    val fixedSpaceName: String?,
    val fixedSpaceId: String?,
    val initialCwd: String,
    val initialTab: String,
)

/**
 * 原生 Herdr App（herdr-core）Switch 面板：
 * 嵌入在终端画布区内（保留顶部 Tab 栏与底部快捷键栏），配色跟随当前 [TerminalTheme]。
 * 采用 `agents` → `spaces` → `tabs`（仅当前空间）→ `actions` 分层结构，
 * 1 次点按原地切换 pane、图标或长按进入只读镜像、关闭前二次确认防误杀。
 */
@Composable
fun HerdrSpacesScreen(
    host: Host,
    repository: HostRepository,
    theme: TerminalTheme,
    onAttach: (HerdrTerminalItem, Boolean) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    activeAddress: String? = null,
    onReattach: () -> Unit = {},
    onTerminalsUpdated: (List<HerdrTerminalItem>) -> Unit = {},
    onActiveTerminalClosed: (HerdrTerminalItem?) -> Unit = {},
    activeSessionProvider: () -> SshSession? = { null },
    awaitingAuth: Boolean = false,
    onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
) {
    val s = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val w = LocalAppStrings.current.workspace
    val palette = rememberHerdrPalette(theme)
    val mono = monospaceFontFamily()

    var terminals by remember(host.id) { mutableStateOf(HerdrCoreManager.cachedTerminals(host.id)) }
    var loading by remember(host.id) { mutableStateOf(terminals.isEmpty()) }
    var installing by remember { mutableStateOf(false) }
    var spawning by remember(host.id) { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var selectedSpace by remember(host.id) { mutableStateOf<String?>(null) }
    var pendingKill by remember { mutableStateOf<HerdrTerminalItem?>(null) }
    var newDialogTarget by remember { mutableStateOf<NewTerminalTarget?>(null) }

    fun applyTerminals(list: List<HerdrTerminalItem>) {
        terminals = list
        onTerminalsUpdated(list)
    }

    fun refresh(silent: Boolean = false) {
        scope.launch {
            if (!silent) loading = true
            error = null
            HerdrCoreManager
                .listTerminals(
                    host = host,
                    repository = repository,
                    activeSession = activeSessionProvider(),
                    onAuthPrompt = onAuthPrompt,
                ).onSuccess { applyTerminals(it) }
                .onFailure { error = it.message ?: "Failed to query hc" }
            loading = false
        }
    }

    LaunchedEffect(host.id, awaitingAuth) {
        if (awaitingAuth) {
            if (terminals.isEmpty()) loading = true
            error = null
        } else {
            refresh(silent = terminals.isNotEmpty())
        }
    }

    Box(
        modifier
            .fillMaxSize()
            .background(palette.panelBg),
    ) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    loading && terminals.isEmpty() -> {
                        CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }
                    error != null && terminals.isEmpty() -> {
                        val missingHc = error?.contains("未安装 herdr-core") == true
                        Column(
                            Modifier.align(Alignment.Center).padding(Spacing.Xl),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(Spacing.Md),
                        ) {
                            Text(error.orEmpty(), color = palette.danger, fontFamily = mono)
                            if (installing) {
                                CircularProgressIndicator(Modifier.size(28.dp))
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.Sm)) {
                                    if (missingHc) {
                                        OutlinedButton(
                                            onClick = {
                                                scope.launch {
                                                    installing = true
                                                    HerdrCoreManager
                                                        .installHerdrCore(
                                                            host = host,
                                                            repository = repository,
                                                            activeSession = activeSessionProvider(),
                                                            onAuthPrompt = onAuthPrompt,
                                                        ).onSuccess { snackbar.showSnackbar("herdr-core 安装完成") }
                                                        .onFailure { snackbar.showSnackbar(it.message ?: "安装失败") }
                                                    installing = false
                                                    refresh()
                                                }
                                            },
                                        ) {
                                            Text(w.install)
                                        }
                                    }
                                    OutlinedButton(onClick = { refresh() }) {
                                        Text(s.screen.reconnect)
                                    }
                                }
                            }
                        }
                    }
                    else -> {
                        val agents = remember(terminals) { terminals.filter { it.isCodingAgent } }
                        val agentCountBySpace = remember(agents) { agents.groupingBy { it.spaceName }.eachCount() }
                        val bySpace = remember(terminals) { terminals.groupBy { it.spaceName } }
                        val activeItem =
                            remember(terminals, activeAddress) {
                                activeAddress?.let { addr -> terminals.firstOrNull { it.address == addr } }
                                    ?: terminals.firstOrNull()
                            }
                        val effectiveSpace =
                            selectedSpace?.takeIf { it in bySpace }
                                ?: activeItem?.spaceName?.takeIf { it in bySpace }
                                ?: bySpace.keys.firstOrNull()
                        val activeSpaceItems = effectiveSpace?.let { bySpace[it] }.orEmpty()
                        val effectiveSpaceId = activeSpaceItems.firstOrNull { it.spaceId.isNotBlank() }?.spaceId
                        val effectiveSpaceCwd = activeSpaceItems.firstOrNull()?.cwd.orEmpty()

                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(vertical = Spacing.Xs),
                        ) {
                            if (agents.isNotEmpty()) {
                                SwitchSectionHeader(title = "Agents", palette = palette, mono = mono)
                                agents.forEach { item ->
                                    val multiInSpace = (agentCountBySpace[item.spaceName] ?: 0) > 1
                                    SwitchTerminalRow(
                                        title = if (multiInSpace) "${item.spaceName} · ${item.tabName}" else item.spaceName,
                                        subtitle = "${w.status(item.effectiveStatus)} · ${item.agent}",
                                        status = item.effectiveStatus,
                                        selected = item.address == activeAddress,
                                        palette = palette,
                                        mono = mono,
                                        onClick = { observe -> onAttach(item, observe) },
                                        onMirror = { onAttach(item, true) },
                                        onKill = { pendingKill = item },
                                    )
                                }
                            }

                            SwitchSectionHeader(title = w.projects, palette = palette, mono = mono)
                            SwitchActionRow(
                                label = "+ ${w.newProject}",
                                color = palette.accent,
                                palette = palette,
                                mono = mono,
                                onClick = {
                                    if (spawning) return@SwitchActionRow
                                    newDialogTarget =
                                        NewTerminalTarget(
                                            fixedSpaceName = null,
                                            fixedSpaceId = null,
                                            initialCwd = "~",
                                            initialTab = "1",
                                        )
                                },
                            )
                            bySpace.forEach { (spaceName, items) ->
                                val lead = items.firstOrNull { it.address == activeAddress } ?: items.first()
                                val summarySub =
                                    if (items.size == 1) {
                                        "${lead.agent} · ${lead.tabName}"
                                    } else {
                                        "${lead.agent} · ${items.size} ${w.sessions}"
                                    }
                                SwitchSpaceRow(
                                    name = spaceName,
                                    subtitle = summarySub,
                                    status = spacePriorityStatus(items),
                                    selected = spaceName == effectiveSpace,
                                    palette = palette,
                                    mono = mono,
                                    onClick = {
                                        selectedSpace = spaceName
                                        if (items.size == 1) {
                                            onAttach(items[0], false)
                                        }
                                    },
                                )
                            }

                            if (effectiveSpace != null) {
                                SwitchSectionHeader(
                                    title = w.sessions,
                                    trailing = effectiveSpace,
                                    palette = palette,
                                    mono = mono,
                                )
                                SwitchActionRow(
                                    label = "+ ${w.newSession}",
                                    color = palette.accent,
                                    palette = palette,
                                    mono = mono,
                                    onClick = {
                                        if (spawning) return@SwitchActionRow
                                        newDialogTarget =
                                            NewTerminalTarget(
                                                fixedSpaceName = effectiveSpace,
                                                fixedSpaceId = effectiveSpaceId,
                                                initialCwd = effectiveSpaceCwd.ifEmpty { "~" },
                                                initialTab = "tab ${activeSpaceItems.size + 1}",
                                            )
                                    },
                                )
                                activeSpaceItems.forEach { item ->
                                    SwitchTerminalRow(
                                        title = item.tabName,
                                        subtitle = "${item.agent} · ${w.status(item.effectiveStatus)}",
                                        status = item.effectiveStatus,
                                        selected = item.address == activeAddress,
                                        palette = palette,
                                        mono = mono,
                                        onClick = { observe -> onAttach(item, observe) },
                                        onMirror = { onAttach(item, true) },
                                        onKill = { pendingKill = item },
                                    )
                                }
                            }

                            SwitchSectionHeader(title = w.actions, palette = palette, mono = mono)
                            SwitchMenuRow(
                                label = w.refresh,
                                icon = {
                                    Icon(
                                        Icons.Filled.Refresh,
                                        contentDescription = null,
                                        tint = palette.secondaryText,
                                        modifier = Modifier.size(Sizes.IconSmall),
                                    )
                                },
                                palette = palette,
                                mono = mono,
                                onClick = { refresh(silent = false) },
                            )
                            SwitchMenuRow(
                                label = w.reattach,
                                icon = null,
                                palette = palette,
                                mono = mono,
                                onClick = {
                                    onBack()
                                    onReattach()
                                },
                            )
                        }
                    }
                }
            }
        }
        SnackbarHost(snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }

    pendingKill?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingKill = null },
            title = { Text("${w.endRemote} ${target.spaceName} · ${target.tabName}") },
            text = {
                Text("${target.agent} (${target.effectiveStatus})")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingKill = null
                        scope.launch {
                            HerdrCoreManager
                                .killTerminal(
                                    host = host,
                                    repository = repository,
                                    address = target.address,
                                    activeSession = activeSessionProvider(),
                                    onAuthPrompt = onAuthPrompt,
                                ).onSuccess { updated ->
                                    applyTerminals(updated)
                                    if (target.address == activeAddress) {
                                        val next =
                                            updated.firstOrNull { it.spaceName == target.spaceName }
                                                ?: updated.firstOrNull()
                                        onActiveTerminalClosed(next)
                                    }
                                }.onFailure { snackbar.showSnackbar(it.message ?: "Kill failed") }
                        }
                    },
                ) {
                    Text(s.terminalConfirm, color = palette.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingKill = null }) {
                    Text(s.terminalCancel)
                }
            },
        )
    }

    newDialogTarget?.let { target ->
        NewHerdrSessionDialog(host, target, spawning, onDismiss = { newDialogTarget = null }) { space, tab, cwd, command ->
            if (spawning) return@NewHerdrSessionDialog
            spawning = true
            newDialogTarget = null
            scope.launch {
                try {
                    HerdrCoreManager
                        .spawnTerminal(
                            host,
                            repository,
                            cwd,
                            command,
                            space,
                            tab,
                            target.fixedSpaceId,
                            activeSessionProvider(),
                            onAuthPrompt,
                        ).onSuccess { result ->
                            applyTerminals(result.terminals)
                            result.createdItem?.let { created ->
                                selectedSpace = created.spaceName
                                onAttach(created, false)
                            }
                        }.onFailure { snackbar.showSnackbar(it.message ?: s.workspace.unavailable) }
                } finally {
                    spawning = false
                }
            }
        }
    }
}

@Composable
internal fun NewHerdrSessionDialog(
    host: Host,
    target: NewTerminalTarget,
    busy: Boolean,
    onDismiss: () -> Unit,
    onCreate: (String, String, String, String) -> Unit,
) {
    val s = LocalAppStrings.current
    val w = s.workspace
    var space by remember(target) { mutableStateOf(target.fixedSpaceName.orEmpty()) }
    var tab by remember(target) { mutableStateOf(target.initialTab) }
    var cwd by remember(target) { mutableStateOf(target.initialCwd) }
    var command by remember(target) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (target.fixedSpaceName == null) w.newProject else w.newSession) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.Sm)) {
                Text(
                    listOfNotNull(host.displayName, target.fixedSpaceName).joinToString(" / "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (target.fixedSpaceName == null) {
                    OutlinedTextField(space, { space = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(w.projectName) })
                }
                OutlinedTextField(tab, { tab = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(w.sessionName) })
                OutlinedTextField(cwd, { cwd = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(w.directory) })
                OutlinedTextField(command, { command = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text(w.command) })
            }
        },
        confirmButton = {
            TextButton(enabled = !busy && cwd.isNotBlank(), onClick = { onCreate(space, tab, cwd, command) }) { Text(w.create) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.terminalCancel) } },
    )
}

@Composable
private fun SwitchSectionHeader(
    title: String,
    palette: HerdrSurfacePalette,
    mono: FontFamily,
    trailing: String = "",
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.Lg, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = mono,
            color = palette.secondaryText,
        )
        if (trailing.isNotEmpty()) {
            Text(
                text = trailing,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = mono,
                color = palette.mutedText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    HorizontalDivider(color = palette.divider)
}

@Composable
private fun SwitchActionRow(
    label: String,
    color: Color,
    palette: HerdrSurfacePalette,
    mono: FontFamily,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.Lg, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            color = color,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = mono,
            fontWeight = FontWeight.Medium,
        )
    }
    HorizontalDivider(color = palette.rowDivider)
}

@Composable
private fun SwitchSpaceRow(
    name: String,
    subtitle: String,
    status: String,
    selected: Boolean,
    palette: HerdrSurfacePalette,
    mono: FontFamily,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) palette.selectedBg else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.Lg, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(Spacing.Sm)
                .clip(CircleShape)
                .background(herdrStatusDotColor(status, palette)),
        )
        Spacer(Modifier.width(Spacing.Md))
        Column(Modifier.weight(1f)) {
            Text(
                text = name,
                color = palette.primaryText,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = mono,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = mono,
                color = palette.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    HorizontalDivider(color = palette.rowDivider)
}

@Composable
private fun SwitchTerminalRow(
    title: String,
    subtitle: String,
    status: String,
    selected: Boolean,
    palette: HerdrSurfacePalette,
    mono: FontFamily,
    /** 参数 observe=true 表示只读镜像（不抢占其它客户端的视图）。 */
    onClick: (Boolean) -> Unit,
    onMirror: () -> Unit,
    onKill: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) palette.selectedBg else Color.Transparent)
            // 点按 = 原地接管；长按 / 点小眼睛 = 只读镜像回看
            .combinedClickable(
                onClick = { onClick(false) },
                onLongClick = { onClick(true) },
            ).padding(start = Spacing.Lg, end = Spacing.Xs, top = Spacing.Sm, bottom = Spacing.Sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(Spacing.Sm)
                .clip(CircleShape)
                .background(herdrStatusDotColor(status, palette)),
        )
        Spacer(Modifier.width(Spacing.Md))
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                color = palette.primaryText,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = mono,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = mono,
                color = palette.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onMirror, modifier = Modifier.size(34.dp)) {
            Icon(
                Icons.Filled.Visibility,
                contentDescription = null,
                tint = palette.secondaryText,
                modifier = Modifier.size(Sizes.IconSmall),
            )
        }
        IconButton(onClick = onKill, modifier = Modifier.size(34.dp)) {
            Icon(
                Icons.Filled.Close,
                contentDescription = null,
                tint = palette.mutedText,
                modifier = Modifier.size(Sizes.IconSmall),
            )
        }
    }
    HorizontalDivider(color = palette.rowDivider)
}

@Composable
private fun SwitchMenuRow(
    label: String,
    icon: (@Composable () -> Unit)?,
    palette: HerdrSurfacePalette,
    mono: FontFamily,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Spacing.Lg, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.Sm),
    ) {
        icon?.invoke()
        Text(
            text = label,
            color = palette.secondaryText,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = mono,
        )
    }
    HorizontalDivider(color = palette.rowDivider)
}
