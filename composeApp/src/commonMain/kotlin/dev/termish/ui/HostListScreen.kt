package dev.termish.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.LaptopMac
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhoneIphone
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.termish.data.ConnectionMode
import dev.termish.data.Host
import dev.termish.generated.resources.Res
import dev.termish.generated.resources.host_alma
import dev.termish.generated.resources.host_alpine
import dev.termish.generated.resources.host_arch
import dev.termish.generated.resources.host_centos
import dev.termish.generated.resources.host_cloud
import dev.termish.generated.resources.host_debian
import dev.termish.generated.resources.host_fedora
import dev.termish.generated.resources.host_fnos
import dev.termish.generated.resources.host_istoreos
import dev.termish.generated.resources.host_kali
import dev.termish.generated.resources.host_linux
import dev.termish.generated.resources.host_mac
import dev.termish.generated.resources.host_opensuse
import dev.termish.generated.resources.host_openwrt
import dev.termish.generated.resources.host_raspbian
import dev.termish.generated.resources.host_rocky
import dev.termish.generated.resources.host_synology
import dev.termish.generated.resources.host_ubuntu
import dev.termish.generated.resources.host_windows
import dev.termish.ssh.SftpSession
import dev.termish.ui.theme.Sizes
import dev.termish.ui.theme.StatusColors
import dev.termish.util.monospaceFontFamily
import kotlinx.coroutines.delay
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.painterResource

/** 首页卡片与连接页展示的会话能力。 */
sealed interface HostSessionItem {
    val hostId: String
    val createdAt: Long
    val isActive: Boolean
    val isConnecting: Boolean

    /** 真正已连上（CONNECTED）：连接中不算，首页统计与标签据此三态显示。 */
    val isConnected: Boolean

    data class Terminal(
        val controller: TerminalController,
    ) : HostSessionItem {
        override val hostId: String get() = controller.host.id
        override val createdAt: Long get() = controller.createdAt
        override val isActive: Boolean get() = isActiveStatus(controller.status)
        override val isConnecting: Boolean
            get() = controller.status == ConnStatus.CONNECTING || controller.status == ConnStatus.AUTH
        override val isConnected: Boolean get() = controller.status == ConnStatus.CONNECTED
    }

    data class Sftp(
        val host: Host,
        val session: SftpSession?,
        override val createdAt: Long,
    ) : HostSessionItem {
        override val hostId: String get() = host.id

        /** session=null 是进程重启后恢复的未连接条目：灰色断开态。 */
        override val isActive: Boolean get() = session != null
        override val isConnecting: Boolean get() = false
        override val isConnected: Boolean get() = session != null
    }

    data class Screen(
        val entry: ScreenSessionEntry,
    ) : HostSessionItem {
        override val hostId: String get() = entry.host.id
        override val createdAt: Long get() = entry.createdAt
        override val isActive: Boolean get() = true
        override val isConnecting: Boolean get() = entry.session == null
        override val isConnected: Boolean get() = entry.session != null
    }
}

