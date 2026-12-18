package dev.termish.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import dev.termish.data.HostRepository
import dev.termish.ssh.AuthPrompt
import dev.termish.ssh.SshSession
import dev.termish.ui.theme.Spacing
import dev.termish.util.monospaceFontFamily
import kotlinx.coroutines.delay

/** 只读页不挂载 PTY，不改变尺寸。用户滚动回看时停止跟随末尾。 */
@Composable
internal fun HerdrMirrorScreen(
    target: WorkspaceTarget,
    workspace: WorkspaceState,
    repository: HostRepository,
    activeSession: SshSession?,
    allowFallback: Boolean,
    onAuthPrompt: suspend (AuthPrompt) -> List<String>?,
    foreground: Boolean,
    busy: Boolean,
    onTakeOver: () -> Unit,
    onBack: () -> Unit,
) {
    val s = LocalAppStrings.current
    val w = s.workspace
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    var text by remember(target, activeSession) { mutableStateOf(workspace.previewText(target, activeSession)) }
    var failed by remember(target) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    var follow by remember(target) { mutableStateOf(true) }
    PlatformBackHandler(enabled = true, onBack = onBack)
    LaunchedEffect(target) {
        focus.clearFocus(force = true)
        keyboard?.hide()
    }
    LaunchedEffect(target, foreground, activeSession) {
        if (!foreground) return@LaunchedEffect
        if (activeSession == null && !allowFallback) {
            failed = true
            return@LaunchedEffect
        }
        var prompted = false
        while (true) {
            val result =
                HerdrCoreManager.readTerminal(
                    host = target.host,
                    repository = repository,
                    address = target.item.address,
                    activeSession = activeSession,
                    onAuthPrompt = { prompt ->
                        if (prompted) {
                            null
                        } else {
                            prompted = true
                            onAuthPrompt(prompt)
                        }
                    },
                )
            failed = result.isFailure
            result.onSuccess { latest ->
                if (activeSession != null) workspace.rememberPreview(target, activeSession, latest)
                follow = text == null || !scroll.canScrollForward
                text = latest
            }
            if (failed) break
            delay(1_500)
        }
    }
    LaunchedEffect(scroll.maxValue, text) {
        if (follow && text != null) scroll.scrollTo(scroll.maxValue)
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(colors.background)
            .pointerInput(Unit) { detectTapGestures { } }
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            Modifier.fillMaxWidth().background(colors.surface).padding(vertical = Spacing.Sm, horizontal = Spacing.Xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, s.navBack, tint = colors.onSurface) }
            Column(Modifier.weight(1f)) {
                Text(target.title, color = colors.onSurface, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${target.host.displayName} · ${w.readOnly}",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (failed) Text(w.viewFailed, color = colors.error, modifier = Modifier.padding(Spacing.Md))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            SelectionContainer {
                Text(
                    text.orEmpty(),
                    color = colors.onBackground,
                    fontFamily = monospaceFontFamily(),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.fillMaxSize().verticalScroll(scroll).padding(Spacing.Md),
                )
            }
        }
        Button(
            onClick = onTakeOver,
            enabled = !busy && text != null && !failed,
            modifier = Modifier.padding(Spacing.Md).fillMaxWidth(),
        ) { Text(if (busy) w.opening else w.takeOver) }
    }
}
