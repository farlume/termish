package dev.termish.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.ssh.AuthPrompt
import dev.termish.ssh.SshSession
import kotlinx.coroutines.delay

/**
 * Herdr 终端只读镜像：用 `hc read --json --lines N` 轮询渲染为可滚动文本。
 * 用途：`hc attach` 会切到备用屏（无本地 scrollback，滚不动历史），
 * 这里提供可自由回看的历史视图（只读，需要输入时切回接管模式）。
 */
@Composable
fun HerdrMirrorScreen(
    host: Host,
    repository: HostRepository,
    address: String,
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    activeSessionProvider: () -> SshSession? = { null },
    onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
) {
    var text by remember(address) { mutableStateOf("") }
    var error by remember(address) { mutableStateOf<String?>(null) }
    val scroll = rememberScrollState()

    LaunchedEffect(address) {
        // 轮询期间最多触发一次独立认证弹窗，避免取消口令后每 1.5s 反复弹窗打扰用户
        var promptConsumed = false
        while (true) {
            val active = activeSessionProvider()
            val promptCallback: (suspend (AuthPrompt) -> List<String>?)? =
                if (onAuthPrompt != null && !promptConsumed) {
                    { prompt ->
                        promptConsumed = true
                        onAuthPrompt(prompt)
                    }
                } else {
                    null
                }
            HerdrCoreManager
                .readTerminal(
                    host = host,
                    repository = repository,
                    address = address,
                    activeSession = active,
                    onAuthPrompt = promptCallback,
                ).onSuccess {
                    text = it
                    error = null
                }.onFailure { error = it.message }
            delay(1_500)
        }
    }

    Column(
        modifier
            .fillMaxSize()
            .background(Color(0xFF121216)),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(Color(0xFF1A1A20))
                .padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "只读镜像 · $title",
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onBack) {
                Text("close ×", fontFamily = FontFamily.Monospace)
            }
        }
        if (error != null) {
            Text(
                error.orEmpty(),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            SelectionContainer {
                Text(
                    text = text.ifEmpty { "读取中…" },
                    color = Color.White.copy(alpha = 0.92f),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(scroll)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
        }
    }
}