/** 活跃会话判定：连接中/认证中/已连接都算（与连接页状态点同源）。 */
internal fun isActiveStatus(status: ConnStatus): Boolean = status == ConnStatus.CONNECTED || status == ConnStatus.CONNECTING || status == ConnStatus.AUTH

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostListScreen(
    hosts: List<Host>,
    hostSessions: Map<String, List<HostSessionItem>>,
    onAdd: () -> Unit,
    onEdit: (Host) -> Unit,
    onConnect: (Host) -> Unit,
    onOpenHerdr: (Host) -> Unit,
    onConnectBatch: (List<Host>) -> Unit,
    onDisconnect: (Host) -> Unit,
    onDelete: (Host) -> Unit,
    onOpenSession: (TerminalController) -> Unit,
    onOpenSftp: (Host, SftpSession?) -> Unit,
    onOpenScreenSession: (ScreenSessionEntry) -> Unit,
    onStartSftp: (Host) -> Unit,
    onOpenScreen: (Host) -> Unit,
    onCloseAllSessions: (Host) -> Unit,
    onImportHosts: (List<Host>) -> Unit = {},
    onOpenServices: (Host) -> Unit = {},
    onOpenHerdrApp: (Host) -> Unit = {},
) {
    val s = LocalAppStrings.current
    var query by remember { mutableStateOf("") }
    var searchExpanded by remember { mutableStateOf(false) }
    var importDialogOpen by remember { mutableStateOf(false) }
    var importConfigText by remember { mutableStateOf("") }
    val searchFocusRequester = remember { FocusRequester() }
    // 搜索展开后等入场动画开始再聚焦，键盘随之弹出
    LaunchedEffect(searchExpanded) {
        if (searchExpanded) {
            delay(150)
            searchFocusRequester.requestFocus()
        }
    }
    val filtered =
        hosts
            .filter { h ->
                query.isBlank() ||
                    h.name.contains(query, ignoreCase = true) ||
                    h.hostname.contains(query, ignoreCase = true) ||
                    h.username.contains(query, ignoreCase = true) ||
                    h.system.contains(query, ignoreCase = true) ||
                    h.tags.any { it.contains(query, ignoreCase = true) }
            }
            // 稳定顺序：按创建时间排（新主机追加在尾），不随最近连接重排——
            // 连接后回列表卡片位置不变，肌肉记忆可依赖（旧数据 createdAt=0 按名称兜底）
            .sortedWith(compareBy<Host> { it.createdAt }.thenBy { it.name.lowercase() })

    // 批处理（多选）模式：头像点击 / 长按卡片进入
    var selectionMode by remember { mutableStateOf(false) }
    val selected = remember { mutableStateMapOf<String, Host>() }

    fun enterSelection(host: Host) {
        selected.clear()
        selected[host.id] = host
        selectionMode = true
    }

    fun exitSelection() {
        selectionMode = false
        selected.clear()
    }

    // 多选模式下系统返回键先退出批处理，而不是退到桌面
    PlatformBackHandler(enabled = selectionMode, onBack = { exitSelection() })

    Scaffold(
        topBar = {
            if (selectionMode) {
                SelectionHeader(
                    count = selected.size,
                    onClose = { exitSelection() },
                    onEdit = {
                        selected.values.firstOrNull()?.let(onEdit)
                        exitSelection()
                    },
                    onSelectAll = { filtered.forEach { selected[it.id] = it } },
                    onConnect = {
                        onConnectBatch(selected.values.toList())
                        exitSelection()
                    },
                    onDisconnect = {
                        selected.values.forEach(onDisconnect)
                        exitSelection()
                    },
                    onRemove = {
                        selected.values.forEach(onDelete)
                        exitSelection()
                    },
                )
            } else {
                TermishLargeHeader(
                    title = s.appTabHosts,
                    actions = {
                        IconButton(onClick = { importDialogOpen = true }) {
                            Icon(
                                Icons.Filled.FolderOpen,
                                contentDescription = "Import SSH Config",
                            )
                        }
                        IconButton(
                            onClick = {
                                if (searchExpanded) {
                                    searchExpanded = false
                                    query = ""
                                } else {
                                    searchExpanded = true
                                }
                            },
                        ) {
                            Icon(
                                if (searchExpanded) Icons.Filled.Close else Icons.Filled.Search,
                                contentDescription = if (searchExpanded) s.navBack else s.hostsSearch,
                            )
                        }
                    },
                )
            }
        },
        floatingActionButton = {
            if (!selectionMode) {
                FloatingActionButton(
                    onClick = onAdd,
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    shape = RoundedCornerShape(16.dp),
                ) { Icon(Icons.Default.Add, s.hostsAdd) }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            AnimatedVisibility(
                visible = searchExpanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .focusRequester(searchFocusRequester),
                    placeholder = { Text(s.hostsSearch) },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(Icons.Filled.Close, contentDescription = s.navBack)
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                )
            }
            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (hosts.isEmpty()) s.hostsEmpty else s.hostsNoMatch,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(filtered, key = { it.id }) { host ->
                        val isSelected = host.id in selected
                        val sessions = hostSessions[host.id].orEmpty()
                        HostCard(
                            host = host,
                            sessions = sessions,
                            selectionMode = selectionMode,
                            selected = isSelected,
                            onCardClick = {
                                if (selectionMode) {
                                    if (isSelected) selected.remove(host.id) else selected[host.id] = host
                                } else {
                                    // 有活跃会话进第一个活跃；全部断开则恢复第一个断开的
                                    // （进入终端页后自动重连）；没有会话才新建
                                    when (val target = sessions.firstOrNull { it.isActive } ?: sessions.firstOrNull()) {
                                        is HostSessionItem.Terminal -> onOpenSession(target.controller)
                                        is HostSessionItem.Sftp -> onOpenSftp(target.host, target.session)
                                        is HostSessionItem.Screen -> onOpenScreenSession(target.entry)
                                        null -> onConnect(host)
                                    }
                                }
                            },
                            onAvatarClick = {
                                if (selectionMode) {
                                    if (isSelected) selected.remove(host.id) else selected[host.id] = host
                                } else {
                                    enterSelection(host)
                                }
                            },
                            onLongClick = {
                                if (!selectionMode) enterSelection(host)
                            },
                            onTerminal = { onConnect(host) },
                            onHerdr = { onOpenHerdr(host) },
                            onSftp = {
                                val existing = sessions.filterIsInstance<HostSessionItem.Sftp>().firstOrNull()
                                if (existing != null) {
                                    onOpenSftp(existing.host, existing.session)
                                } else {
                                    onStartSftp(host)
                                }
                            },
                            onScreen = {
                                val existing = sessions.filterIsInstance<HostSessionItem.Screen>().firstOrNull()
                                if (existing != null) {
                                    onOpenScreenSession(existing.entry)
                                } else {
                                    onOpenScreen(host)
                                }
                            },
                            onOpenSession = onOpenSession,
                            onOpenSftp = onOpenSftp,
                            onOpenScreenSession = onOpenScreenSession,
                            onCloseAllSessions = { onCloseAllSessions(host) },
                            onServices = { onOpenServices(host) },
                            onHerdrApp = { onOpenHerdrApp(host) },
                        )
                    }
                }
            }
        }
    }
    if (importDialogOpen) {
        val parsed =
            remember(importConfigText) {
                dev.termish.data.SshConfigParser
                    .parse(importConfigText)
            }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { importDialogOpen = false },
            title = { Text("Import ~/.ssh/config") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = importConfigText,
                        onValueChange = { importConfigText = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 6,
                        maxLines = 10,
                        placeholder = { Text("Host mybox\n  HostName 10.0.0.1\n  User root") },
                    )
                    Text(
                        text = "${parsed.size} host(s)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    enabled = parsed.isNotEmpty(),
                    onClick = {
                        val imported =
                            dev.termish.data.SshConfigParser.toHosts(
                                parsed = parsed,
                                existingHosts = hosts,
                            )
                        onImportHosts(imported)
                        importConfigText = ""
                        importDialogOpen = false
                    },
                ) {
                    Text(s.terminalConfirm)
                }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { importDialogOpen = false }) {
                    Text(s.terminalCancel)
                }
            },
        )
    }
}

