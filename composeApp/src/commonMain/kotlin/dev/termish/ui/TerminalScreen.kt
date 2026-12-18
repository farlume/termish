package dev.termish.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Monitor
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.termish.data.AppSettings
import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.data.SECRET_SERVICE
import dev.termish.data.SecretStore
import dev.termish.data.asrKeyAccount
import dev.termish.screen.ScreenSession
import dev.termish.screen.ScreenUiState
import dev.termish.ssh.SftpSession
import dev.termish.term.argbToRgb
import dev.termish.ui.PIP_DEFAULT_H
import dev.termish.ui.PIP_DEFAULT_W
import dev.termish.ui.theme.Sizes
import dev.termish.ui.theme.Spacing
import dev.termish.ui.theme.StatusColors
import dev.termish.ui.theme.TerminalTheme
import dev.termish.util.hapticTick
import dev.termish.util.monospaceFontFamily
import dev.termish.voice.AsrEngine
import dev.termish.voice.MicrophoneRecorder
import dev.termish.voice.createAsrEngine
import dev.termish.voice.rememberMicPermissionRequester
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.datetime.Clock

/** 终端页会话 tab：SSH/Mosh 终端 或 SFTP 文件浏览器。 */
sealed interface SessionTab {
    val id: String

    data class Terminal(
        val controller: TerminalController,
    ) : SessionTab {
        override val id: String get() = controller.sessionId
    }

    data class Sftp(
        val host: Host,
        val session: SftpSession?,
        val uiState: SftpUiState = SftpUiState(),
    ) : SessionTab {
        override val id: String get() = "sftp:${host.id}:${session?.hashCode() ?: "restored"}"
    }

    /** 远程屏幕（H.264 推流播放）——现作为终端 tab 内的小窗/全屏，不再独立展示。 */
    data class Screen(
        val host: Host,
        /** 归属的终端会话 id（小窗只在该 tab 显示）。 */
        val ownerSessionId: String,
        val session: ScreenSession?,
        val uiState: ScreenUiState = ScreenUiState(),
    ) : SessionTab {
        override val id: String get() = "screen:${host.id}:${session?.hashCode() ?: "restored"}"
    }
}

/** 终端页当前 tab 的配色：终端 tab 用终端主题，应用类页面 tab 用应用主题。 */
@Composable
private fun tabColors(
    current: SessionTab,
    theme: TerminalTheme,
): Pair<Color, Color> =
    if (current is SessionTab.Terminal) {
        theme.background() to theme.foreground()
    } else {
        MaterialTheme.colorScheme.background to MaterialTheme.colorScheme.onSurface
    }

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun TerminalScreen(
    tabs: List<SessionTab>,
    current: SessionTab,
    theme: TerminalTheme,
    settings: AppSettings,
    /** 终端内插入命令片段（全局库读取）。 */
    repository: HostRepository,
    onBack: () -> Unit,
    onSwitchTab: (SessionTab) -> Unit,
    onAddSession: () -> Unit,
    onCloseTab: (SessionTab) -> Unit,
    onOpenSftpPicker: () -> Unit,
    /** 文件管理（菜单项）：直接打开当前主机的 SFTP 文件管理视图，定位到给定目录。 */
    onOpenSftpForHost: (Host, String?) -> Unit = { _, _ -> },
    /** 收藏夹（菜单项）：列出当前主机收藏目录并跳转。 */
    onOpenFavorites: (Host) -> Unit = {},
    /** 收藏变更持久化（SFTP 页回调，AppRoot 落盘）。 */
    onFavoritesChanged: (Host, List<String>) -> Unit = { _, _ -> },
    /** SFTP 浏览路径即时持久化（崩溃/强杀不丢最后目录）。 */
    onSftpPathChanged: (Host, String) -> Unit = { _, _ -> },
    /** SFTP 断线重连：重建会话后替换 tab 中的 session（由 AppRoot 实现）。 */
    onReconnectSftp: (SessionTab.Sftp) -> Unit = {},
    /** 屏幕（菜单项）：打开当前主机的远程画面。 */
    onOpenScreen: (Host) -> Unit = {},
    /** 屏幕断线重连：重建推流会话替换 tab。 */
    onReconnectScreen: (SessionTab.Screen) -> Unit = {},
    /** 屏幕重连（就地全屏用，按主机定位会话）。 */
    onReconnectScreenForHost: (Host) -> Unit = {},
    /** 屏幕推流服务安装（引导卡片按钮；按主机定位会话）。 */
    onInstallScreenService: (Host, String?) -> Unit = { _, _ -> },
    /** 全屏推流参数切换（帧率/画质）：写远端配置后重建会话生效。 */
    onStreamConfigChange: (Host, Int, String) -> Unit = { _, _, _ -> },
    /** 终端页小窗：当前主机活跃屏幕会话的 uiState（null = 不显示）；点击 = 就地全屏。 */
    screenPip: ScreenUiState? = null,
    /** 主机卡直接打开画面时的全屏请求；普通终端菜单启动为 null。 */
    screenFullscreenRequestHostId: String? = null,
    onScreenFullscreenRequestConsumed: () -> Unit = {},
    /** 屏幕会话所属主机（全屏头部显示用；独立于 current tab）。 */
    pipHost: Host? = null,
    /** 小窗 ✕：关闭当前屏幕会话（由 AppRoot 销毁会话并移除条目）。 */
    onCloseScreenPip: () -> Unit = {},
    /** 终端 Tab 栏正下方的可选内嵌栏（如 Herdr App 状态条）。 */
    herdrBar: (@Composable () -> Unit)? = null,
    /** 终端画布区域内嵌的 Herdr switch 面板（非全屏，保留顶部 Tab 栏）。 */
    herdrOverlay: (@Composable () -> Unit)? = null,
) {
    val s = LocalAppStrings.current
    // 关闭 tab 前确认：x 太容易误触
    var pendingClose by remember { mutableStateOf<SessionTab?>(null) }
    // 背景在 statusBarsPadding 之前应用：状态栏/灵动岛区域与页面同色，
    // 避免终端黑色时顶部露出 App 浅色背景（或终端白色时露出深色背景）
    val (pageBackground, pageForeground) = tabColors(current, theme)
    // 屏幕小窗就地全屏（提升到 TerminalScreen 根层）：全屏画面要覆盖 tab 栏与
    // 状态栏区域，放在 TerminalBody 内会被 statusBarsPadding + TabBar 框成画布全屏（v1.5.1 反馈）
    var pipFullscreen by remember { mutableStateOf(false) }
    val setPipFullscreen: (Boolean) -> Unit = { fullscreen ->
        // 主机卡“远程画面”会投递一次自动展开请求；用户主动收起时同步消费，
        // 否则 screenPip 重组会再次把 pipFullscreen 拉回 true，看起来像返回无效。
        if (!fullscreen) onScreenFullscreenRequestConsumed()
        pipFullscreen = fullscreen
    }
    LaunchedEffect(screenPip, pipHost, screenFullscreenRequestHostId) {
        if (screenPip == null) {
            // 待连接条目失败/关闭后退出沉浸式，恢复终端与系统状态栏。
            pipFullscreen = false
        } else if (pipHost?.id == screenFullscreenRequestHostId) {
            pipFullscreen = true
            onScreenFullscreenRequestConsumed()
        }
    }
    // 屏幕尺寸（px）：全屏展开动画从小窗几何映射用
    var screenSize by remember { mutableStateOf(IntSize.Zero) }
    // 小窗位置/尺寸（提升到 TerminalScreen：全屏展开动画需要从小窗几何放大，
    // 且全屏时小窗离开组合不能重置——v1.4.0 回归同源）
    val pipDrag = remember { mutableStateOf(Offset.Zero) }
    val pipSizeW = remember { mutableStateOf(PIP_DEFAULT_W) }
    val pipSizeH = remember { mutableStateOf(PIP_DEFAULT_H) }
    // 全屏展开/收起动画进度（0 = 小窗几何，1 = 全屏）：从小窗位置尺寸放大，
    // 画面由 setOutputSurface 无缝续帧（用户反馈：中心展开不是小窗放大效果）
    val expandAnim = remember { Animatable(0f) }
    LaunchedEffect(pipFullscreen) {
        if (pipFullscreen) {
            expandAnim.snapTo(0f)
            expandAnim.animateTo(1f, animationSpec = tween(240))
        } else {
            expandAnim.animateTo(0f, animationSpec = tween(200))
        }
    }
    // 只在 tab id 真正变化时退出全屏。首次进入 TerminalScreen 不能执行：主机卡
    // 自动展开刚写入 true 时，初始 effect 若紧接着写 false，会让状态与动画脱节，
    // 最终画面停在全屏但返回按钮永远收不起。
    var fullscreenTabId by remember { mutableStateOf(current.id) }
    LaunchedEffect(current.id) {
        if (fullscreenTabId != current.id) setPipFullscreen(false)
        fullscreenTabId = current.id
    }
    // 沉浸式隐藏状态栏后 inset 归零：记录非全屏时的状态栏高度，
    // 全屏 header 内容下移与终端页 tab 栏对齐（用户反馈：按钮更靠上）
    val screenDensity = LocalDensity.current
    var lastStatusBarTop by remember { mutableIntStateOf(0) }
    // 收起动画完成（expandAnim 归零）后才更新状态栏高度：动画期间全屏层
    // 还在，此时沉浸式刚退出、inset 可能还是 0——提前更新会让头部主机名
    // 上跑到状态栏区域（用户反馈）。
    // ⚠️ 取最大值：状态栏恢复动画刚开始时 getTop 还是 0，直接赋值会把
    // lastStatusBarTop 置 0——下次全屏 header 的模拟状态栏 padding 失效
    // （用户反馈：自己写的状态栏没了）
    if (!pipFullscreen && expandAnim.value <= 0f) {
        lastStatusBarTop =
            maxOf(lastStatusBarTop, WindowInsets.statusBars.getTop(screenDensity))
    }
    // 全屏沉浸式：隐藏系统状态栏，画面铺满整个屏幕。
    // 收起动画期间保持隐藏（expandAnim > 0 仍 immersive）：动画结束（全屏层
    // 移除、回到终端页）才恢复状态栏——否则动画播放中状态栏突然刷出
    // （用户反馈：点击返回状态栏刷新一下）
    PlatformImmersiveMode(pipFullscreen || expandAnim.value > 0f)
    // 固定状态栏高度（px）：沉浸式隐藏状态栏时 statusBarsPadding 会归零，
    // 返回瞬间从无到有 → tab 页内容跳变（用户定位根因）。用记录值固定
    val statusBarTopPx = maxOf(lastStatusBarTop, WindowInsets.statusBars.getTop(screenDensity))
    val screenWidthDp = with(screenDensity) { screenSize.width.toDp() }
    val canSplit = screenWidthDp >= 720.dp && tabs.size >= 2
    var splitEnabled by remember { mutableStateOf(false) }
    val secondaryTab =
        if (canSplit && splitEnabled) {
            tabs.firstOrNull { it.id != current.id }
        } else {
            null
        }

    @Composable
    fun RenderTabContent(
        tab: SessionTab,
        modifier: Modifier = Modifier,
        tabHerdrOverlay: (@Composable () -> Unit)? = null,
    ) {
        Box(modifier) {
            when (tab) {
                is SessionTab.Terminal ->
                    TerminalBody(
                        controller = tab.controller,
                        theme = theme,
                        settings = settings,
                        repository = repository,
                        onBack = onBack,
                        pipFullscreen = pipFullscreen,
                        onPipFullscreenChange = setPipFullscreen,
                        // 收起动画播放中（全屏层还在缩回）：小窗延迟出现防闪烁
                        pipCollapsing = !pipFullscreen && expandAnim.value > 0f,
                        pipDrag = pipDrag,
                        pipSizeW = pipSizeW,
                        pipSizeH = pipSizeH,
                        onOpenSftpForHost = onOpenSftpForHost,
                        onOpenFavorites = onOpenFavorites,
                        onFavoritesChanged = onFavoritesChanged,
                        onSftpPathChanged = onSftpPathChanged,
                        onOpenScreen = onOpenScreen,
                        screenPip = screenPip,
                        onCloseScreenPip = onCloseScreenPip,
                        onInstallScreenService = onInstallScreenService,
                        onReconnectScreenForHost = onReconnectScreenForHost,
                        onStreamConfigChange = { host, fps, scale ->
                            onStreamConfigChange(host, fps, scale)
                        },
                        herdrOverlay = tabHerdrOverlay,
                    )
                is SessionTab.Sftp ->
                    SftpContent(
                        host = tab.host,
                        session = tab.session,
                        state = tab.uiState,
                        onBack = onBack,
                        onReconnect = { onReconnectSftp(tab) },
                        onFavoritesChanged = { favs -> onFavoritesChanged(tab.host, favs) },
                        onPathChanged = { p -> onSftpPathChanged(tab.host, p) },
                    )
                is SessionTab.Screen ->
                    ScreenContent(
                        host = tab.host,
                        session = tab.session,
                        state = tab.uiState,
                        onBack = onBack,
                        onReconnect = { onReconnectScreen(tab) },
                    )
            }
        }
    }

    Box(Modifier.fillMaxSize().background(pageBackground).onSizeChanged { screenSize = it }) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(top = with(screenDensity) { statusBarTopPx.toDp() }),
        ) {
            TerminalTabBar(
                tabs = tabs,
                current = current,
                barBackground = pageBackground,
                barForeground = pageForeground,
                onBack = onBack,
                onSwitch = onSwitchTab,
                onAdd = onAddSession,
                onClose = { pendingClose = it },
                onSftp = onOpenSftpPicker,
                theme = theme,
                canSplit = canSplit,
                splitEnabled = splitEnabled,
                onToggleSplit = { splitEnabled = !splitEnabled },
            )
            herdrBar?.invoke()
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (secondaryTab != null) {
                    Row(Modifier.fillMaxSize()) {
                        RenderTabContent(current, Modifier.weight(1f).fillMaxSize(), tabHerdrOverlay = herdrOverlay)
                        Box(
                            Modifier
                                .size(width = 1.dp, height = 2000.dp)
                                .background(MaterialTheme.colorScheme.outlineVariant),
                        )
                        RenderTabContent(secondaryTab, Modifier.weight(1f).fillMaxSize())
                    }
                } else {
                    RenderTabContent(current, Modifier.fillMaxSize(), tabHerdrOverlay = herdrOverlay)
                }
            }
        }

        pendingClose?.let { tab ->
            val host =
                when (tab) {
                    is SessionTab.Terminal -> tab.controller.host
                    is SessionTab.Sftp -> tab.host
                    is SessionTab.Screen -> tab.host
                }
            AlertDialog(
                onDismissRequest = { pendingClose = null },
                title = { Text(s.terminalCloseTabTitle) },
                text = { Text(s.terminalCloseTabBody("${host.username}@${host.hostname}")) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            pendingClose = null
                            onCloseTab(tab)
                        },
                    ) {
                        Text(s.terminalConfirm)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingClose = null }) {
                        Text(s.terminalCancel)
                    }
                },
            )
        }

        // 全屏画面覆盖层：根层（TabBar 之上），真全屏铺满；
        // 沉浸式（状态栏隐藏）由 PlatformImmersiveMode(pipFullscreen) 处理。
        // 展开/收起动画：从小窗【位置+尺寸】放大到全屏（ToDesk 同款），
        // 画面由 setOutputSurface 无缝续帧；收起反向缩小回小窗。
        // 动画期间保留在组合中（progress>0），退出动画播完才移除
        val expandP = expandAnim.value
        if ((pipFullscreen || expandP > 0f) && screenPip != null) {
            val fullHost = pipHost ?: (current as? SessionTab.Terminal)?.controller?.host
            if (fullHost != null) {
                // 小窗几何（px）：初始右上角（TopEnd + 8dp padding）+ 拖动偏移
                val edge = with(screenDensity) { 8.dp.toPx() }
                val pipW = pipSizeW.value * screenDensity.density
                val pipH = pipSizeH.value * screenDensity.density
                val sw = screenSize.width.toFloat()
                val sh = screenSize.height.toFloat()
                val pipCx = sw - pipW - edge + pipW / 2f + pipDrag.value.x
                val pipCy = edge + pipH / 2f + pipDrag.value.y
                ScreenContent(
                    host = fullHost,
                    session = null,
                    state = screenPip,
                    onBack = { setPipFullscreen(false) },
                    onReconnect = { onReconnectScreenForHost(fullHost) },
                    onInstallService = { password -> onInstallScreenService(fullHost, password) },
                    onClose = { setPipFullscreen(false) },
                    statusBarInsetTop = lastStatusBarTop,
                    // ⚠️ 之前漏传（默认空实现）——全屏切档位回调从未到达 AppRoot
                    onStreamConfigChange = { fps, scale ->
                        onStreamConfigChange(fullHost, fps, scale)
                    },
                    onFpsIndex = { fps -> screenPip?.streamFps = fps },
                    // 展开/收起动画期间不上真实视频面（黑底占位）：动画把整个
                    // 容器 graphicsLayer 缩放，部分设备 SurfaceView 表面不跟随
                    // 缩放 → 画面卡成小窗尺寸的「亮点」/黑屏（用户反馈）。
                    // 动画结束（expandP=1）再建面，surface 永远全尺寸创建。
                    videoEnabled = expandP >= 1f,
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .zIndex(100f)
                            // 小窗→全屏变换：scale 从小窗/屏幕比例到 1，
                            // translation 从小窗中心偏移到 0（画面内容连续）
                            .graphicsLayer {
                                val p = expandP
                                scaleX = (pipW / sw) + (1f - pipW / sw) * p
                                scaleY = (pipH / sh) + (1f - pipH / sh) * p
                                translationX = (pipCx - sw / 2f) * (1f - p)
                                translationY = (pipCy - sh / 2f) * (1f - p)
                            },
                )
            }
        }
    }
}

