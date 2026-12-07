package dev.termish.ui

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.ssh.AuthPrompt
import dev.termish.ssh.SshSession
import kotlinx.coroutines.launch

/**
 * 终端页 Tab 栏正下方的超紧凑单行 Herdr 状态条（高约 32dp，高对比白字）。
 */
@Composable
fun HerdrInlineStatusBar(
    title: String,
    subtitle: String,
    isSwitchOpen: Boolean = false,
    onSwitch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier
            .fillMaxWidth()
            .background(Color(0xFF18181C))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(Color(0xFF10B981)),
        )
        Spacer(Modifier.width(7.dp))
        Text(
            text = if (subtitle.isNotEmpty()) "$title · $subtitle" else title,
            color = Color.White.copy(alpha = 0.92f),
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (isSwitchOpen) "close ×" else "switch",
            color = if (isSwitchOpen) Color(0xFFF87171) else Color(0xFF34D399),
            style = MaterialTheme.typography.labelMedium,
            fontFamily = FontFamily.Monospace,
            modifier =
                Modifier
                    .clip(
                        androidx.compose.foundation.shape
                            .RoundedCornerShape(6.dp),
                    ).background(Color.White.copy(alpha = 0.08f))
                    .clickable(onClick = onSwitch)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
    HorizontalDivider(color = Color.White.copy(alpha = 0.10f))
}

/**
 * 原生 Herdr App（herdr-core）Switch 面板：
 * 嵌入在终端画布区域内（保留顶部 Tab 栏与底部工具栏，不占全屏），
 * 1 次点击原地 `hc attach` 切换终端，与 Mac 桌面端 Herdr.app 实时互通。
 */
