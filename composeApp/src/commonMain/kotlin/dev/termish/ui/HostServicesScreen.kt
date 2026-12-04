package dev.termish.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.unit.dp
import dev.termish.data.Host
import dev.termish.data.HostRepository
import kotlinx.coroutines.launch

/** 避免触及 AppStrings data class 的 JVM 255 构造参数上限。 */
val AppStrings.hostsServices: String
    get() = if (hostsConnectSftp == "连接 SFTP") "服务管理" else "Services"

@Composable
fun HostServicesScreen(
    host: Host,
    repository: HostRepository,
    onBack: () -> Unit,
) {
    val s = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var snapshot by remember { mutableStateOf<HostServicesSnapshot?>(null) }
    var pendingUninstall by remember { mutableStateOf<ManagedServiceKind?>(null) }

    fun refresh() {
        scope.launch {
            loading = true
            error = null
            HostServicesManager
                .probe(host, repository)
                .onSuccess { snapshot = it }
                .onFailure { error = it.message ?: "SSH probe failed" }
            loading = false
        }
    }

    LaunchedEffect(host.id) { refresh() }

    Scaffold(
        topBar = {
            TermishHeader(
                title = "${host.name.ifBlank { host.hostname }} · ${s.hostsServices}",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { if (!loading && !busy) refresh() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = null)
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                loading && snapshot == null -> {
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
                error != null && snapshot == null -> {
                    Column(
                        Modifier.align(Alignment.Center).padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                        OutlinedButton(onClick = { refresh() }) {
                            Text(s.screen.reconnect)
                        }
                    }
                }
                else -> {
                    val snap = snapshot ?: HostServicesSnapshot()
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (snap.osName.isNotEmpty()) {
                            Text(
                                text = "${host.username}@${host.hostname}:${host.port} · ${snap.osName}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        ServiceCard(
                            title = s.screen.menuLabel,
                            info = snap.screen,
                            showRunning = true,
                            busy = busy,
                            onRestart = {
                                scope.launch {
                                    busy = true
                                    HostServicesManager
                                        .restartScreen(host, repository)
                                        .onSuccess { snackbar.showSnackbar("OK") }
                                        .onFailure { snackbar.showSnackbar(it.message ?: "Failed") }
                                    busy = false
                                    refresh()
                                }
                            },
                            onUninstall = { pendingUninstall = ManagedServiceKind.SCREEN },
                        )

                        ServiceCard(
                            title = "Herdr",
                            info = snap.herdr,
                            showRunning = false,
                            busy = busy,
                            onInstall = {
                                scope.launch {
                                    busy = true
                                    HostServicesManager
                                        .install(host, repository, ManagedServiceKind.HERDR)
                                        .onSuccess { out -> snackbar.showSnackbar(out.trim().take(120).ifEmpty { "OK" }) }
                                        .onFailure { snackbar.showSnackbar(it.message ?: "Failed") }
                                    busy = false
                                    refresh()
                                }
                            },
                            onRestart = null,
                            onUninstall = { pendingUninstall = ManagedServiceKind.HERDR },
                        )

                        ServiceCard(
                            title = "Mosh (mosh-server)",
                            info = snap.mosh,
                            showRunning = false,
                            busy = busy,
                            onInstall = {
                                scope.launch {
                                    busy = true
                                    HostServicesManager
                                        .install(host, repository, ManagedServiceKind.MOSH)
                                        .onSuccess { out -> snackbar.showSnackbar(out.trim().take(120).ifEmpty { "OK" }) }
                                        .onFailure { snackbar.showSnackbar(it.message ?: "Failed") }
                                    busy = false
                                    refresh()
                                }
                            },
                            onRestart = null,
                            onUninstall = { pendingUninstall = ManagedServiceKind.MOSH },
                        )
                    }
                }
            }
        }
    }

    pendingUninstall?.let { kind ->
        val label =
            when (kind) {
                ManagedServiceKind.SCREEN -> s.screen.menuLabel
                ManagedServiceKind.HERDR -> "Herdr"
                ManagedServiceKind.MOSH -> "Mosh"
            }
        AlertDialog(
            onDismissRequest = { pendingUninstall = null },
            title = { Text("${s.hostsDelete} $label") },
            text = { Text("确定在 ${host.name.ifBlank { host.hostname }} 上停止并卸载 $label 吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingUninstall = null
                        scope.launch {
                            busy = true
                            HostServicesManager
                                .uninstall(host, repository, kind)
                                .onSuccess { out -> snackbar.showSnackbar(out.trim().ifEmpty { "OK" }) }
                                .onFailure { snackbar.showSnackbar(it.message ?: "Failed") }
                            busy = false
                            refresh()
                        }
                    },
                ) {
                    Text(s.terminalConfirm, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingUninstall = null }) {
                    Text(s.terminalCancel)
                }
            },
        )
    }
}

@Composable
private fun ServiceCard(
    title: String,
    info: RemoteServiceInfo,
    showRunning: Boolean,
    busy: Boolean,
    onInstall: (() -> Unit)? = null,
    onRestart: (() -> Unit)?,
    onUninstall: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                val badgeText =
                    when {
                        !info.installed -> "未安装"
                        showRunning && info.running -> "运行中"
                        showRunning -> "已停止"
                        else -> "已安装"
                    }
                val badgeColor =
                    when {
                        !info.installed -> MaterialTheme.colorScheme.surfaceVariant
                        showRunning && !info.running -> MaterialTheme.colorScheme.errorContainer
                        else -> MaterialTheme.colorScheme.primaryContainer
                    }
                Surface(shape = MaterialTheme.shapes.small, color = badgeColor) {
                    Text(
                        badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }
            if (info.version.isNotEmpty()) {
                Text(
                    info.version,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (info.path.isNotEmpty()) {
                Text(
                    info.path,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (info.permissionNote.isNotEmpty()) {
                Text(
                    "权限/状态: ${info.permissionNote}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
            if (info.installed) {
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (onRestart != null) {
                        OutlinedButton(enabled = !busy, onClick = onRestart) {
                            Text("重启")
                        }
                    }
                    OutlinedButton(enabled = !busy, onClick = onUninstall) {
                        Text("卸载", color = MaterialTheme.colorScheme.error)
                    }
                }
            } else if (onInstall != null) {
                Spacer(Modifier.height(4.dp))
                OutlinedButton(enabled = !busy, onClick = onInstall) {
                    Text("安装")
                }
            }
        }
    }
}
