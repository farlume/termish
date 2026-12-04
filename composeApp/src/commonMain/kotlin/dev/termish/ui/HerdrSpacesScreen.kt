package dev.termish.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.termish.data.Host
import dev.termish.data.HostRepository
import kotlinx.coroutines.launch

/**
 * 终端页顶部常驻的紧凑 Herdr 状态条（对齐 Herdr TUI 顶栏：`○ space · tab | switch`）。
 */
@Composable
fun HerdrInlineStatusBar(
    title: String,
    subtitle: String,
    onSwitch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(Color(0xFF10B981)),
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotEmpty()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        TextButton(onClick = onSwitch) {
            Text("switch", fontFamily = FontFamily.Monospace)
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
}

/**
 * 原生 Herdr App（herdr-core）Switch 浮层：
 * 嵌入在终端页内，点顶栏 `switch` 弹出，1 次点击原地 `hc attach` 切换终端，
 * 无需退出终端页，与 Mac 桌面端 Herdr.app 实时互通。
 */
@Composable
fun HerdrSpacesScreen(
    host: Host,
    repository: HostRepository,
    onAttach: (HerdrTerminalItem) -> Unit,
    onBack: () -> Unit,
) {
    val s = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var loading by remember { mutableStateOf(true) }
    var installing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var terminals by remember { mutableStateOf<List<HerdrTerminalItem>>(emptyList()) }
    var newDialogCwd by remember { mutableStateOf<String?>(null) }
    var newCmd by remember { mutableStateOf("zsh") }

    fun refresh() {
        scope.launch {
            loading = true
            error = null
            HerdrCoreManager
                .listTerminals(host, repository)
                .onSuccess { terminals = it }
                .onFailure { error = it.message ?: "Failed to query hc" }
            loading = false
        }
    }

    LaunchedEffect(host.id) { refresh() }

    Scaffold(
        topBar = {
            TermishHeader(
                title = "${host.name.ifBlank { host.hostname }} · Herdr App",
                onBack = onBack,
                actions = {
                    IconButton(onClick = {
                        newCmd = "zsh"
                        newDialogCwd = "~"
                    }) {
                        Icon(Icons.Filled.Add, contentDescription = null)
                    }
                    IconButton(onClick = { if (!loading) refresh() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = null)
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                loading && terminals.isEmpty() -> {
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
                error != null && terminals.isEmpty() -> {
                    val missingHc = error?.contains("未安装 herdr-core") == true
                    Column(
                        Modifier.align(Alignment.Center).padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                        if (installing) {
                            CircularProgressIndicator(Modifier.size(28.dp))
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (missingHc) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                installing = true
                                                HerdrCoreManager
                                                    .installHerdrCore(host, repository)
                                                    .onSuccess { snackbar.showSnackbar("herdr-core 安装完成") }
                                                    .onFailure { snackbar.showSnackbar(it.message ?: "安装失败") }
                                                installing = false
                                                refresh()
                                            }
                                        },
                                    ) {
                                        Text("一键安装 herdr-core")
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
                    val bySpace = remember(terminals) { terminals.groupBy { it.spaceName } }
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 8.dp),
                    ) {
                        if (agents.isNotEmpty()) {
                            SwitchSectionHeader("agents")
                            agents.forEach { item ->
                                SwitchTerminalRow(
                                    title = item.spaceName,
                                    subtitle = "${item.state} · ${item.agent} · ${item.address}",
                                    state = item.state,
                                    onClick = { onAttach(item) },
                                    onKill = {
                                        scope.launch {
                                            HerdrCoreManager
                                                .killTerminal(host, repository, item.address)
                                                .onFailure { snackbar.showSnackbar(it.message ?: "Kill failed") }
                                            refresh()
                                        }
                                    },
                                )
                            }
                        }

                        SwitchSectionHeader("spaces")
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    newCmd = "zsh"
                                    newDialogCwd = "~"
                                }.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "+ new workspace",
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))

                        bySpace.forEach { (spaceName, items) ->
                            val spaceCwd = items.firstOrNull()?.cwd.orEmpty()
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    spaceName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        newCmd = "zsh"
                                        newDialogCwd = spaceCwd.ifEmpty { "~" }
                                    },
                                ) {
                                    Text("+ new tab", fontFamily = FontFamily.Monospace)
                                }
                            }
                            items.forEach { item ->
                                SwitchTerminalRow(
                                    title = item.tabName,
                                    subtitle = "${item.agent} · ${item.state} · ${item.address}",
                                    state = item.state,
                                    onClick = { onAttach(item) },
                                    onKill = {
                                        scope.launch {
                                            HerdrCoreManager
                                                .killTerminal(host, repository, item.address)
                                                .onFailure { snackbar.showSnackbar(it.message ?: "Kill failed") }
                                            refresh()
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    newDialogCwd?.let { initialCwd ->
        var cwdInput by remember(initialCwd) { mutableStateOf(initialCwd) }
        AlertDialog(
            onDismissRequest = { newDialogCwd = null },
            title = { Text("新建 Herdr 终端") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = cwdInput,
                        onValueChange = { cwdInput = it },
                        label = { Text("目录") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = newCmd,
                        onValueChange = { newCmd = it },
                        label = { Text("启动命令（zsh / pi / codex / claude）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        newDialogCwd = null
                        scope.launch {
                            HerdrCoreManager
                                .spawnTerminal(host, repository, cwdInput, newCmd)
                                .onFailure { snackbar.showSnackbar(it.message ?: "Failed") }
                            refresh()
                        }
                    },
                ) {
                    Text(s.terminalConfirm)
                }
            },
            dismissButton = {
                TextButton(onClick = { newDialogCwd = null }) {
                    Text(s.terminalCancel)
                }
            },
        )
    }
}

@Composable
private fun SwitchSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelMedium,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    )
    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))
}

@Composable
private fun SwitchTerminalRow(
    title: String,
    subtitle: String,
    state: String,
    onClick: () -> Unit,
    onKill: () -> Unit,
) {
    val dotColor =
        when (state.lowercase()) {
            "blocked" -> Color(0xFFF59E0B)
            "working" -> Color(0xFF10B981)
            "live" -> Color(0xFF3B82F6)
            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        }
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onKill, modifier = Modifier.size(32.dp)) {
            Icon(
                Icons.Filled.Close,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f))
}