/** 终端主体：banner + 画布 + 工具栏 + 输入框（切换 tab 按会话 id 重组）。 */
@Suppress("DEPRECATION") // Compose 1.8 新 Clipboard 尚无稳定的跨平台纯文本构造 API。
@Composable
private fun TerminalBody(
    controller: TerminalController,
    theme: TerminalTheme,
    settings: AppSettings,
    repository: HostRepository,
    onBack: () -> Unit,
    /** 屏幕小窗就地全屏状态（提升到 TerminalScreen：全屏层在根层）。 */
    pipFullscreen: Boolean,
    /** 全屏状态变更回调。 */
    onPipFullscreenChange: (Boolean) -> Unit,
    /** 收起动画播放中（全屏层缩回期间小窗延迟出现，防闪烁）。 */
    pipCollapsing: Boolean = false,
    /** 小窗位置/尺寸（TerminalScreen 持有：全屏展开动画需要）。 */
    pipDrag: MutableState<Offset>,
    pipSizeW: MutableState<Float>,
    pipSizeH: MutableState<Float>,
    /** 文件管理（菜单项）：打开当前主机的 SFTP 文件管理视图，定位到给定目录。 */
    onOpenSftpForHost: (Host, String?) -> Unit = { _, _ -> },
    /** 收藏夹（菜单项）：列出当前主机收藏目录并跳转。 */
    onOpenFavorites: (Host) -> Unit = {},
    /** 收藏变更持久化（SFTP 页回调，AppRoot 落盘）。 */
    onFavoritesChanged: (Host, List<String>) -> Unit = { _, _ -> },
    /** SFTP 浏览路径即时持久化（崩溃/强杀不丢最后目录）。 */
    onSftpPathChanged: (Host, String) -> Unit = { _, _ -> },
    /** 屏幕（菜单项）：打开当前主机的远程画面。 */
    onOpenScreen: (Host) -> Unit = {},
    /** 终端页小窗：当前主机活跃屏幕会话的 uiState（点击 = 就地全屏）。 */
    screenPip: ScreenUiState? = null,
    /** 小窗 ✕：关闭当前屏幕会话（由 AppRoot 销毁会话并移除条目）。 */
    onCloseScreenPip: () -> Unit = {},
    /** 屏幕推流服务安装（引导卡片按钮；就地全屏用当前主机）。 */
    onInstallScreenService: (Host, String?) -> Unit = { _, _ -> },
    /** 屏幕重连（就地全屏用，按主机定位会话）。 */
    onReconnectScreenForHost: (Host) -> Unit = {},
    /** 全屏推流参数切换（帧率/画质）：写远端配置后重建会话生效。 */
    onStreamConfigChange: (Host, Int, String) -> Unit = { _, _, _ -> },
    /** Herdr App 内嵌 switch 面板：仅覆盖终端画布区，保留底部快捷键工具栏。 */
    herdrOverlay: (@Composable () -> Unit)? = null,
) {
    val s = LocalAppStrings.current
    val clipboard = LocalClipboardManager.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var ctrlActive by remember { mutableStateOf(false) }
    var altActive by remember { mutableStateOf(false) }
    var inputValue by remember { mutableStateOf(TextFieldValue("")) }
    // 已提交基线：输入法组合态（拼音等）不参与 diff，提交时才更新
    var committedText by remember { mutableStateOf("") }
    // 命令片段插入面板
    var snippetOpen by remember { mutableStateOf(false) }
    // Git 面板（FAB 与工具栏「⎇」键共用开关）
    var gitPanelOpen by remember { mutableStateOf(false) }
    // 右下角功能菜单展开状态（语音 / Git / 未来功能）
    var toolMenuOpen by remember { mutableStateOf(false) }

    // ---- 终端端口转发 ----
    var portForwardDialogOpen by remember(controller) { mutableStateOf(false) }
    var portForwardInput by remember(controller) { mutableStateOf("") }
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current

    // ---- 终端内联图片全屏预览 ----
    var previewImageBytes by remember(controller) { mutableStateOf<ByteArray?>(null) }
    val imageSaver =
        rememberFileSaver { _, sink ->
            val bytes = previewImageBytes
            if (bytes != null) {
                runCatching {
                    sink.write(bytes)
                }.also { sink.close() }
                scope.launch { snackbar.showSnackbar(s.terminalCopied) }
            } else {
                sink.close()
            }
        }

    // ---- 终端内容搜索 ----
    var searchOpen by remember(controller) { mutableStateOf(false) }
    var searchQuery by remember(controller) { mutableStateOf("") }
    val searchFocusRequester = remember { FocusRequester() }
    val searchKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    LaunchedEffect(searchOpen) {
        if (searchOpen) {
            delay(80)
            runCatching { searchFocusRequester.requestFocus() }
            searchKeyboard?.show()
        }
    }
    var activeSearchIndex by remember(controller) { mutableIntStateOf(0) }
    var searchScrollSeq by remember(controller) { mutableIntStateOf(0) }
    val searchMatches =
        if (searchOpen && searchQuery.isNotEmpty()) {
            remember(controller, searchQuery, controller.frame) {
                dev.termish.term.TerminalSearch
                    .search(controller.buffer, searchQuery)
            }
        } else {
            emptyList()
        }
    LaunchedEffect(searchOpen, searchQuery) {
        if (searchOpen && searchMatches.isNotEmpty()) {
            activeSearchIndex = searchMatches.lastIndex
            searchScrollSeq++
        } else {
            activeSearchIndex = 0
        }
    }

    // ---- 终端文件上传（菜单项：选目录 → 系统文件选择器 → SFTP 流式上传）----
    val uploader = remember(controller) { TerminalFileUploader(controller, scope) }
    var uploadState by remember { mutableStateOf<UploadUiState>(UploadUiState.Idle) }
    uploader.onState = { st -> uploadState = st }
    // 目标目录对话框：workdir 探测完成后填充（当前目录 + /tmp）
    var uploadDirDialog by remember { mutableStateOf(false) }
    var uploadTargets by remember { mutableStateOf<List<String>>(emptyList()) }
    // 已选目标目录（文件选择器回调时使用）
    var uploadDir by remember { mutableStateOf("") }
    // 系统文件选择器：多选，逐文件回调 → 入队串行上传
    val filePicker =
        rememberFilePicker(
            onPicked = { file ->
                val dir = uploadDir
                if (dir.isNotBlank()) {
                    uploader.enqueue(file, dir)
                } else {
                    file.close()
                }
            },
        )

    // ---- 屏幕小窗：就地全屏状态（点击小窗展开，返回/✕ 收起）----
    // 状态已提升到 TerminalScreen（全屏层在根层，见 TerminalScreen）

    // ---- 语音输入（画布悬浮麦克风 FAB，按住说话、松手发送）----
    val micPermission = rememberMicPermissionRequester()
    var voiceState by remember { mutableStateOf(VoiceUiState.IDLE) }
    var voiceSession by remember { mutableStateOf<AsrEngine?>(null) }
    // 按下标志：权限弹窗/建连异步，松手先于授权回调时凭它取消启动
    var voicePressActive by remember { mutableStateOf(false) }
    var voiceStartMs by remember { mutableStateOf(0L) }

    /** 实时音量 0..1（录音回调更新，波浪动画消费）。 */
    var voiceLevel by remember { mutableFloatStateOf(0f) }

    /** 实时转写文本（中间结果，边说边出字）。 */
    var voicePartial by remember { mutableStateOf("") }

    /** 录音已进行秒数（中央浮层计时）。 */
    var voiceSeconds by remember { mutableIntStateOf(0) }

    /** 画布区域尺寸（录音组拖动钳制边界）。 */
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    /** 录音组拖拽偏移（水平居中初始位 + 偏移；会话内保持；长按待机按钮可重置回中央）。 */
    var voiceDrag by remember { mutableStateOf(Offset.Zero) }
    val recorder = remember { MicrophoneRecorder() }

    /** 语音输入最长时长（防呆，到点自动发送）。 */
    val voiceMaxMs = 60_000L

    /** PCM16 小端 → 归一化 RMS 音量（录音线程调用，UI 经 scope.launch 更新）。 */
    fun pcmLevel(pcm: ByteArray): Float {
        if (pcm.size < 2) return 0f
        var sum = 0.0
        var i = 0
        while (i < pcm.size - 1) {
            val s = ((pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()
            sum += s.toDouble() * s
            i += 2
        }
        val rms = kotlin.math.sqrt(sum / (pcm.size / 2))
        // 静音底噪压到 0（波浪不随噪声抖动）；饱和段留一点余量
        return (((rms / 32768.0) - 0.02) * 1.2).toFloat().coerceIn(0f, 1f)
    }

    fun resetVoice() {
        voiceSession = null
        voiceState = VoiceUiState.IDLE
        voicePressActive = false
        voiceLevel = 0f
        voicePartial = ""
        voiceSeconds = 0
    }

    fun onVoiceError(message: String) {
        recorder.stop()
        resetVoice()
        scope.launch { snackbar.showSnackbar(s.voice.error(message)) }
    }

    fun endVoice() {
        val session = voiceSession ?: return
        if (voiceState != VoiceUiState.LISTENING) return
        voicePressActive = false
        recorder.stop()
        val duration = Clock.System.now().toEpochMilliseconds() - voiceStartMs
        if (duration < 300L) {
            // 误触（点一下）：丢弃并提示
            session.abort()
            resetVoice()
            scope.launch { snackbar.showSnackbar(s.voice.holdToTalk) }
        } else {
            session.finish()
        }
    }

    fun beginVoice() {
        if (voiceState != VoiceUiState.IDLE) return
        if (settings.hapticFeedback) hapticTick()
        if (!settings.voiceInputEnabled) {
            scope.launch { snackbar.showSnackbar(s.voice.disabled) }
            return
        }
        // 取第一个启用的识别服务（provider 列表，可扩展）
        val provider = settings.asrProviders.firstOrNull { it.enabled }
        if (provider == null) {
            scope.launch { snackbar.showSnackbar(s.voice.notConfigured) }
            return
        }
        val apiKey = SecretStore.get(SECRET_SERVICE, asrKeyAccount(provider.id))
        if (apiKey.isNullOrBlank()) {
            scope.launch { snackbar.showSnackbar(s.voice.notConfigured) }
            return
        }
        voicePressActive = true
        micPermission.request { granted ->
            // 授权弹窗期间用户已松手：不启动
            if (!voicePressActive) return@request
            if (!granted) {
                resetVoice()
                scope.launch { snackbar.showSnackbar(s.voice.noPermission) }
                return@request
            }
            val session = createAsrEngine(provider, apiKey)
            voiceSession = session
            session.onState = { st ->
                scope.launch {
                    voiceState =
                        when (st) {
                            AsrEngine.State.LISTENING -> VoiceUiState.LISTENING
                            AsrEngine.State.FINALIZING -> VoiceUiState.RECOGNIZING
                            else -> VoiceUiState.IDLE
                        }
                }
            }
            session.onFinalText = { text ->
                scope.launch {
                    resetVoice()
                    // 正常发送：终端已有输入回显，不弹 toast（只有错误/超时/误触提示）
                    controller.sendText(text)
                }
            }
            session.onPartial = { text ->
                scope.launch { voicePartial = text }
            }
            session.onError = { msg -> scope.launch { onVoiceError(msg) } }
            session.start()
            val ok =
                recorder.start(
                    onData = { pcm ->
                        session.sendPcm(pcm)
                        // 音量波浪：RMS 每 200ms 更新一次，动画层插值平滑。
                        // 录音线程直接写（snapshot 写线程安全）：launch 到主线程
                        // 会有调度延迟，主线程忙时静音检测读到旧音量误判静音发送
                        voiceLevel = pcmLevel(pcm)
                    },
                    onError = { msg -> scope.launch { onVoiceError(msg) } },
                )
            if (!ok) {
                session.abort()
                resetVoice()
            } else {
                voiceStartMs = Clock.System.now().toEpochMilliseconds()
                // 到点自动结束并发送（防呆：忘记松手/按住不动）
                scope.launch {
                    delay(voiceMaxMs)
                    if (voiceSession === session && voiceState == VoiceUiState.LISTENING) {
                        scope.launch { snackbar.showSnackbar(s.voice.timeout) }
                        endVoice()
                    }
                }
            }
        }
    }

    // 录音计时：LISTENING 期间每秒递增（浮层显示已录时长）
    LaunchedEffect(voiceState) {
        if (voiceState == VoiceUiState.LISTENING) {
            voiceSeconds = 0
            while (voiceState == VoiceUiState.LISTENING) {
                delay(1000)
                voiceSeconds++
            }
        }
    }

    // 对讲机模式：静音自动结束（免持）。连续静音 ~3.0s 且已录 >800ms 时
    // 自动结束发送——边说边看屏幕不用再点结束；阈值放宽容忍轻声说话
    // （RMS ~650 对应音量 0.02，正常说话 0.05-0.3）与句中 1-3s 停顿
    // （2s 会把思考停顿误发送，用户反馈「说到一半就断了」）。
    LaunchedEffect(voiceState) {
        if (voiceState == VoiceUiState.LISTENING) {
            var silentTicks = 0
            while (voiceState == VoiceUiState.LISTENING) {
                delay(200)
                val elapsed = Clock.System.now().toEpochMilliseconds() - voiceStartMs
                if (elapsed > 800L) {
                    if (voiceLevel < 0.02f) {
                        silentTicks++
                        if (silentTicks >= 15) {
                            endVoice()
                            break
                        }
                    } else {
                        silentTicks = 0
                    }
                }
            }
        }
    }

    // 上传完成/失败提示（监听状态变化）
    LaunchedEffect(uploadState) {
        when (val st = uploadState) {
            is UploadUiState.Done -> {
                if (st.count > 0) {
                    // 自动把远端路径输入终端（多文件空格拼接，光标处即打即用）
                    if (st.paths.isNotEmpty()) {
                        controller.sendText(st.paths.joinToString(" "))
                    }
                    snackbar.showSnackbar(s.upload.done(st.count))
                }
                uploadState = UploadUiState.Idle
            }
            is UploadUiState.Failed -> {
                snackbar.showSnackbar(s.upload.failed(st.message))
                uploadState = UploadUiState.Idle
            }
            else -> {}
        }
    }

    // 上传目标目录选择对话框：当前目录（探测到才出现）/ 临时目录，卡片式选项
    if (portForwardDialogOpen) {
        AlertDialog(
            onDismissRequest = { portForwardDialogOpen = false },
            title = { Text(s.terminalPortForward) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = portForwardInput,
                            onValueChange = { portForwardInput = it.filter { ch -> ch.isDigit() } },
                            modifier = Modifier.weight(1f),
                            placeholder = { Text("3000 / 5173 / 8080") },
                            singleLine = true,
                        )
                        Button(
                            onClick = {
                                val port = portForwardInput.toIntOrNull()
                                if (port != null && port in 1..65535) {
                                    controller.startPortForward(port)
                                    portForwardInput = ""
                                }
                            },
                        ) {
                            Text("+")
                        }
                    }
                    controller.portForwards.forEach { fwd ->
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { uriHandler.openUri("http://127.0.0.1:${fwd.localPort}") }
                                    .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "127.0.0.1:${fwd.localPort} -> ${fwd.remoteHost}:${fwd.remotePort}",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = { controller.stopPortForward(fwd.localPort) },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(Icons.Filled.Close, contentDescription = null)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { portForwardDialogOpen = false }) {
                    Text(s.terminalConfirm)
                }
            },
        )
    }

    if (uploadDirDialog) {
        AlertDialog(
            onDismissRequest = { uploadDirDialog = false },
            title = { Text(s.upload.dirTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    uploadTargets.forEach { dir ->
                        if (dir == "/tmp") {
                            UploadDirOptionCard(
                                icon = Icons.Filled.FolderOpen,
                                title = s.upload.dirTmp,
                                subtitle = "/tmp",
                                onClick = {
                                    uploadDirDialog = false
                                    uploadDir = dir
                                    filePicker()
                                },
                            )
                        } else {
                            UploadDirOptionCard(
                                icon = Icons.Filled.FolderOpen,
                                title = s.upload.dirCurrent,
                                subtitle = dir,
                                onClick = {
                                    uploadDirDialog = false
                                    uploadDir = dir
                                    filePicker()
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { uploadDirDialog = false }) { Text(s.terminalCancel) }
            },
        )
    }

    // 底部悬浮工具栏内容高度（不含导航条/键盘 padding），用于计算画布平移量
    // （键盘弹起时展开行的覆盖增量）
    var toolbarHeightPx by remember { mutableFloatStateOf(0f) }
    // 工具栏常驻两行高度（不含展开行 3/4）：画布布局只按它算——展开/收起
    // 不改画布尺寸，也就不触发 PTY resize（TUI 整体重排闪屏）；展开行覆盖画布
    var toolbarBaseHeightPx by remember { mutableFloatStateOf(0f) }
    // 工具栏整体遮盖高度（含导航条/键盘 padding）：连接指示器据此在
    // 「画布−工具栏」可见区域内居中，视觉重心不上偏（同 HerdrInstallGuide）
    var toolbarOverlayPx by remember { mutableFloatStateOf(0f) }
    val inputFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    // 键盘是否弹出：ime inset 高于导航条即认为弹出（跨平台，isImeVisible 仅 Android 有）
    val imeVisible =
        WindowInsets.ime.getBottom(LocalDensity.current) >
            WindowInsets.navigationBars.getBottom(LocalDensity.current)
    // 点画布/键盘按钮：焦点变更与输入连接建立是异步的，立即 show() 常被忽略，
    // 延迟一小拍再显式拉起键盘。
    val showKeyboard: () -> Unit = {
        inputFocusRequester.requestFocus()
        scope.launch {
            delay(150)
            keyboardController?.show()
        }
    }

    // OSC 10/11/12 应答用的默认色跟随当前终端主题：
    // herdr 等 TUI 会查询默认前景/背景色来决定自身配色，
    // 若硬编码暗色值，浅色主题下会把整个界面渲染成黑色。
    LaunchedEffect(theme) {
        val b = controller.buffer
        b.defaultFgRgb = argbToRgb(theme.foreground)
        b.defaultBgRgb = argbToRgb(theme.background)
        b.defaultCursorRgb = argbToRgb(theme.cursor)
    }

    // 终端页只注册一个返回处理器，按视觉层级从上到下收起。
    // 避免依赖 Compose BackHandler 的注册顺序；新增终端内全屏层时必须加入此处。
    PlatformBackHandler(enabled = true) {
        when (
            terminalBackTarget(
                screenFullscreen = pipFullscreen,
                voiceActive = voiceState != VoiceUiState.IDLE,
                gitOpen = gitPanelOpen,
                toolMenuOpen = toolMenuOpen,
                snippetsOpen = snippetOpen,
                selectionActive = controller.selection.isActive,
            )
        ) {
            TerminalBackTarget.CLOSE_SCREEN -> onPipFullscreenChange(false)
            TerminalBackTarget.CANCEL_VOICE -> {
                voiceSession?.abort()
                recorder.stop()
                resetVoice()
            }
            TerminalBackTarget.CLOSE_GIT -> gitPanelOpen = false
            TerminalBackTarget.CLOSE_TOOL_MENU -> toolMenuOpen = false
            TerminalBackTarget.CLOSE_SNIPPETS -> snippetOpen = false
            TerminalBackTarget.CLEAR_SELECTION -> {
                controller.selection.clear()
                controller.frame++
            }
            TerminalBackTarget.EXIT -> onBack()
        }
    }

    // OSC 52：远端程序（nvim/yazi/tmux）写系统剪贴板（静默写入，不弹提示，
    // 避免 herdr 拖拽/滚动误触复制时反复打扰）
    controller.onRemoteClipboard = { text ->
        clipboard.setText(AnnotatedString(text))
    }

    // 光标闪烁：连接建立后周期性切换可见性并重绘
    LaunchedEffect(controller.status, settings.cursorBlink) {
        while (controller.status == ConnStatus.CONNECTED) {
            delay(530)
            if (settings.cursorBlink) {
                controller.blinkCursor()
            }
        }
    }

    // 连接成功触感反馈（刚进入 CONNECTED 的那一次）
    var prevStatus by remember { mutableStateOf(controller.status) }
    LaunchedEffect(controller.status) {
        if (controller.status == ConnStatus.CONNECTED && prevStatus != ConnStatus.CONNECTED) {
            if (settings.hapticFeedback) hapticTick()
        }
        prevStatus = controller.status
    }

    // 顶部安全区由 TerminalScreen 统一避让，主体紧接会话栏。
    Column(Modifier.fillMaxSize()) {
        // 会话主体：切换 tab 时按会话唯一 id 整体重组（输入框/局部状态独立）
        key(controller.sessionId) {
            // 等 TerminalView 量到真实画布尺寸后再建连，避免 PTY 先以 80x24 起、
            // 让 herdr 等远端复用器附着瞬间按错误窗口尺寸布局。
            // 放 key 块内：每个会话独立，切换/新建 tab 都会重新建连。
            var connectSent by remember { mutableStateOf(false) }
            // 工具栏展开行 3/4（会话内保持）：状态上提至调用方，画布按常驻高度
            // 布局、展开行覆盖画布（不 resize 不闪）；记忆在 key 块内随会话独立
            // 工具栏展开行 3/4（会话内保持）：状态上提至调用方，画布按常驻高度
            // 布局、展开行覆盖画布（不 resize 不闪）；记忆在 key 块内随会话独立
            var toolbarExpanded by remember { mutableStateOf(false) }

            // 顶部 banner 文案：错误/断开/失联（连接中走画布居中指示器，见下）
            val bannerText =
                when {
                    controller.linkLostSeconds >= LINK_LOST_THRESHOLD_SECONDS ->
                        s.terminalMoshLostContact(controller.linkLostSeconds)
                    controller.errorMessage != null -> controller.errorMessage
                    controller.status == ConnStatus.ERROR -> s.terminalFailed
                    else -> null
                }
            // 状态标志：浮层 banner 用（关闭/重连按钮的显隐）
            val bannerIsError = controller.status == ConnStatus.ERROR || controller.status == ConnStatus.CLOSED
            // ✕ 仅当 banner 实际显示 errorMessage 文案时才出现：连接中/失联文案
            // 优先级更高，此时清 errorMessage 不改变文案、徒增困惑
            val bannerDismissable =
                controller.errorMessage != null &&
                    controller.status != ConnStatus.CONNECTING &&
                    controller.linkLostSeconds < LINK_LOST_THRESHOLD_SECONDS
            val bannerReconnectable = controller.status == ConnStatus.ERROR || controller.status == ConnStatus.CLOSED

            // 终端画布 + 悬浮工具栏：画布底边与工具栏顶边对齐（不被工具栏盖住）。
            // 画布按「常驻两行」高度布局（[toolbarBaseHeightPx]）：展开行 3/4 覆盖
            // 画布底部而非压缩画布——不触发 PTY resize，herdr 等 TUI 不重排不闪屏。
            // 键盘弹起时不挤压画布（adjustNothing），工具栏上移会遮住画布底部，
            // 由 TerminalView 向上平移保证光标可见；平移量除键盘外也计入展开行
            // 覆盖高度（键盘收起即归位，顶部 herdr 菜单等始终可见）。
            // 末尾 12dp 是画布与工具栏之间的视觉间距余量。
            val density = LocalDensity.current
            // 导航条高度（px，键盘收起时的值）：工具栏被 navigationBarsPadding 抬高，
            // 而 TerminalView 的让位基于 Box 底（延伸到屏底）——不补 nav 会重叠
            // nav-9dp（手势导航约 25dp → 终端底行被盖住大半）。remember 固定首次
            // 值：键盘弹起时 navigationBars inset 可能变化（报 0），固定值防止画布
            // 随键盘 resize（TUI 重排闪屏）
            val navInsets = WindowInsets.navigationBars
            val navBarsBottomPx = remember { navInsets.getBottom(density) }
            val coveredBottomPx =
                WindowInsets.ime.getBottom(density).toFloat() +
                    with(density) { 12.dp.toPx() } +
                    // 展开行 3/4 的覆盖高度（展开时 >0；仅键盘弹起时平移生效）
                    (toolbarHeightPx - toolbarBaseHeightPx)
            // 画布四周留出小间距，文字不贴屏幕边缘；行列按内缩后宽度自动重算
            TerminalCanvas(
                Modifier
                    .weight(1f)
                    .clipToBounds()
                    .background(theme.background())
                    .onSizeChanged { canvasSize = it },
            ) {
                when {
                    controller.herdrNeedsInstall || controller.herdrInstalling -> {
                        // 底部让出工具栏高度：卡片在「画布−工具栏」区域内居中，视觉重心不上偏
                        HerdrInstallGuide(controller, with(density) { (toolbarHeightPx + navBarsBottomPx).toDp() })
                    }
                    controller.moshNeedsInstall || controller.moshInstalling -> {
                        MoshInstallGuide(controller, with(density) { (toolbarHeightPx + navBarsBottomPx).toDp() })
                    }
                    // 屏幕推流服务缺失：终端画布中央显示安装引导（小窗同步显示
                    // 提示；打开屏幕即可见，无需先进全屏——v1.6.0 用户反馈）
                    screenPip?.serviceMissing == true -> {
                        ScreenServiceGuide(
                            installing = screenPip.installing,
                            installLog = screenPip.installLog,
                            ffmpegMissing = screenPip.ffmpegMissing,
                            needsUpgrade = screenPip.relayNeedsUpgrade,
                            needsSudoPassword = screenPip.needsSudoPassword,
                            onInstall = { password -> onInstallScreenService(controller.host, password) },
                            modifier =
                                Modifier.padding(
                                    bottom = with(density) { (toolbarHeightPx + navBarsBottomPx).toDp() },
                                ),
                        )
                    }
                    else -> {
                        TerminalView(
                            controller = controller,
                            theme = theme,
                            fontSizeSp = settings.terminalFontSize.toFloat(),
                            targetCols = settings.terminalTargetCols,
                            coveredBottomPx = coveredBottomPx,
                            keyboardVisible = imeVisible,
                            onReady = { cols, rows ->
                                // 等工具栏高度量到后（sizeStable）建连：画布尺寸已扣除工具栏区域，
                                // 避免先用"含被盖住区域"的错误行数起 PTY
                                if (!connectSent && toolbarBaseHeightPx > 0f) {
                                    connectSent = true
                                    controller.connect(cols, rows)
                                }
                            },
                            // 首帧工具栏未量到时画布偏高是中间尺寸：跳过 resize/onReady，
                            // 避免错误行数起 PTY 后再 resize（TUI 整体重排跳动）
                            sizeStable = toolbarBaseHeightPx > 0f,
                            onCopy = { text ->
                                clipboard.setText(AnnotatedString(text))
                                scope.launch { snackbar.showSnackbar(s.terminalCopied) }
                            },
                            onOpenPath = { rawPath ->
                                scope.launch {
                                    val wd =
                                        runCatching {
                                            TerminalGitCommandRunner(controller).fetchWorkdir()
                                        }.getOrNull()
                                    val resolved =
                                        dev.termish.term.TerminalLinkDetector
                                            .resolveRemotePath(rawPath, wd)
                                    if (resolved != null) {
                                        val dir =
                                            if (resolved.endsWith("/") || !resolved.substringAfterLast('/').contains('.')) {
                                                resolved
                                            } else {
                                                resolved.substringBeforeLast('/').ifEmpty { "/" }
                                            }
                                        onOpenSftpForHost(controller.host, dir)
                                    } else {
                                        clipboard.setText(AnnotatedString(rawPath))
                                        snackbar.showSnackbar(s.terminalCopied)
                                    }
                                }
                            },
                            onOpenImage = { bytes -> previewImageBytes = bytes },
                            searchMatches = searchMatches,
                            activeSearchMatchIndex =
                                if (searchMatches.isNotEmpty()) {
                                    activeSearchIndex.coerceIn(0, searchMatches.lastIndex)
                                } else {
                                    -1
                                },
                            searchScrollRow =
                                searchMatches.getOrNull(activeSearchIndex.coerceIn(0, (searchMatches.size - 1).coerceAtLeast(0)))?.absRow,
                            searchScrollSeq = searchScrollSeq,
                            modifier =
                                Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 6.dp, vertical = 4.dp)
                                    // 只让出常驻两行高度：展开行 3/4 覆盖画布（不压缩、
                                    // 不 resize、不重排），展开收起零闪屏。
                                    // 让位补导航条：工具栏被 navigationBarsPadding 抬高，
                                    // 不补则终端底行被工具栏盖住（见 navBarsBottomPx）
                                    .padding(
                                        bottom =
                                            with(density) {
                                                (toolbarBaseHeightPx + navBarsBottomPx).toDp() +
                                                    12.dp
                                            },
                                    ),
                        )
                    }
                }

                // Herdr App switch 面板：盖在终端画布之上、底部快捷键栏之上
                herdrOverlay?.let { overlay ->
                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(
                                bottom = with(density) { (toolbarBaseHeightPx + navBarsBottomPx).toDp() },
                            ),
                    ) {
                        overlay()
                    }
                }

                // 连接中：可见画布内居中指示器（首连/重连共用），淡入淡出——连接完成
                // 平滑消失，不留顶部浮层痕迹（错误/断开/失联仍走顶部 banner）。
                // 颜色随终端主题：应用浅色主题时不在深色画布上浮出亮色胶囊
                ConnectingIndicator(
                    visible = controller.status == ConnStatus.CONNECTING,
                    text =
                        if (controller.reconnectCount > 0) {
                            when (controller.reconnectCause) {
                                SessionReconnectCause.FOREGROUND_RESUME ->
                                    s.terminalRestoringAfterBackgroundN(controller.reconnectCount)
                                SessionReconnectCause.NETWORK_CHANGED ->
                                    s.terminalRestoringAfterNetworkChangeN(controller.reconnectCount)
                                SessionReconnectCause.CONNECTION_LOST, null ->
                                    s.terminalReconnectingN(controller.reconnectCount)
                            }
                        } else {
                            s.terminalConnecting
                        },
                    bottomOverlay = with(density) { toolbarOverlayPx.toDp() },
                    containerColor = theme.background(),
                    contentColor = theme.foreground(),
                    modifier = Modifier.align(Alignment.Center),
                )

                // 顶部浮层 banner：盖在画布上（不占布局空间、不把画布顶下来）
                bannerText?.let { message ->
                    ErrorBanner(
                        message = message,
                        isError = bannerIsError,
                        onDismiss =
                            if (bannerDismissable) {
                                { controller.dismissError() }
                            } else {
                                null
                            },
                        onReconnect =
                            if (bannerReconnectable) {
                                { controller.reconnect() }
                            } else {
                                null
                            },
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                }

                TermishSnackbarHost(snackbar, Modifier.align(Alignment.TopCenter))

                // Git 悬浮面板：右侧悬浮按钮（可拖动）+ 状态/diff 面板（跟随终端主题）。
                // git 命令走独立 exec 通道（SSH 复用已认证连接 / mosh 控制面连接），
                // 不注入交互终端；工具栏「⎇」键可展开面板。
                GitOverlay(
                    connected = controller.status == ConnStatus.CONNECTED,
                    inAltScreen = controller.buffer.altScreen,
                    runner = remember(controller) { TerminalGitCommandRunner(controller) },
                    theme = theme,
                    open = gitPanelOpen,
                    onOpenChange = { gitPanelOpen = it },
                    bottomInset = with(density) { (toolbarHeightPx + navBarsBottomPx).toDp() + 12.dp },
                    onToast = { msg -> scope.launch { snackbar.showSnackbar(msg) } },
                    modifier = Modifier.align(Alignment.Center).fillMaxSize(),
                )

                // 内联图片全屏预览浮层（支持点击缩放/保存/关闭）
                previewImageBytes?.let { imgBytes ->
                    val bmp = remember(imgBytes) { dev.termish.util.decodeImage(imgBytes) }
                    var zoomed by remember(imgBytes) { mutableStateOf(false) }
                    Box(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.92f))
                                .clickable { zoomed = !zoomed },
                    ) {
                        if (bmp != null) {
                            androidx.compose.foundation.Image(
                                bitmap = bmp,
                                contentDescription = null,
                                contentScale =
                                    if (zoomed) {
                                        androidx.compose.ui.layout.ContentScale.Crop
                                    } else {
                                        androidx.compose.ui.layout.ContentScale.Fit
                                    },
                                modifier = Modifier.fillMaxSize().padding(16.dp),
                            )
                        }
                        Row(
                            modifier =
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = Color.Black.copy(alpha = 0.6f),
                            ) {
                                IconButton(onClick = { imageSaver("terminal-image.png") }) {
                                    Icon(
                                        Icons.Filled.Upload,
                                        contentDescription = null,
                                        tint = Color.White,
                                    )
                                }
                            }
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = Color.Black.copy(alpha = 0.6f),
                            ) {
                                IconButton(onClick = { previewImageBytes = null }) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = null,
                                        tint = Color.White,
                                    )
                                }
                            }
                        }
                    }
                }

                // 屏幕小窗（画中画）：右上角悬浮远程画面，点击 = 就地全屏
                // （全屏覆盖层在 TerminalScreen 根层，见 TerminalScreen）。
                // ⚠️ 收起动画期间不显示小窗（等 expandAnim 归零）：否则小窗与
                // 全屏动画层同时存在，画面在两者间切换闪一下（用户反馈）
                if (!pipFullscreen && !pipCollapsing) {
                    screenPip?.let { pipState ->
                        ScreenPiP(
                            state = pipState,
                            onClick = { onPipFullscreenChange(true) },
                            onClose = onCloseScreenPip,
                            drag = pipDrag,
                            pipW = pipSizeW,
                            pipH = pipSizeH,
                            canvasSize = canvasSize,
                            modifier =
                                Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 8.dp, end = 8.dp),
                        )
                    }
                }

                // 顶部终端内容搜索栏
                if (searchOpen) {
                    Surface(
                        tonalElevation = 4.dp,
                        shadowElevation = 4.dp,
                        shape = RoundedCornerShape(12.dp),
                        modifier =
                            Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            BasicTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                singleLine = true,
                                cursorBrush =
                                    androidx.compose.ui.graphics
                                        .SolidColor(MaterialTheme.colorScheme.primary),
                                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                                modifier =
                                    Modifier
                                        .weight(1f)
                                        .focusRequester(searchFocusRequester)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                decorationBox = { inner ->
                                    Box(contentAlignment = Alignment.CenterStart) {
                                        if (searchQuery.isEmpty()) {
                                            Text(
                                                s.terminalSearchHint,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        inner()
                                    }
                                },
                            )
                            val countLabel =
                                if (searchMatches.isEmpty()) {
                                    "0/0"
                                } else {
                                    "${activeSearchIndex.coerceIn(0, searchMatches.lastIndex) + 1}/${searchMatches.size}"
                                }
                            Text(
                                countLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                            IconButton(
                                onClick = {
                                    if (searchMatches.isNotEmpty()) {
                                        activeSearchIndex =
                                            if (activeSearchIndex <= 0) searchMatches.lastIndex else activeSearchIndex - 1
                                        searchScrollSeq++
                                    }
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(Icons.Filled.KeyboardArrowUp, contentDescription = null)
                            }
                            IconButton(
                                onClick = {
                                    if (searchMatches.isNotEmpty()) {
                                        activeSearchIndex =
                                            if (activeSearchIndex >= searchMatches.lastIndex) 0 else activeSearchIndex + 1
                                        searchScrollSeq++
                                    }
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null)
                            }
                            IconButton(
                                onClick = {
                                    searchOpen = false
                                    searchQuery = ""
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(Icons.Filled.Close, contentDescription = null)
                            }
                        }
                    }
                }

                // 右下角功能菜单：+ 展开（上传 / 文件管理 / Git，可扩展）。
                // 语音已移至屏幕正中常驻按钮，不进菜单。屏幕全屏或 switch 展开时隐藏。
                if (!pipFullscreen && herdrOverlay == null && voiceState == VoiceUiState.IDLE) {
                    CanvasToolMenu(
                        menuOpen = toolMenuOpen,
                        onMenuOpenChange = { toolMenuOpen = it },
                        items =
                            listOf(
                                CanvasMenuAction(
                                    id = "search",
                                    label = s.terminalSearch,
                                    icon = Icons.Filled.Search,
                                    onClick = {
                                        toolMenuOpen = false
                                        searchOpen = true
                                    },
                                ),
                                CanvasMenuAction(
                                    id = "port_forward",
                                    label = s.terminalPortForward,
                                    icon = Icons.Filled.Link,
                                    onClick = {
                                        toolMenuOpen = false
                                        portForwardDialogOpen = true
                                    },
                                ),
                                CanvasMenuAction(
                                    id = "git",
                                    label = s.git.menuLabel,
                                    icon = Icons.Filled.AccountTree,
                                    badge = MaterialTheme.colorScheme.primary,
                                    onClick = {
                                        toolMenuOpen = false
                                        gitPanelOpen = true
                                    },
                                ),
                                CanvasMenuAction(
                                    id = "upload",
                                    label = s.upload.menuLabel,
                                    icon = Icons.Filled.Upload,
                                    onClick = {
                                        toolMenuOpen = false
                                        // 探测当前目录（复用 Git 探测：tmux / /proc / 提示符），
                                        // 失败则只给 /tmp 选项
                                        scope.launch {
                                            val wd =
                                                runCatching {
                                                    TerminalGitCommandRunner(
                                                        controller,
                                                    ).fetchWorkdir()
                                                }.getOrNull()
                                            uploadTargets =
                                                buildList {
                                                    if (!wd.isNullOrBlank()) add(wd)
                                                    add("/tmp")
                                                }
                                            uploadDirDialog = true
                                        }
                                    },
                                ),
                                CanvasMenuAction(
                                    id = "screen",
                                    label = s.screen.menuLabel,
                                    icon = Icons.Filled.Monitor,
                                    onClick = {
                                        toolMenuOpen = false
                                        onOpenScreen(controller.host)
                                    },
                                ),
                                CanvasMenuAction(
                                    id = "filemanager",
                                    label = s.upload.fileManagerLabel,
                                    icon = Icons.Filled.FolderOpen,
                                    onClick = {
                                        toolMenuOpen = false
                                        // 探测终端当前工作目录（复用 Git 探测链），
                                        // 打开 SFTP 文件管理时直接定位到该目录
                                        scope.launch {
                                            val wd =
                                                runCatching {
                                                    TerminalGitCommandRunner(
                                                        controller,
                                                    ).fetchWorkdir()
                                                }.getOrNull()
                                            onOpenSftpForHost(controller.host, wd)
                                        }
                                    },
                                ),
                            ),
                        theme = theme,
                        modifier =
                            Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 14.dp)
                                .padding(
                                    bottom = with(density) { (toolbarBaseHeightPx + navBarsBottomPx).toDp() + 20.dp },
                                ),
                    )
                }

                // 语音输入：屏幕**水平正中**常驻按钮（垂直在底部工具栏上方，
                // 不遮挡终端中部输出）。待机 = 品牌绿大按钮（点一下开始）；
                // 录音/识别中 = 同位置红按钮 + 浮层（转写/声波/计时），整组可拖动
                // （向上拖到顶、不进入工具栏）。两态同位，点击后原地切换不跳动。
                // 屏幕全屏（pipFullscreen）或 switch 展开时隐藏，避免遮挡列表/远程画面。
                if (!pipFullscreen && herdrOverlay == null && settings.voiceInputEnabled && voiceState == VoiceUiState.IDLE) {
                    var startSize by remember { mutableStateOf(IntSize.Zero) }
                    val density = LocalDensity.current
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = with(density) { (toolbarBaseHeightPx + navBarsBottomPx).toDp() + 20.dp })
                            .offset { IntOffset(voiceDrag.x.roundToInt(), voiceDrag.y.roundToInt()) }
                            .onSizeChanged { startSize = it }
                            // 拖动：位移钳制在画布内（不超出、不进入工具栏）
                            .pointerInput(canvasSize, startSize) {
                                detectDragGestures { change, drag ->
                                    change.consume()
                                    val w = startSize.width
                                    val h = startSize.height
                                    if (canvasSize.width <= 0 || w <= 0) return@detectDragGestures
                                    val margin = with(density) { 8.dp.toPx() }
                                    voiceDrag =
                                        Offset(
                                            (voiceDrag.x + drag.x).coerceIn(
                                                -(canvasSize.width - w) / 2f + margin,
                                                (canvasSize.width - w) / 2f - margin,
                                            ),
                                            (voiceDrag.y + drag.y).coerceIn(
                                                -(canvasSize.height - h - with(density) { 24.dp.toPx() }),
                                                0f,
                                            ),
                                        )
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        VoiceStartButton(
                            onClick = { beginVoice() },
                            // 长按：重置回屏幕水平中央默认位置
                            onLongClick = {
                                voiceDrag = Offset.Zero
                                scope.launch { snackbar.showSnackbar(s.voice.resetDone) }
                            },
                        )
                        // 拖动过之后：右上角出现小重置角标（点击回中央）
                        if (voiceDrag != Offset.Zero) {
                            VoiceResetBadge(
                                onClick = {
                                    voiceDrag = Offset.Zero
                                    scope.launch { snackbar.showSnackbar(s.voice.resetDone) }
                                },
                                modifier =
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .offset(x = 3.dp, y = (-3).dp),
                            )
                        }
                    }
                } else if (!pipFullscreen &&
                    (voiceState == VoiceUiState.LISTENING || voiceState == VoiceUiState.RECOGNIZING)
                ) {
                    var recordGroupSize by remember { mutableStateOf(IntSize.Zero) }
                    val density = LocalDensity.current
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = with(density) { (toolbarBaseHeightPx + navBarsBottomPx).toDp() + 20.dp })
                            .offset { IntOffset(voiceDrag.x.roundToInt(), voiceDrag.y.roundToInt()) }
                            .onSizeChanged { recordGroupSize = it }
                            .pointerInput(canvasSize, recordGroupSize) {
                                detectDragGestures { change, drag ->
                                    change.consume()
                                    val w = recordGroupSize.width
                                    val h = recordGroupSize.height
                                    if (canvasSize.width <= 0 || w <= 0) return@detectDragGestures
                                    val margin = with(density) { 16.dp.toPx() }
                                    voiceDrag =
                                        Offset(
                                            (voiceDrag.x + drag.x).coerceIn(
                                                -(canvasSize.width - w) / 2f + margin,
                                                (canvasSize.width - w) / 2f - margin,
                                            ),
                                            // 初始在底部（水平居中）：允许向上拖到顶，不允许拖进工具栏
                                            (voiceDrag.y + drag.y).coerceIn(
                                                -(canvasSize.height - h - with(density) { 24.dp.toPx() }),
                                                0f,
                                            ),
                                        )
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            VoiceRecordingOverlayHost(
                                visible = true,
                                state = voiceState,
                                level = voiceLevel,
                                partialText = voicePartial,
                                seconds = voiceSeconds,
                                theme = theme,
                            )
                            BigVoiceStopButton(
                                state = voiceState,
                                onClick = { endVoice() },
                            )
                        }
                    }
                }

                // 上传进度浮层：右下角菜单上方（文件名 + 进度条 + 百分比）
                if (uploadState is UploadUiState.Uploading) {
                    val up = uploadState as UploadUiState.Uploading
                    TransferProgressCard(
                        title = up.name,
                        progress = if (up.total > 0) (up.sent.toFloat() / up.total).coerceIn(0f, 1f) else 0f,
                        percent = if (up.total > 0) "${up.sent * 100 / up.total}%" else "",
                        subtitle = s.upload.uploading("${up.doneCount + 1}/${up.totalCount}"),
                        modifier =
                            Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 14.dp)
                                .padding(
                                    bottom =
                                        with(density) {
                                            (toolbarBaseHeightPx + navBarsBottomPx).toDp() + 20.dp +
                                                56.dp
                                        },
                                ),
                    )
                }

                // 底部悬浮键盘工具栏：不透明背景 + 顶部分隔线，与系统键盘/终端内容拉开层次。
                // 外层负责避让导航条/键盘；内层单独测内容高度（padding 会算进
                // 外层总高，直接测外层会把键盘高度重复计入平移量）。
                Column(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(theme.background())
                        .navigationBarsPadding()
                        .imePadding()
                        // 测整体遮盖高度（含 padding；键盘弹起时工具栏随 imePadding
                        // 上移，遮盖高度随之增大，指示器居中区自动收缩到键盘之上）
                        .onSizeChanged { toolbarOverlayPx = it.height.toFloat() },
                ) {
                    Column(Modifier.onSizeChanged { toolbarHeightPx = it.height.toFloat() }) {
                        HorizontalDivider(color = theme.foreground().copy(alpha = 0.2f))
                        Spacer(Modifier.height(6.dp))
                        // 键盘工具栏常驻：手机系统键盘无 CTRL/ESC/方向键，关掉终端不可用
                        KeyToolbar(
                            ctrlActive = ctrlActive,
                            altActive = altActive,
                            onToggleCtrl = { ctrlActive = !ctrlActive },
                            onToggleAlt = { altActive = !altActive },
                            expanded = toolbarExpanded,
                            onExpandedChange = { toolbarExpanded = it },
                            // 回报高度必须含 KeyToolbar 全部自身 padding（含底部 10dp）
                            // ——画布按它让位，缺了哪层 padding 就会「害羞」地盖住终端底行
                            onBaseHeightChanged = { toolbarBaseHeightPx = it.toFloat() },
                            onKey = { key ->
                                if (settings.hapticFeedback) hapticTick()
                                controller.sendSpecialKey(key)
                                // 任何按键发出后消耗粘性修饰键，避免 CTRL 残留污染后续输入
                                // （残留会导致下个字母变成 Ctrl+D/C 等而意外退出会话）
                                ctrlActive = false
                                altActive = false
                            },
                            onToggleKeyboard = {
                                if (settings.hapticFeedback) hapticTick()
                                if (imeVisible) keyboardController?.hide() else showKeyboard()
                            },
                            onSnippets = {
                                if (settings.hapticFeedback) hapticTick()
                                snippetOpen = true
                            },
                            onGit = {
                                if (settings.hapticFeedback) hapticTick()
                                gitPanelOpen = true
                            },
                            onPaste = {
                                val text = clipboard.getText()?.text
                                if (!text.isNullOrEmpty()) {
                                    // bracketed paste：远端开启 2004 时包裹转义序列，
                                    // vim/nvim 等不会把粘贴内容当手打（避免自动缩进错乱）
                                    val payload =
                                        if (controller.buffer.bracketedPaste) {
                                            "\u001b[200~$text\u001b[201~"
                                        } else {
                                            text
                                        }
                                    controller.sendText(payload)
                                    scope.launch { snackbar.showSnackbar(s.terminalPasted) }
                                }
                                ctrlActive = false
                                altActive = false
                            },
                            onChar = { text -> controller.sendBytes(text.encodeToByteArray()) },
                            theme = theme,
                        )
                        // 命令片段插入面板（键盘工具栏「{}」触发）
                        if (snippetOpen) {
                            SnippetInsertSheet(
                                repository = repository,
                                theme = theme,
                                onUse = { content, run ->
                                    controller.sendText(if (run) content + "\n" else content)
                                    snippetOpen = false
                                    scope.launch { snackbar.showSnackbar(s.snippetInserted) }
                                },
                                onDismiss = { snippetOpen = false },
                            )
                        }
                        // 隐藏输入字段：仅作为输入法接入口，不渲染可见 UI。
                        // 打字内容以终端回显为准（远端 echo 才是真实状态，本地显示反而重复干扰）。
                        BasicTextField(
                            value = inputValue,
                            onValueChange = { new ->
                                if (new.composition != null) {
                                    // 输入法组合中（拼音等）：只更新视图，不发送
                                    inputValue = new
                                    return@BasicTextField
                                }
                                val oldText = committedText
                                val newText = new.text
                                if (newText != oldText) {
                                    // 公共前缀 diff：纯尾部增删是精确操作；
                                    // 中间编辑无法映射到远端光标，按删尾重发处理
                                    var p = 0
                                    val maxP = minOf(oldText.length, newText.length)
                                    while (p < maxP && oldText[p] == newText[p]) p++
                                    repeat(oldText.length - p) { controller.sendBytes(byteArrayOf(0x7f)) }
                                    val added = newText.substring(p)
                                    if (added.isNotEmpty()) {
                                        sendTyped(controller, added, ctrlActive, altActive)
                                        ctrlActive = false
                                        altActive = false
                                    }
                                }
                                committedText = newText
                                // Enter 后或缓冲过长时清空输入框
                                if (newText.contains('\n') || newText.length > 64) {
                                    committedText = ""
                                    inputValue = TextFieldValue("")
                                } else {
                                    inputValue = new
                                }
                            },
                            modifier =
                                Modifier
                                    .size(1.dp)
                                    .alpha(0f)
                                    .focusRequester(inputFocusRequester)
                                    // 退格：输入框有内容时不拦截（平台删除 → onValueChange diff 发送，
                                    // 光标/选区由系统维护，不会错乱）；仅输入框为空时（Enter 后/快速命令后）
                                    // 拦截并直接发 0x7f，否则远端行有内容却删不掉。
                                    // 输入法组合态除外：组合文本尚未发给远端，让 IME 自己删。
                                    .onPreviewKeyEvent { ev ->
                                        if (ev.type == KeyEventType.KeyDown &&
                                            ev.key == Key.Backspace &&
                                            inputValue.composition == null &&
                                            committedText.isEmpty()
                                        ) {
                                            controller.sendBytes(byteArrayOf(0x7f))
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                    // 兜底：焦点真正到手后再 show()，解决部分机型 requestFocus
                                    // 后立即 show 被忽略（键盘拉不起来）的问题
                                    .onFocusChanged {
                                        // DECSET 1004：聚焦/失焦事件（vim/tmux 据此刷新界面状态）
                                        if (controller.buffer.focusEvents) {
                                            controller.sendBytes(
                                                if (it.isFocused) {
                                                    "\u001b[I".encodeToByteArray()
                                                } else {
                                                    "\u001b[O".encodeToByteArray()
                                                },
                                            )
                                        }
                                        if (it.isFocused) keyboardController?.show()
                                    },
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = theme.foreground()),
                            cursorBrush = SolidColor(Color.Transparent),
                            keyboardOptions =
                                KeyboardOptions(
                                    // 用 Text 而不是 Ascii：Ascii 会让输入法禁用中文候选
                                    keyboardType = KeyboardType.Text,
                                    capitalization = KeyboardCapitalization.None,
                                    autoCorrectEnabled = false,
                                ),
                            // 多行模式以捕获输入法 Enter（\n → CR）
                            singleLine = false,
                        )
                    }
                }
            }
        }
    }
}