/** 批处理模式页头：左侧关闭，中间「x selected」，右侧编辑 + 三点菜单。 */
@Composable
private fun SelectionHeader(
    count: Int,
    onClose: () -> Unit,
    onEdit: () -> Unit,
    onSelectAll: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onRemove: () -> Unit,
) {
    val s = LocalAppStrings.current
    var moreOpen by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Default.Close, contentDescription = s.navBack)
            }
            Text(
                s.hostsSelectedCount(count),
                style = MaterialTheme.typography.titleMedium,
                fontFamily = monospaceFontFamily(),
                color = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(Modifier.weight(1f))
            // 编辑：仅单选时可用（编辑当前选中的主机）
            IconButton(onClick = onEdit, enabled = count == 1) {
                Icon(
                    Icons.Default.Edit,
                    contentDescription = s.hostsEdit,
                    tint =
                        if (count == 1) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        },
                )
            }
            Box {
                IconButton(onClick = { moreOpen = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = s.navMore)
                }
                DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(s.hostsSelectAll) },
                        leadingIcon = { Icon(Icons.Filled.SelectAll, null) },
                        onClick = {
                            moreOpen = false
                            onSelectAll()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(s.hostsConnect) },
                        leadingIcon = { Icon(Icons.Filled.Link, null) },
                        onClick = {
                            moreOpen = false
                            onConnect()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(s.hostsDisconnect) },
                        leadingIcon = { Icon(Icons.Filled.LinkOff, null) },
                        onClick = {
                            moreOpen = false
                            onDisconnect()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(s.hostsRemove, color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error) },
                        onClick = {
                            moreOpen = false
                            onRemove()
                        },
                    )
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/**
 * 主机卡片（Termius 风格）：系统头像 + 两行信息。
 * - 行 1：主机 IP/地址；行 2：Active 或「协议, 用户名, 系统」
 * - 点击卡片连接；长按卡片或点击头像进入批处理模式
 * - 批处理模式下点击切换选中，选中卡片高亮主色边框
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HostCard(
    host: Host,
    sessions: List<HostSessionItem>,
    selectionMode: Boolean,
    selected: Boolean,
    onCardClick: () -> Unit,
    onAvatarClick: () -> Unit,
    onLongClick: () -> Unit,
    onTerminal: () -> Unit,
    onHerdr: () -> Unit,
    onSftp: () -> Unit,
    onScreen: () -> Unit,
    onOpenSession: (TerminalController) -> Unit,
    onOpenSftp: (Host, SftpSession?) -> Unit,
    onOpenScreenSession: (ScreenSessionEntry) -> Unit,
    onCloseAllSessions: () -> Unit,
    onServices: () -> Unit = {},
    onHerdrApp: () -> Unit = {},
) {
    val s = LocalAppStrings.current
    val sys = host.system.ifBlank { host.hostname }
    val connecting = sessions.any { it.isConnecting }
    // 第一行：alias（名称）优先，为空时回退主机地址
    val title = host.name.ifBlank { host.hostname }
    // 卡片副标题始终表达主机本身；会话状态统一交给右侧徽章和更多菜单，
    // 避免“2 Disconnected”与徽章“2”重复占用同一张卡片。
    val detail =
        buildString {
            append(if (host.connectionMode == ConnectionMode.MOSH) s.hostsModeMosh else s.hostsModeSsh)
            append(" · ")
            append(host.username)
            if (host.system.isNotBlank()) {
                append(" · ")
                append(host.system)
            }
        }

    Card(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .combinedClickable(
                    onClick = onCardClick,
                    onLongClick = onLongClick,
                ),
        shape = RoundedCornerShape(14.dp),
        // 跟随主题：浅色=白、暗黑=深色；批处理选中项用主色边框高亮
        colors =
            CardDefaults.cardColors(
                containerColor =
                    if (selected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
            ),
        border =
            BorderStroke(
                width = if (selected) 2.dp else 1.dp,
                color =
                    if (selected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
            ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // 系统头像（圆角正方形 + 白色图标）：点击进入/切换批处理选择
                Box(
                    Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(systemColor(sys))
                        .clickable(onClick = onAvatarClick),
                    contentAlignment = Alignment.Center,
                ) {
                    if (connecting) {
                        // 连接中：头像显示转圈，连接完成自动跳转终端页
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            color = Color.White,
                            strokeWidth = 2.dp,
                        )
                    } else {
                        SystemAvatarIcon(sys, 22.dp)
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (selectionMode) {
                    // 选中状态标记：勾选圆
                    Box(
                        Modifier
                            .size(22.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(
                                if (selected) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (selected) {
                            Text(
                                "✓",
                                color = MaterialTheme.colorScheme.onPrimary,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                } else {
                    HostMoreMenu(
                        sessions = sessions,
                        onTerminal = onTerminal,
                        onHerdr = onHerdr,
                        onSftp = onSftp,
                        onScreen = onScreen,
                        onOpenTerminal = onOpenSession,
                        onOpenSftp = onOpenSftp,
                        onOpenScreenSession = onOpenScreenSession,
                        onCloseAll = onCloseAllSessions,
                        onServices = onServices,
                        onHerdrApp = onHerdrApp,
                    )
                }
            }
        }
    }
}

/** 卡片唯一操作入口：更多图标 + 单一会话徽章；连接能力与已有会话统一收进菜单。 */
@Composable
private fun HostMoreMenu(
    sessions: List<HostSessionItem>,
    onTerminal: () -> Unit,
    onHerdr: () -> Unit,
    onSftp: () -> Unit,
    onScreen: () -> Unit,
    onOpenTerminal: (TerminalController) -> Unit,
    onOpenSftp: (Host, SftpSession?) -> Unit,
    onOpenScreenSession: (ScreenSessionEntry) -> Unit,
    onCloseAll: () -> Unit,
    onServices: () -> Unit = {},
    onHerdrApp: () -> Unit = {},
) {
    val s = LocalAppStrings.current
    var open by remember { mutableStateOf(false) }
    val activeCount = sessions.count { it.isActive }
    val connectingOnly = activeCount > 0 && sessions.filter { it.isActive }.all { it.isConnecting }
    Box {
        IconButton(onClick = { open = true }) {
            BadgedBox(
                badge = {
                    if (activeCount > 0) {
                        Badge(
                            containerColor = if (connectingOnly) StatusColors.Warning else StatusColors.Connected,
                        ) {
                            Text(if (activeCount > 99) "99+" else activeCount.toString())
                        }
                    }
                },
            ) {
                Icon(
                    Icons.Default.MoreVert,
                    contentDescription = s.navMore,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier.width(Sizes.HostActionsMenuWidth),
        ) {
            Text(
                s.hostsConnect,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            DropdownMenuItem(
                text = { Text(s.hostsActionTerminal) },
                leadingIcon = { Icon(Icons.Default.Terminal, contentDescription = null) },
                onClick = {
                    open = false
                    onTerminal()
                },
            )
            DropdownMenuItem(
                text = { Text(s.hostsActionHerdr) },
                leadingIcon = {
                    Icon(Icons.Default.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                },
                onClick = {
                    open = false
                    onHerdr()
                },
            )
            DropdownMenuItem(
                text = { Text(s.hostsActionHerdrApp) },
                leadingIcon = {
                    Icon(Icons.Default.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
                },
                onClick = {
                    open = false
                    onHerdrApp()
                },
            )
            DropdownMenuItem(
                text = { Text(s.hostsServices) },
                leadingIcon = { Icon(Icons.Default.Memory, contentDescription = null) },
                onClick = {
                    open = false
                    onServices()
                },
            )
            DropdownMenuItem(
                text = { Text(s.hostsActionFiles) },
                leadingIcon = { Icon(Icons.Default.FolderOpen, contentDescription = null) },
                onClick = {
                    open = false
                    onSftp()
                },
            )
            DropdownMenuItem(
                text = { Text(s.hostsActionScreen) },
                leadingIcon = { Icon(Icons.Default.DesktopWindows, contentDescription = null) },
                onClick = {
                    open = false
                    onScreen()
                },
            )
            if (sessions.isNotEmpty()) {
                HorizontalDivider()
                Text(
                    s.connSectionTitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            sessions.forEach { item ->
                // 三态标签：已连接绿 / 连接中橙 / 已断开灰（Sftp 会话恒为活跃）
                val statusLabel =
                    when (item) {
                        is HostSessionItem.Terminal ->
                            when (item.controller.status) {
                                ConnStatus.CONNECTED -> s.hostsActive
                                ConnStatus.CONNECTING, ConnStatus.AUTH -> s.connStatusConnecting
                                else -> s.connStatusClosed
                            }
                        // SFTP：有连接=活跃；断开保留（session=null）=已断开，可进 tab 重连
                        is HostSessionItem.Sftp -> if (item.session != null) s.hostsActive else s.connStatusClosed
                        is HostSessionItem.Screen ->
                            if (item.isConnecting) s.connStatusConnecting else s.hostsActive
                    }
                val statusColor =
                    when (item) {
                        is HostSessionItem.Terminal ->
                            when (item.controller.status) {
                                ConnStatus.CONNECTED -> StatusColors.Connected
                                ConnStatus.CONNECTING, ConnStatus.AUTH -> StatusColors.Warning
                                else -> StatusColors.Neutral
                            }
                        is HostSessionItem.Sftp ->
                            if (item.session !=
                                null
                            ) {
                                StatusColors.Connected
                            } else {
                                StatusColors.Neutral
                            }
                        is HostSessionItem.Screen ->
                            if (item.isConnecting) StatusColors.Warning else StatusColors.Connected
                    }
                when (item) {
                    is HostSessionItem.Terminal ->
                        DropdownMenuItem(
                            text = {
                                val launchLabel =
                                    when (item.controller.launchMode) {
                                        TerminalLaunchMode.HERDR -> s.hostsActionHerdr
                                        TerminalLaunchMode.HERDR_APP -> s.hostsActionHerdrApp
                                        TerminalLaunchMode.SHELL -> s.hostsActionTerminal
                                    }
                                Text(
                                    "$launchLabel · ${formatSessionCreatedAt(item.createdAt)}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingIcon = {
                                Text(
                                    statusLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = statusColor,
                                )
                            },
                            onClick = {
                                open = false
                                onOpenTerminal(item.controller)
                            },
                        )
                    is HostSessionItem.Sftp ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "${s.hostsActionFiles} · ${formatSessionCreatedAt(item.createdAt)}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingIcon = {
                                Text(
                                    statusLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = statusColor,
                                )
                            },
                            onClick = {
                                open = false
                                onOpenSftp(item.host, item.session)
                            },
                        )
                    is HostSessionItem.Screen ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "${s.hostsActionScreen} · ${formatSessionCreatedAt(item.createdAt)}",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingIcon = {
                                Text(
                                    statusLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = statusColor,
                                )
                            },
                            onClick = {
                                open = false
                                onOpenScreenSession(item.entry)
                            },
                        )
                }
            }
            if (sessions.isNotEmpty()) {
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(s.hostsCloseAll, color = MaterialTheme.colorScheme.error) },
                    leadingIcon = {
                        Icon(Icons.Default.LinkOff, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                    },
                    onClick = {
                        open = false
                        onCloseAll()
                    },
                )
            }
        }
    }
}

/** 同日只显示时分；跨日补月日，紧凑且足以区分会话。 */
private fun formatSessionCreatedAt(millis: Long): String {
    if (millis <= 0L) return "--:--"
    val timeZone = TimeZone.currentSystemDefault()
    val created = Instant.fromEpochMilliseconds(millis).toLocalDateTime(timeZone)
    val today =
        Clock.System
            .now()
            .toLocalDateTime(timeZone)
            .date

    fun pad(value: Int): String = value.toString().padStart(2, '0')
    val time = "${pad(created.hour)}:${pad(created.minute)}"
    return if (created.date == today) time else "${pad(created.monthNumber)}-${pad(created.dayOfMonth)} $time"
}

/** 系统关键词 → 白色图标资源（有品牌图标的系统；其余回退 [systemIcon]）。 */
internal fun systemSvg(system: String): DrawableResource? {
    val s = system.lowercase()
    return when {
        s.contains("macos") || s.contains("darwin") || s.contains("osx") || s.contains("mac") -> Res.drawable.host_mac
        s.contains("windows") || s.contains("win") -> Res.drawable.host_windows
        s.contains("centos") -> Res.drawable.host_centos
        s.contains("ubuntu") -> Res.drawable.host_ubuntu
        s.contains("alpine") -> Res.drawable.host_alpine
        s.contains("fedora") -> Res.drawable.host_fedora
        s.contains("openwrt") -> Res.drawable.host_openwrt
        s.contains("istoreos") -> Res.drawable.host_istoreos
        s.contains("debian") -> Res.drawable.host_debian
        s.contains("fnos") || s.contains("fnnas") || s.contains("飞牛") -> Res.drawable.host_fnos
        s.contains("arch") -> Res.drawable.host_arch
        s.contains("kali") -> Res.drawable.host_kali
        s.contains("rocky") -> Res.drawable.host_rocky
        s.contains("alma") -> Res.drawable.host_alma
        s.contains("raspbian") || s.contains("raspberry") -> Res.drawable.host_raspbian
        s.contains("opensuse") || s.contains("suse") -> Res.drawable.host_opensuse
        s.contains("synology") || s.contains("dsm") -> Res.drawable.host_synology
        s.contains("linux") ||
            s.contains("redhat") ||
            s.contains("manjaro") ||
            s.contains("gentoo") ||
            s.contains("mint") ||
            s.contains("nixos") ||
            s.contains("pop") ||
            s.contains("elementary") -> Res.drawable.host_linux
        else -> null
    }
}

/** 系统关键词 → 头像图标（Material 矢量：android/ios/bsd；未知系统返回 null 走云主机默认图）。 */
internal fun systemIcon(system: String): ImageVector? {
    val s = system.lowercase()
    return when {
        s.contains("android") -> Icons.Filled.Android
        s.contains("ios") || s.contains("iphone") -> Icons.Filled.PhoneIphone
        s.contains("macos") || s.contains("darwin") || s.contains("osx") || s.contains("mac") -> Icons.Filled.LaptopMac
        s.contains("windows") || s.contains("win") -> Icons.Filled.DesktopWindows
        s.contains("freebsd") || s.contains("bsd") -> Icons.Filled.Memory
        s.contains("linux") ||
            s.contains("ubuntu") ||
            s.contains("debian") ||
            s.contains("centos") ||
            s.contains("fedora") ||
            s.contains("arch") ||
            s.contains("alpine") ||
            s.contains("kali") ||
            s.contains("redhat") ||
            s.contains("raspbian") -> Icons.Filled.Terminal
        else -> null
    }
}

/**
 * 系统头像图标（恒白色）：品牌 SVG 优先 → Material 矢量（android/ios/bsd）→
 * 云主机默认图标兜底。首页卡片 / 终端 tab / SFTP 选主机统一走这里，保证渲染一致。
 */
@Composable
internal fun SystemAvatarIcon(
    system: String,
    size: Dp,
) {
    val svg = systemSvg(system)
    if (svg != null) {
        Icon(painterResource(svg), contentDescription = null, tint = Color.White, modifier = Modifier.size(size))
        return
    }
    val vec = systemIcon(system)
    if (vec != null) {
        Icon(vec, contentDescription = null, tint = Color.White, modifier = Modifier.size(size))
        return
    }
    // 未知系统：默认云主机图标（白色）
    Icon(
        painterResource(Res.drawable.host_cloud),
        contentDescription = null,
        tint = Color.White,
        modifier = Modifier.size(size),
    )
}

/**
 * 系统关键词 → 头像背景色（纯色，尽量贴近各系统官方品牌色）。识别顺序：
 * 先看主机「系统」字段，为空时用主机名兜底（如 mac.example.com → macOS）。
 * ubuntu 橙、debian 红、mac 黑……未知系统用品牌翠绿。
 */
internal fun systemColor(system: String): Color {
    val s = system.lowercase()
    return when {
        s.contains("android") -> Color(0xFF3DDC84)
        s.contains("ios") || s.contains("iphone") -> Color(0xFF0A84FF)
        s.contains("macos") || s.contains("darwin") || s.contains("osx") || s.contains("mac") -> Color.Black
        s.contains("windows") || s.contains("win") -> Color(0xFF0078D4)
        s.contains("freebsd") || s.contains("bsd") -> Color(0xFFD6242C)
        s.contains("ubuntu") -> Color(0xFFE95420)
        s.contains("fedora") -> Color(0xFF294172)
        s.contains("debian") -> Color(0xFFA80030)
        s.contains("alpine") -> Color(0xFF0D597F)
        s.contains("openwrt") -> Color(0xFF295FB3)
        s.contains("istoreos") -> Color(0xFF2E6BE6)
        s.contains("centos") -> Color(0xFF262577)
        s.contains("fnos") || s.contains("fnnas") || s.contains("飞牛") -> Color(0xFF3070D0)
        s.contains("arch") -> Color(0xFF1793D1)
        s.contains("kali") -> Color(0xFF557C94)
        s.contains("rocky") -> Color(0xFF10B981)
        s.contains("alma") -> Color(0xFF0E6682)
        s.contains("raspbian") || s.contains("raspberry") -> Color(0xFFC51A4A)
        s.contains("opensuse") || s.contains("suse") -> Color(0xFF73BA25)
        s.contains("synology") || s.contains("dsm") -> Color(0xFF1692D4)
        s.contains("linux") ||
            s.contains("redhat") ||
            s.contains("manjaro") ||
            s.contains("gentoo") ||
            s.contains("mint") ||
            s.contains("nixos") ||
            s.contains("pop") ||
            s.contains("elementary") -> Color(0xFF475569)
        // 未知系统：品牌翠绿（浅色主题 primary 同源），白色云主机图标在上面更醒目
        else -> Color(0xFF059669)
    }
}