@Composable
fun HerdrSpacesScreen(
    host: Host,
    repository: HostRepository,
    onAttach: (HerdrTerminalItem, Boolean) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    activeAddress: String? = null,
    activeSessionProvider: () -> SshSession? = { null },
    awaitingAuth: Boolean = false,
    onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
) {
    val s = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var terminals by remember(host.id) { mutableStateOf(HerdrCoreManager.cachedTerminals(host.id)) }
    var loading by remember(host.id) { mutableStateOf(terminals.isEmpty()) }
    var installing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var newDialogTarget by remember { mutableStateOf<Triple<String?, String, String>?>(null) }
    var newCmd by remember { mutableStateOf("zsh") }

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
                ).onSuccess { terminals = it }
                .onFailure { error = it.message ?: "Failed to query hc" }
            loading = false
        }
    }

    LaunchedEffect(host.id, awaitingAuth) {
        if (awaitingAuth) {
            // 主终端正在建连/等待用户输入私钥口令或 2FA：暂缓查询，认证完成后自动刷新并复用该连接
            if (terminals.isEmpty()) loading = true
            error = null
        } else {
            refresh(silent = terminals.isNotEmpty())
        }
    }

    Box(
        modifier
            .fillMaxSize()
            .background(Color(0xFF121216)),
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
                            Text(
                                "点按 = 接管（可输入与滑动）· 长按 = 只读镜像（纯文本回看）",
                                color = Color.White.copy(alpha = 0.5f),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                            HorizontalDivider(color = Color.White.copy(alpha = 0.10f))
                            if (agents.isNotEmpty()) {
                                SwitchSectionHeader("agents")
                                agents.forEach { item ->
                                    SwitchTerminalRow(
                                        title = item.spaceName,
                                        subtitle = "${item.state} · ${item.agent} · ${item.address}",
                                        state = item.state,
                                        selected = item.address == activeAddress,
                                        onClick = { observe -> onAttach(item, observe) },
                                        onKill = {
                                            scope.launch {
                                                HerdrCoreManager
                                                    .killTerminal(
                                                        host = host,
                                                        repository = repository,
                                                        address = item.address,
                                                        activeSession = activeSessionProvider(),
                                                        onAuthPrompt = onAuthPrompt,
                                                    ).onSuccess { terminals = it }
                                                    .onFailure { snackbar.showSnackbar(it.message ?: "Kill failed") }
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
                                        newDialogTarget = Triple(null, "~", "1")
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
                                        color = Color.White.copy(alpha = 0.94f),
                                        style = MaterialTheme.typography.titleSmall,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = {
                                            newCmd = "zsh"
                                            newDialogTarget =
                                                Triple(
                                                    spaceName,
                                                    spaceCwd.ifEmpty { "~" },
                                                    "tab ${items.size + 1}",
                                                )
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
                                        selected = item.address == activeAddress,
                                        onClick = { observe -> onAttach(item, observe) },
                                        onKill = {
                                            scope.launch {
                                                HerdrCoreManager
                                                    .killTerminal(
                                                        host = host,
                                                        repository = repository,
                                                        address = item.address,
                                                        activeSession = activeSessionProvider(),
                                                        onAuthPrompt = onAuthPrompt,
                                                    ).onSuccess { terminals = it }
                                                    .onFailure { snackbar.showSnackbar(it.message ?: "Kill failed") }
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
        SnackbarHost(snackbar, modifier = Modifier.align(Alignment.BottomCenter))
    }

    newDialogTarget?.let { (fixedSpace, initialCwd, initialTab) ->
        var spaceInput by remember(fixedSpace, initialCwd) { mutableStateOf(fixedSpace.orEmpty()) }
        var tabInput by remember(initialTab) { mutableStateOf(initialTab) }
        var cwdInput by remember(initialCwd) { mutableStateOf(initialCwd) }
        AlertDialog(
            onDismissRequest = { newDialogTarget = null },
            title = {
                Text(if (fixedSpace != null) "在 $fixedSpace 新建 Tab" else "新建 Workspace")
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (fixedSpace == null) {
                        OutlinedTextField(
                            value = spaceInput,
                            onValueChange = { spaceInput = it },
                            label = { Text("空间名（留空默认取目录名）") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        OutlinedTextField(
                            value = tabInput,
                            onValueChange = { tabInput = it },
                            label = { Text("Tab 名称") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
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
                        newDialogTarget = null
                        scope.launch {
                            HerdrCoreManager
                                .spawnTerminal(
                                    host = host,
                                    repository = repository,
                                    cwd = cwdInput,
                                    command = newCmd,
                                    spaceName = fixedSpace ?: spaceInput,
                                    tabName = tabInput,
                                    activeSession = activeSessionProvider(),
                                    onAuthPrompt = onAuthPrompt,
                                ).onSuccess { terminals = it }
                                .onFailure { snackbar.showSnackbar(it.message ?: "Failed") }
                        }
                    },
                ) {
                    Text(s.terminalConfirm)
                }
            },
            dismissButton = {
                TextButton(onClick = { newDialogTarget = null }) {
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
        color = Color.White.copy(alpha = 0.55f),
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
    )
    HorizontalDivider(color = Color.White.copy(alpha = 0.12f))
}

@Composable
private fun SwitchTerminalRow(
    title: String,
    subtitle: String,
    state: String,
    selected: Boolean = false,
    /** 参数 observe=true 表示只读镜像（不抢占其它客户端的视图）。 */
    onClick: (Boolean) -> Unit,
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
            .background(if (selected) Color.White.copy(alpha = 0.08f) else Color.Transparent)
            // 点按 = 接管（可输入）；长按 = 只读镜像（不顶掉桌面端视图）
            .combinedClickable(
                onClick = { onClick(false) },
                onLongClick = { onClick(true) },
            ).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = Color.White.copy(alpha = 0.92f),
                style = MaterialTheme.typography.bodyMedium,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = Color.White.copy(alpha = 0.62f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onKill, modifier = Modifier.size(32.dp)) {
            Icon(
                Icons.Filled.Close,
                contentDescription = null,
                tint = Color.White.copy(alpha = 0.55f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
    HorizontalDivider(color = Color.White.copy(alpha = 0.08f))
}
