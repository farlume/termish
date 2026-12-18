package dev.termish.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.termish.ui.theme.StatusColors

/** 连接页：活跃/历史会话列表（主机页同款卡片 + 搜索），点击重入终端，右侧断开。 */
@Composable
fun ConnectionsScreen(
    sessions: List<HostSessionItem>,
    query: String = "",
    onOpen: (HostSessionItem) -> Unit,
    onClose: (HostSessionItem) -> Unit,
) {
    val s = LocalAppStrings.current
    val filtered =
        sessions.filter { item ->
            val host = item.host
            query.isBlank() ||
                host.name.contains(query, ignoreCase = true) ||
                host.hostname.contains(query, ignoreCase = true) ||
                host.username.contains(query, ignoreCase = true) ||
                (item is HostSessionItem.ReadOnly && listOf(s.hostsActionHerdrApp, s.workspace.readOnly).any { it.contains(query, true) }) ||
                (item is HostSessionItem.Terminal && listOf(item.controller.title, item.controller.herdrAppSpace, item.controller.herdrAppTab).any { it.contains(query, true) })
        }

    Box(Modifier.fillMaxSize()) {
        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (sessions.isEmpty()) s.connEmpty else s.connNoMatch,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(filtered, key = {
                    when (it) {
                        is HostSessionItem.ReadOnly -> "workspace:${it.hostId}"
                        is HostSessionItem.Terminal -> it.controller.sessionId
                        is HostSessionItem.Sftp -> "sftp:${it.host.id}:${it.session.hashCode()}"
                        is HostSessionItem.Screen -> "screen:${it.entry.host.id}:${it.entry.uiState.hashCode()}"
                    }
                }) { item ->
                    val host = item.host
                    val title =
                        when (item) {
                            is HostSessionItem.Terminal ->
                                item.controller.let { c ->
                                    if (c.launchHerdrApp && c.herdrAppSpace.isNotEmpty()) "${c.herdrAppSpace} / ${c.herdrAppTab}" else c.title
                                }
                            else -> host.displayName
                        }
                    val active = item.isActive
                    Card(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                .clickable { onOpen(item) },
                    ) {
                        ListItem(
                            headlineContent = {
                                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            supportingContent = {
                                Text(
                                    when (item) {
                                        is HostSessionItem.ReadOnly -> "${s.hostsActionHerdrApp} · ${s.workspace.readOnly}"
                                        is HostSessionItem.Sftp ->
                                            "${host.username}@${host.hostname} · SFTP"
                                        is HostSessionItem.Screen ->
                                            "${host.username}@${host.hostname} · ${s.hostsActionScreen}"
                                        is HostSessionItem.Terminal -> {
                                            val launchLabel =
                                                when (item.controller.launchMode) {
                                                    TerminalLaunchMode.HERDR -> s.hostsActionHerdr
                                                    TerminalLaunchMode.HERDR_APP -> s.hostsActionHerdrApp
                                                    TerminalLaunchMode.SHELL -> s.hostsActionTerminal
                                                }
                                            if (item.controller.launchHerdrApp) "${host.displayName} · $launchLabel" else "${host.username}@${host.hostname}:${host.port} · $launchLabel"
                                        }
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            leadingContent = {
                                val isConnecting =
                                    item.isConnecting ||
                                        item is HostSessionItem.Terminal &&
                                        (
                                            item.controller.status == ConnStatus.CONNECTING ||
                                                item.controller.status == ConnStatus.AUTH
                                        )
                                if (isConnecting) {
                                    // 连接中：状态点位置换小 spinner（与首页头像转圈同语义）
                                    Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                                        StatusSpinner(Modifier.size(14.dp))
                                    }
                                } else {
                                    Box(
                                        Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(
                                                when (item) {
                                                    is HostSessionItem.Terminal ->
                                                        statusColor(
                                                            item.controller.status,
                                                            item.controller.linkLostSeconds,
                                                        )
                                                    is HostSessionItem.Sftp ->
                                                        if (item.session != null) {
                                                            StatusColors.Connected
                                                        } else {
                                                            StatusColors.Neutral
                                                        }
                                                    is HostSessionItem.Screen -> if (item.isConnected) StatusColors.Connected else StatusColors.Neutral
                                                    is HostSessionItem.ReadOnly -> StatusColors.Connected
                                                },
                                            ),
                                    )
                                }
                            },
                            trailingContent = {
                                IconButton(onClick = { onClose(item) }) {
                                    // 活跃 → 断开/关闭（断链图标）；已断开终端 → 从列表移除
                                    if (active) {
                                        Icon(Icons.Default.LinkOff, contentDescription = s.connDisconnect)
                                    } else {
                                        Icon(Icons.Default.Delete, contentDescription = s.connRemove)
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

internal fun statusColor(
    status: ConnStatus,
    linkLostSeconds: Int = 0,
): Color =
    when {
        // 链路失联（会话保持中）：琥珀色，与终端页状态点/banner 同源
        status == ConnStatus.CONNECTED && linkLostSeconds >= LINK_LOST_THRESHOLD_SECONDS -> StatusColors.Warning
        status == ConnStatus.CONNECTED -> StatusColors.Connected
        status == ConnStatus.CONNECTING || status == ConnStatus.AUTH -> StatusColors.Warning
        status == ConnStatus.ERROR -> StatusColors.Error
        else -> StatusColors.Neutral // CLOSED / IDLE
    }