// 独立组合边界，避免调试包中画布与全部输入控件内联到同一超大 DEX 方法。
@Composable
private fun TerminalCanvas(
    modifier: Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(modifier, content = content)
}

/**
 * 终端页多会话 tab 栏：返回 + 可滑动的会话 tab（系统 logo + user@host + X）
 * + 添加按钮（Connect / Connect via SFTP，均有图标）。
 */
@Composable
private fun TerminalTabBar(
    tabs: List<SessionTab>,
    current: SessionTab,
    barBackground: Color,
    barForeground: Color,
    onBack: () -> Unit,
    onSwitch: (SessionTab) -> Unit,
    onAdd: () -> Unit,
    onClose: (SessionTab) -> Unit,
    onSftp: () -> Unit,
    theme: TerminalTheme,
    canSplit: Boolean = false,
    splitEnabled: Boolean = false,
    onToggleSplit: () -> Unit = {},
) {
    val s = LocalAppStrings.current
    var addOpen by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    // 滚动容器与各 tab 的布局位置：点击 tab 时滚动到居中
    val containerX = remember { mutableStateOf(0f) }
    val containerWidth = remember { mutableStateOf(0f) }
    val chipLayout = remember { mutableStateMapOf<String, Pair<Float, Float>>() }

    fun scrollToCenter(sessionId: String) {
        val (x, w) = chipLayout[sessionId] ?: return
        // chip 在内容中的偏移 = 渲染位置 - 容器位置 + 当前滚动量
        val offsetInContent = x - containerX.value + scroll.value
        val target = offsetInContent - (containerWidth.value - w) / 2
        scope.launch {
            scroll.animateScrollTo(target.toInt().coerceIn(0, scroll.maxValue))
        }
    }

    // 当前 tab 变化（从首页进入 / 切换 / 新会话选中）时自动滚到正中：
    // chip 布局与滚动范围都是异步测量（onGloballyPositioned / horizontalScroll），
    // 首帧可能还没量到，轮询等几帧全部就绪后再滚（等不到就放弃，不阻塞）
    LaunchedEffect(current.id) {
        var attempts = 0
        while (attempts < 20 &&
            (chipLayout[current.id] == null || containerWidth.value <= 0f || scroll.maxValue <= 0)
        ) {
            delay(16)
            attempts++
        }
        scrollToCenter(current.id)
    }

    Column(Modifier.fillMaxWidth().background(barBackground)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = Sizes.HeaderCompact)
                .padding(horizontal = Spacing.Xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                    contentDescription = s.navBack,
                    tint = barForeground,
                )
            }
            // 会话 tab：水平滑动。可视宽度由外层 Box 测量（horizontalScroll 的
            // Row 会按内容无限宽测量，onSizeChanged 拿到的是内容总宽而非视口宽，
            // 居中公式会被撑爆）
            Box(
                Modifier
                    .weight(1f)
                    .onSizeChanged { containerWidth.value = it.width.toFloat() },
            ) {
                Row(
                    Modifier
                        .horizontalScroll(scroll)
                        .onGloballyPositioned { containerX.value = it.positionInRoot().x },
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    tabs.forEach { tab ->
                        val host =
                            when (tab) {
                                is SessionTab.Terminal -> tab.controller.host
                                is SessionTab.Sftp -> tab.host
                                is SessionTab.Screen -> tab.host
                            }
                        // 同一主机的终端会话按**当前 tab 列表顺序**编号（1、2、3…）：
                        // 只看当前存活 tab，删除后自动重排（第 2 个删了，原第 3 个变 2）
                        val hostTerminalTabs =
                            tabs.filter {
                                (it as? SessionTab.Terminal)?.controller?.host?.id == host.id
                            }
                        val seq = (tab as? SessionTab.Terminal)?.let { hostTerminalTabs.indexOf(it) + 1 } ?: 0
                        val statusColor =
                            (tab as? SessionTab.Terminal)?.let {
                                statusColor(it.controller.status, it.controller.linkLostSeconds)
                            }
                        // 断开/失败的会话 tab 置灰（状态点保留：灰点=已断开，红点=失败）
                        val inactive =
                            (tab as? SessionTab.Terminal)?.let {
                                val st = it.controller.status
                                st != ConnStatus.CONNECTED && st != ConnStatus.CONNECTING && st != ConnStatus.AUTH
                            } ?: false
                        val typeLabel =
                            when (tab) {
                                is SessionTab.Terminal ->
                                    when (tab.controller.launchMode) {
                                        TerminalLaunchMode.HERDR -> s.hostsActionHerdr
                                        TerminalLaunchMode.HERDR_APP -> s.hostsActionHerdrApp
                                        TerminalLaunchMode.SHELL -> s.hostsActionTerminal
                                    }
                                is SessionTab.Sftp -> s.hostsActionFiles
                                is SessionTab.Screen -> s.hostsActionScreen
                            }
                        SessionTabChip(
                            host = host,
                            seq = seq,
                            showSeq = hostTerminalTabs.size > 1,
                            typeLabel = typeLabel,
                            statusDotColor = statusColor,
                            inactive = inactive,
                            selected = tab.id == current.id,
                            foreground = barForeground,
                            onClick = { onSwitch(tab) },
                            onClose = { onClose(tab) },
                            onPositioned = { x, w -> chipLayout[tab.id] = x to w },
                        )
                    }
                }
            }
            if (canSplit) {
                IconButton(onClick = onToggleSplit) {
                    Icon(
                        Icons.Filled.Monitor,
                        contentDescription = null,
                        tint = if (splitEnabled) MaterialTheme.colorScheme.primary else barForeground.copy(alpha = 0.7f),
                    )
                }
            }
            Box {
                IconButton(onClick = { addOpen = true }) {
                    Icon(
                        Icons.Filled.Add,
                        contentDescription = s.hostsAdd,
                        tint = barForeground,
                    )
                }
                DropdownMenu(expanded = addOpen, onDismissRequest = { addOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(s.hostsConnect) },
                        leadingIcon = { Icon(Icons.Filled.Link, null) },
                        onClick = {
                            addOpen = false
                            onAdd()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(s.hostsConnectSftp) },
                        leadingIcon = { Icon(Icons.Filled.FolderOpen, null) },
                        onClick = {
                            addOpen = false
                            onSftp()
                        },
                    )
                }
            }
        }
    }
}

/**
 * 会话 tab 标题：**优先显示用户自定义名称**；未起名时（保存时 name 回退为
 * hostname）回退 `user@host`——自定义名称是用户心智里的标识，IP/域名是备选。
 * 同一主机存在多个会话时（[showSeq]），标题追加**当前 tab 列表序号** `(n)`
 * （按存活 tab 顺序 1、2、3…编号，删除后自动重排）。
 */
internal fun sessionTabTitle(
    host: Host,
    seq: Int = 0,
    showSeq: Boolean = false,
): String {
    val base =
        if (host.name.isNotBlank() && host.name != host.hostname) {
            host.name
        } else {
            "${host.username}@${host.hostname}"
        }
    return if (showSeq) "$base ($seq)" else base
}

/** 单个会话 tab：系统小头像 + 标题 + 关闭 X；当前 tab 高亮并显示连接状态点。 */
@Composable
private fun SessionTabChip(
    host: Host,
    /** 同主机会话序号：仅 [showSeq] 时显示 `(n)`。 */
    seq: Int = 0,
    showSeq: Boolean = false,
    /** 同主机混合终端/Herdr/SFTP 时直接可见，避免多个同名 tab 无法区分。 */
    typeLabel: String,
    statusDotColor: Color?,
    /** 断开/失败的会话：文字与背景降透明度（状态点仍保留区分）。 */
    inactive: Boolean = false,
    selected: Boolean,
    foreground: Color,
    onClick: () -> Unit,
    onClose: () -> Unit,
    onPositioned: (x: Float, width: Float) -> Unit,
) {
    val sys = host.system.ifBlank { host.hostname }
    Row(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (selected) {
                    foreground.copy(alpha = if (inactive) 0.09f else 0.18f)
                } else {
                    foreground.copy(alpha = if (inactive) 0.03f else 0.07f)
                },
            ).clickable(onClick = onClick)
            .padding(start = 8.dp, top = 5.dp, bottom = 5.dp, end = 2.dp)
            .onGloballyPositioned { coords ->
                onPositioned(coords.positionInRoot().x, coords.size.width.toFloat())
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 系统小头像
        Box(
            Modifier.size(18.dp).clip(RoundedCornerShape(5.dp)).background(systemColor(sys)),
            contentAlignment = Alignment.Center,
        ) {
            SystemAvatarIcon(sys, 11.dp)
        }
        Spacer(Modifier.size(6.dp))
        Text(
            "${sessionTabTitle(host, seq, showSeq)} · $typeLabel",
            style = MaterialTheme.typography.labelSmall,
            color = if (inactive) foreground.copy(alpha = 0.4f) else foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.size(4.dp))
        if (selected && statusDotColor != null) {
            Box(
                Modifier.size(8.dp).clip(CircleShape).background(statusDotColor),
            )
        }
        IconButton(onClick = onClose, modifier = Modifier.size(22.dp)) {
            Icon(
                Icons.Filled.Close,
                contentDescription = null,
                tint = foreground.copy(alpha = 0.7f),
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

private fun sendTyped(
    controller: TerminalController,
    text: String,
    ctrl: Boolean,
    alt: Boolean,
) {
    if (alt) controller.sendBytes(byteArrayOf(0x1b))
    for (ch in text) {
        if (ch == '\n') {
            // 终端 Enter 发送 CR（回车）
            controller.sendBytes(byteArrayOf(0x0d))
        } else if (ctrl && ch in 'a'..'z') {
            controller.sendBytes(byteArrayOf((ch.code and 0x1f).toByte()))
        } else {
            controller.sendBytes(ch.toString().encodeToByteArray())
        }
    }
}

/** herdr 引导安装卡片：画布中央展示，远端未安装时引导安装 + 实时安装日志。
 *  @param bottomInset 底部让出高度（工具栏），卡片在其中居中以保持视觉重心。 */
@Composable
private fun HerdrInstallGuide(
    controller: TerminalController,
    bottomInset: Dp,
) {
    val s = LocalAppStrings.current
    Box(
        Modifier
            .fillMaxSize()
            .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 24.dp + bottomInset),
        contentAlignment = Alignment.Center,
    ) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    Icons.Filled.Terminal,
                    contentDescription = null,
                    modifier = Modifier.size(44.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    s.herdrMissing,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                Text(
                    s.herdrInstallHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                if (controller.herdrInstalling) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(
                            s.herdrInstalling,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // 安装实时日志：显示最后 8 行，挂住时可见无新进展
                    val log = controller.herdrInstallLog
                    if (log.isNotBlank()) {
                        Text(
                            log.lines().takeLast(8).joinToString("\n"),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = monospaceFontFamily(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(10.dp),
                        )
                    }
                } else {
                    Button(onClick = { controller.installHerdr() }) {
                        Text(s.herdrInstall)
                    }
                }
            }
        }
    }
}

/** Mosh 引导安装卡片：远端未装 mosh-server 时引导安装（包管理器），可降级 SSH。
 *  @param bottomInset 底部让出高度（工具栏），卡片在其中居中以保持视觉重心。 */
@Composable
private fun MoshInstallGuide(
    controller: TerminalController,
    bottomInset: Dp,
) {
    val s = LocalAppStrings.current
    Box(
        Modifier
            .fillMaxSize()
            .padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 24.dp + bottomInset),
        contentAlignment = Alignment.Center,
    ) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    Icons.Filled.Link,
                    contentDescription = null,
                    modifier = Modifier.size(44.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    s.moshMissing,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
                Text(
                    s.moshInstallHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                // 具体引导失败原因（非「未安装」场景：locale/依赖/端口占用等）
                controller.moshInstallReason?.let { reason ->
                    Text(
                        reason,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                    )
                }
                if (controller.moshInstalling) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(
                            s.moshInstalling,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // 安装实时日志：显示最后 8 行，挂住时可见无新进展
                    val log = controller.moshInstallLog
                    if (log.isNotBlank()) {
                        Text(
                            log.lines().takeLast(8).joinToString("\n"),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = monospaceFontFamily(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(10.dp),
                        )
                    }
                } else {
                    // sudo 需要密码：输入框（密码仅本次安装使用，经加密 SSH 通道传输）
                    val sudoPwd = remember { mutableStateOf("") }
                    if (controller.moshNeedsSudoPassword) {
                        OutlinedTextField(
                            value = sudoPwd.value,
                            onValueChange = { sudoPwd.value = it },
                            label = { Text(s.moshSudoPasswordLabel) },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            s.moshSudoPasswordHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                    Button(
                        onClick = {
                            controller.installMosh(
                                if (controller.moshNeedsSudoPassword) sudoPwd.value else null,
                            )
                        },
                        enabled = !controller.moshNeedsSudoPassword || sudoPwd.value.isNotBlank(),
                    ) {
                        Text(s.moshInstall)
                    }
                    // 降级选项：用户可选择不安装，继续用 SSH
                    TextButton(onClick = { controller.degradeMoshToSsh() }) {
                        Text(s.moshDegradeToSsh)
                    }
                }
            }
        }
    }
}

/** 顶部浮层错误/状态 banner：直角横幅盖在画布上（不占布局空间、不把画布顶下来）。 */
@Composable
private fun ErrorBanner(
    message: String,
    isError: Boolean,
    onDismiss: (() -> Unit)?,
    onReconnect: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val s = LocalAppStrings.current
    val color = if (isError) StatusColors.Error else StatusColors.Warning
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.35f))
            .padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            message,
            color = color,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f).padding(vertical = 8.dp),
        )
        if (onReconnect != null) {
            TextButton(onClick = onReconnect) {
                Text(s.terminalReconnect, color = color, style = MaterialTheme.typography.labelMedium)
            }
        }
        if (onDismiss != null) {
            IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                Icon(
                    Icons.Filled.Close,
                    contentDescription = s.settingsClose,
                    tint = color,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}
