package dev.termish.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.herdr.HerdrMonitor
import dev.termish.ssh.AuthPrompt
import dev.termish.ssh.HostKeyInfo
import dev.termish.ssh.MoshSession
import dev.termish.ssh.SshCallbacks
import dev.termish.ssh.SshConnection
import dev.termish.ssh.SshSession
import dev.termish.ssh.createSshSession
import dev.termish.term.TerminalBuffer
import dev.termish.term.TerminalEmulator
import dev.termish.term.TerminalSelection
import dev.termish.term.argbToRgb
import dev.termish.ui.theme.TerminalThemes
import dev.termish.util.NetworkChangeKind
import dev.termish.util.SessionKeepAlive
import dev.termish.util.TermLog
import dev.termish.util.TermTrace
import dev.termish.util.ioDispatcher
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import kotlinx.datetime.Clock

enum class ConnStatus { IDLE, CONNECTING, AUTH, CONNECTED, CLOSED, ERROR }

enum class SessionReconnectCause {
    CONNECTION_LOST,
    NETWORK_CHANGED,
    FOREGROUND_RESUME,
}

/** mosh 链路失联提示阈值（秒）：双方心跳约 3s，5s 避免单包丢失抖动。
 *  失联 banner 与状态点共用。 */
internal const val LINK_LOST_THRESHOLD_SECONDS = 5

data class AuthPromptRequest(
    val prompt: AuthPrompt,
) {
    internal val deferred = CompletableDeferred<List<String>?>()
}

data class HostKeyRequest(
    val key: HostKeyInfo,
    /** 服务器指纹与已保存的不一致（服务器重装/换机/端口转发变化等），需用户重新核对。 */
    val changed: Boolean = false,
    val previousFingerprint: String? = null,
) {
    internal val deferred = CompletableDeferred<Boolean>()
}

/** 所有 SSH UI 确认共用同一超时语义，避免终端/SFTP/Agent 各自无限等待。 */
internal const val SSH_PROMPT_TIMEOUT_MS = 120_000L

internal suspend fun awaitAuthPromptAnswer(deferred: CompletableDeferred<List<String>?>): List<String>? = withTimeoutOrNull(SSH_PROMPT_TIMEOUT_MS) { deferred.await() }

internal fun awaitHostKeyPromptAnswer(deferred: CompletableDeferred<Boolean>): Boolean =
    runBlocking {
        withTimeoutOrNull(SSH_PROMPT_TIMEOUT_MS) { deferred.await() } ?: false
    }

/**
 * 终端会话控制器：持有终端状态（buffer / emulator / 连接状态）供 UI 观察，
 * 并把键盘输入路由到当前传输（SSH shell / mosh）。
 *
 * 连接编排（SSH/Mosh 建连、重连、会话启动类型、网络事件）在
 * [SessionConnector]——状态所有权留在这里（Compose 观察点不变），
 * connector 经同包 internal 访问读写。
 */
enum class TerminalLaunchMode {
    SHELL,
    HERDR,
    HERDR_APP,
}

private fun newHerdrAppControlToken(): String = "s_${Random.nextLong().toULong().toString(36)}"

class TerminalController(
    val host: Host,
    internal val password: String?,
    internal val privateKeyPem: String?,
    internal val repository: HostRepository,
    /** 意外断线时自动重连（指数退避，最多 3 次）。 */
    internal val autoReconnect: Boolean = true,
    /** 本次会话启动普通 shell 或 herdr；不属于主机连接配置。 */
    val launchMode: TerminalLaunchMode = TerminalLaunchMode.SHELL,
    /** 连接错误文案提供器（随语言切换取最新 AppStrings）。 */
    private val strings: () -> AppStrings = { appStringsFor("en") },
    /** 条目首次创建时间；断线重连与进程恢复后保持不变。 */
    val createdAt: Long = Clock.System.now().toEpochMilliseconds(),
    /** SSH 会话工厂（测试注入 fake；生产默认走平台引擎）。 */
    internal val sessionFactory: (SshConnection, SshCallbacks) -> SshSession = ::createSshSession,
) {
    internal val launchHerdr: Boolean get() = launchMode == TerminalLaunchMode.HERDR
    internal val launchHerdrApp: Boolean get() = launchMode == TerminalLaunchMode.HERDR_APP

    /** Herdr App 模式当前附着的 pane 地址（null = 首次进入由远端自动附着首条）。 */
    internal var onHerdrSelectionChanged: (() -> Unit)? = null
    var herdrNeedsSelection by mutableStateOf(false)
        private set
    private var selectedAddress by mutableStateOf<String?>(null)
    var herdrAppAddress: String?
        get() = selectedAddress
        internal set(value) {
            if (selectedAddress == value) return
            if (value != null) herdrNeedsSelection = false
            selectedAddress = value
            onHerdrSelectionChanged?.invoke()
        }

    /** Herdr App 状态条当前工作空间名。 */
    var herdrAppSpace by mutableStateOf("")
        internal set

    /** Herdr App 状态条当前标签名。 */
    var herdrAppTab by mutableStateOf("")
        internal set

    /** Herdr App 状态条当前 pane 有效状态（working / blocked / done / live）。 */
    var herdrAppStatus by mutableStateOf("")
        internal set

    /** Herdr App 状态条全局 agent 活跃汇总（如 "1 working"）。 */
    var herdrAppSummary by mutableStateOf(HerdrAgentSummary())
        internal set

    /** 远端当前 pane 在 herdr-core 中的实际尺寸（桌面端接管尺寸时会与手机端不一致）。 */
    var herdrAppRemoteCols by mutableStateOf(0)
        internal set
    var herdrAppRemoteRows by mutableStateOf(0)
        internal set

    /** 当前 pane 的远端尺寸与手机本地画布不一致（如桌面端 Herdr.app 接管了尺寸，需 fit 重新适配手机宽度）。 */
    val herdrAppSizeMismatch: Boolean
        get() =
            launchHerdrApp &&
                status == ConnStatus.CONNECTED &&
                herdrAppRemoteCols > 0 &&
                herdrAppRemoteRows > 0 &&
                (herdrAppRemoteCols != buffer.cols || herdrAppRemoteRows != buffer.rows)

    /** Herdr App 原地切 pane 远端控制文件令牌（仅字母数字下划线，每次建连刷新避免旧僵死进程干扰）。 */
    internal var herdrAppControlToken: String = newHerdrAppControlToken()
        private set

    /** 最近一次向 shell 发送 Herdr App 切换循环命令的单调时刻（防刚建连误触发重复启动）。 */
    internal var herdrAppLaunchedAtMs: Long = 0L

    internal fun rotateHerdrAppControlToken() {
        herdrAppControlToken = newHerdrAppControlToken()
    }

    internal fun herdrAppStartupCommand(): String =
        HerdrCoreManager.switcherCommand(
            controlToken = herdrAppControlToken,
            initialAddress = herdrAppAddress,
        )

    /** 选中指定 pane 时同步更新本 Tab 顶栏信息。 */
    fun updateHerdrAppSelection(item: HerdrTerminalItem) {
        herdrAppSpace = item.spaceName
        herdrAppTab = item.tabName
        herdrAppStatus = item.effectiveStatus
        // 首次进入时画布还未测量，默认 80×24 并非远端尺寸，不能据此触发重附着。
        herdrAppRemoteCols = if (status == ConnStatus.CONNECTED) buffer.cols else 0
        herdrAppRemoteRows = if (status == ConnStatus.CONNECTED) buffer.rows else 0
    }

    /** 清除当前 Herdr App 选中状态（例如最后一个 pane 已关闭/退出，远端暂无活跃终端）。 */
    fun clearHerdrAppSelection() {
        herdrAppAddress = null
        herdrAppSpace = ""
        herdrAppTab = ""
        herdrAppStatus = ""
        herdrAppRemoteCols = 0
        herdrAppRemoteRows = 0
    }

    /** 收到最新 `hc ls --json` 列表时同步顶栏汇总与当前 pane 状态。 */
    fun syncHerdrAppTerminals(terminals: List<HerdrTerminalItem>) {
        herdrAppSummary = summarizeHerdrAgents(terminals)
        val currentAlive = herdrAppAddress?.let { addr -> terminals.firstOrNull { it.address == addr } }
        if (herdrAppAddress != null && currentAlive == null) {
            herdrNeedsSelection = true
            clearHerdrAppSelection()
        }
        val matched = currentAlive ?: terminals.firstOrNull()?.takeUnless { herdrNeedsSelection }
        if (matched != null) {
            herdrAppSpace = matched.spaceName
            herdrAppTab = matched.tabName
            herdrAppStatus = matched.effectiveStatus
            if (matched.cols > 0 && matched.rows > 0) {
                herdrAppRemoteCols = matched.cols
                herdrAppRemoteRows = matched.rows
            }
        } else {
            clearHerdrAppSelection()
        }
    }

    /** 预先记录待附着的目标 pane（未连接/重连中场景下，待连上后由 startupCommand 直接附着）。 */
    fun setPendingHerdrAppAddress(address: String) {
        herdrAppAddress = address
    }

    /** 原地重新附着当前 pane 并夺回手机端窗口尺寸（已连接发 Ctrl+\ 立即重附；已断开则重连会话）。 */
    fun reattachHerdrApp() {
        if (status == ConnStatus.CONNECTED) {
            herdrAppRemoteCols = buffer.cols
            herdrAppRemoteRows = buffer.rows
            sendBytes(byteArrayOf(0x1C))
        } else if (status == ConnStatus.CLOSED || status == ConnStatus.ERROR) {
            reconnect()
        }
    }

    /** 应用远端原地切换结果：仅在确实需要 detach 时发送单个 Ctrl+\ (0x1c)，绝不向活跃 pane 灌 shell 文本。 */
    fun applyHerdrSwitchResult(
        address: String,
        result: HerdrSwitchResult,
    ) {
        herdrAppAddress = address
        when (result) {
            HerdrSwitchResult.SAME,
            HerdrSwitchResult.QUEUED,
            -> Unit
            HerdrSwitchResult.DETACH -> sendBytes(byteArrayOf(0x1C))
            HerdrSwitchResult.RESTART -> {
                if (nowMs() - herdrAppLaunchedAtMs >= HERDR_APP_RESTART_GRACE_MS) {
                    herdrAppLaunchedAtMs = nowMs()
                    sendText(" ${herdrAppStartupCommand()}\n")
                }
            }
        }
    }

    val buffer = TerminalBuffer(80, 24, maxScrollbackLines = 10_000)
    val emulator = TerminalEmulator(buffer)
    val selection = TerminalSelection(buffer)

    var status by mutableStateOf(ConnStatus.IDLE)
        internal set
    var errorMessage by mutableStateOf<String?>(null)
        internal set

    /** 当前重连尝试次数：>0 且状态为 CONNECTING 时表示正在自动重连。 */
    var reconnectCount by mutableStateOf(0)
        internal set

    /** 最近一次自动恢复原因；仅在重连期间展示，连接成功或手动关闭后清空。 */
    var reconnectCause by mutableStateOf<SessionReconnectCause?>(null)
        internal set

    /** mosh 链路失联秒数（0=健康；达到阈值时 UI 显示「失去联系」banner，会话仍保持）。 */
    var linkLostSeconds by mutableStateOf(0)
        internal set
    var title by mutableStateOf(host.name)
        internal set
    var authPrompt by mutableStateOf<AuthPromptRequest?>(null)
        private set
    var hostKeyPrompt by mutableStateOf<HostKeyRequest?>(null)
        private set
    var exitStatus by mutableStateOf<Int?>(null)
        private set

    /** 变更序号：UI 据此判断是否需要重绘。 */
    var frame by mutableStateOf(0L)
        internal set

    /** 光标闪烁相位：纯渲染层动画状态，与协议显隐（buffer.cursorVisible）分离。 */
    var cursorBlinkPhase by mutableStateOf(true)
        private set

    /** OSC 52：远端程序写剪贴板时回调（由 UI 层接入系统剪贴板）。 */
    var onRemoteClipboard: ((String) -> Unit)? = null

    /** 自动探测到远端系统并已保存时回调（Termius 式识别；UI 据此刷新主机列表）。 */
    var onSystemDetected: ((Host) -> Unit)? = null

    /** Herdr 会话启动时远端未安装 herdr（banner 显示安装引导）。 */
    var herdrNeedsInstall by mutableStateOf(false)
        internal set

    /** herdr 安装进行中（banner 显示进度，避免重复触发）。 */
    var herdrInstalling by mutableStateOf(false)
        internal set

    /** herdr 安装脚本的实时输出（引导卡片里展示；挂住时可见无新进展）。 */
    var herdrInstallLog by mutableStateOf("")
        internal set

    /** Mosh 模式：远端未安装 mosh-server（引导卡片：安装或降级 SSH）。 */
    var moshNeedsInstall by mutableStateOf(false)
        internal set

    /** Mosh 安装进行中（引导卡片显示进度，避免重复触发）。 */
    var moshInstalling by mutableStateOf(false)
        internal set

    /** Mosh 安装命令的实时输出（引导卡片里展示；挂住时可见无新进展）。 */
    var moshInstallLog by mutableStateOf("")

    /** mosh 引导失败原因（安装卡片提示；null = 未检测到 mosh-server）。 */
    var moshInstallReason by mutableStateOf<String?>(null)
        internal set

    /** Mosh 安装需要 sudo 密码（卡片显示密码输入框；仅当远端非 root 且 sudo 非免密）。 */
    var moshNeedsSudoPassword by mutableStateOf(false)
        internal set

    /** 探测到的 herdr 可执行路径（Herdr 会话引导 mosh / 注入命令用）。 */
    internal var herdrBin: String? = null

    /** 本会话条目已从 mosh 降级到 SSH（UDP 不通，或用户在安装卡片主动选择）：
     *  后续重连直接走 SSH，不再重试 mosh 引导——UDP 被网络环境阻断不会因重连
     *  自愈，重试只会每次多耗一次引导 + 5s UDP 确认等待；新开会话才重新尝试 mosh。
     *  有意不随 close() 重置：降级决策跨重连生效。 */
    internal var moshDegradedToSsh = false

    /** 本会话创建时的凭据签名：主机编辑后凭据变化即可据此判定旧会话过期。 */
    val credentialKey: String = credentialSignature(host, password, privateKeyPem)

    companion object {
        /** SSH 输出队列容量（chunk 数，单 chunk ≤64KB）：满时 reader 协程挂起施加
         *  TCP 背压，不丢字节也不无限撑爆内存（cat 大文件场景）。 */
        private const val OUTPUT_QUEUE_CAPACITY = 256

        /** 主线程批量消费单帧预算：抽干同帧到达的输出后一次性触发重绘，
         *  避免小包洪泛时每包一次 frame 抖动；到预算即让出主线程。 */
        private const val OUTPUT_BATCH_BUDGET_MS = 8

        /** DEC 2026 同步更新（?2026h…l）最大暂缓刷新时长：合并大屏整帧重绘，
         *  同时兜底远端异常漏发 ?2026l 时不卡死画面。 */
        private const val SYNC_OUTPUT_MAX_HOLD_MS = 48L

        /** Herdr App 循环刚下发后的保护窗口：期内不因 LPID 尚未落盘而重复下发循环命令。 */
        internal const val HERDR_APP_RESTART_GRACE_MS = 1_500L
    }

    // ---- 传输通道（connector 读写；close 时统一释放）----
    internal var session: SshSession? = null
    internal var moshSession: MoshSession? = null

    /** Mosh 成功路径关闭 SSH 引导通道时短路 onClosed（避免误判为意外断线）。 */
    internal var swallowClosed = false

    /** mosh 已接管显示：丢弃 SSH 引导通道的迟到输出。
     *
     * 云主机 PAM MOTD 脚本（landscape/ESM 检测）可能耗时 1-3s，其输出在 mosh
     * UDP 确认之后才到达——此时 SSH 引导 shell 已使命完结，但 reader 协程仍会把
     * 迟到字节经 enqueueOutput 写进与 mosh 会话共用的 UI buffer，盖在 herdr TUI
     * 下方且无后续 mosh 帧覆盖（herdr 空闲不重绘），表现为「herdr 只画顶部一块、
     * 下面残留 Ubuntu 升级文案」。置位后入队与消费两侧同时门控。 */
    @Volatile
    internal var moshDisplayTakeover = false

    internal val scope = CoroutineScope(ioDispatcher() + SupervisorJob())

    /** destroy() 后置位：reader 协程停止向输出队列投递（队列已关闭，投递会抛）。 */
    @Volatile
    private var destroyed = false

    /**
     * SSH 字节输出队列。reader 协程只投递，主线程单点消费喂 emulator——
     * 由此 buffer 的全部读写（渲染 / resize / 选择 / 模拟器写入）都串行在主线程，
     * 消除 reader 写入与 Canvas 绘制之间的竞争（此前 resize 重建行数组中途遇到
     * reader 写入可能越界；mosh 路径本就是主线程拷贝同步，无此问题）。
     */
    private val outputQueue = Channel<ByteArray>(capacity = OUTPUT_QUEUE_CAPACITY)
    internal var lastCols = 80
    internal var lastRows = 24

    /** 会话唯一标识（同主机多会话区分；Compose key() 重组用）。 */
    val sessionId: String = "${host.id}:${Random.nextLong()}"
    internal var reconnectAttempts = 0

    /**
     * 连接代次：每次建连或主动断开都递增。阻塞在 SSH 引擎内的旧建连
     * 返回后必须核对代次，不得覆盖新会话或回写新会话状态。
     */
    @Volatile
    internal var connectionGeneration = 0

    private var keepAliveActive = false

    /** 自动重连的延迟任务：close() 时取消，防止关闭后仍被延迟协程拉起。 */
    internal var reconnectJob: Job? = null

    /** 无损健康检查任务：前台恢复/网络变化共用，避免同一连接并发探测。 */
    internal var healthCheckJob: Job? = null

    /** Mosh 主题注入：非空表示本会话开启（见 SessionConnector.prepareThemeSync）。 */
    internal var moshThemePayload: ByteArray? = null
    internal var moshThemeInjected = false

    /** 单调钟：网络免疫期/防抖用单调毫秒，避免墙钟被用户改时间/NTP 校正干扰。 */
    private val mono = TimeSource.Monotonic.markNow()

    internal fun nowMs(): Long = mono.elapsedNow().inWholeMilliseconds

    /**
     * 最近一次终端输出落地时刻（单调钟；消费循环更新）。
     * herdr 注入等待用：输出静默 = 登录 MOTD 打完，可安全清屏启动 herdr。
     */
    @Volatile
    internal var lastOutputAtMs = 0L

    /** 连接成功后的网络事件免疫截止（单调毫秒）：期内不触发主动重连（防刚连上即断）。 */
    internal var networkImmuneUntilMs = 0L

    /** 最近一次主动重连时刻（单调毫秒）：15 秒防抖，避免网络抖动引发连续重连。 */
    internal var lastNetworkReconnectAtMs = 0L

    private val connector = SessionConnector(this, strings)

    /**
     * herdr agent 监控器（Herdr 会话时启用）：轮询 `herdr api snapshot`，
     * blocked 经两轮确认后发 AGENT_TASK 通知（NotificationCenter 前台过滤）。
     *
     * 生命周期：连接就绪（finishConnected / installHerdr 成功）→ start；
     * 会话关闭（[close]/[destroy]）→ stop。runCommand 每次执行时动态读取
     * [session]：重连换新连接后无需重建 monitor。
     * 当前无 agent 列表 UI（onEvents/onAgents 空回调）：轮询只为后台 blocked
     * 通知；将来做 agent 面板时这两个回调即数据源。
     */
    private val herdrMonitor =
        HerdrMonitor(
            hostName = host.name,
            hostId = host.id,
            runCommand = { cmd -> session?.runCommand(cmd, 10_000) },
            scope = scope,
            onEvents = {},
            onAgents = {},
        )

    /** 连接就绪后启动 agent 监控（幂等；仅 Herdr 会话且 CONNECTED 时生效）。 */
    internal fun startHerdrMonitor() {
        if (!launchHerdr || status != ConnStatus.CONNECTED) return
        herdrMonitor.start()
    }

    /** 会话关闭时停止监控（幂等；close 统一收口）。 */
    internal fun stopHerdrMonitor() {
        herdrMonitor.stop()
    }

    init {
        // 终端默认前景/背景色：SSH 应答 OSC 10/11 与 Mosh 主题注入都依赖它。
        // 必须在创建时按当前主题设置，不能等 TerminalScreen 组合——后台自动重连、
        // 会话恢复等路径不经过界面，否则会拿深色初始值告诉远端"手机是深色主题"，
        // 导致白主题下 pane 渲染成黑色/深色蒙层。
        val terminalTheme =
            TerminalThemes.ALL
                .getOrElse(repository.loadSettings().terminalThemeIndex) { TerminalThemes.ALL[0] }
        buffer.defaultFgRgb = argbToRgb(terminalTheme.foreground)
        buffer.defaultBgRgb = argbToRgb(terminalTheme.background)
        buffer.defaultCursorRgb = argbToRgb(terminalTheme.cursor)

        emulator.onTitleChange = { t -> title = t }
        // OSC 应答（10/11/4 颜色查询、DSR/DA 等）与键盘输入同路由（当前传输）
        emulator.onResponse = { bytes -> sendBytes(bytes) }
        emulator.onClipboardWrite = { text ->
            // OSC 52 远端写剪贴板受设置开关控制（远端可静默覆盖剪贴板，默认开）
            if (repository.loadSettings().osc52Clipboard) onRemoteClipboard?.invoke(text)
        }
        var lastNotifyAtMs = 0L
        emulator.onNotification = { notifyTitle, notifyBody ->
            val now = nowMs()
            if (now - lastNotifyAtMs >= 3_000L) {
                lastNotifyAtMs = now
                dev.termish.notify.NotificationCenter.post(
                    event = dev.termish.notify.NotificationEvent.AGENT_TASK,
                    title = notifyTitle.ifBlank { host.name },
                    body = notifyBody,
                    id = "term-notify:${host.id}".hashCode(),
                )
            }
        }
        var lastBellAtMs = 0L
        emulator.onBell = {
            val now = nowMs()
            if (now - lastBellAtMs >= 10_000L) {
                lastBellAtMs = now
                dev.termish.notify.NotificationCenter.post(
                    event = dev.termish.notify.NotificationEvent.AGENT_TASK,
                    title = host.name,
                    body = title.ifBlank { "Terminal Bell" },
                    id = "term-bell:${host.id}".hashCode(),
                )
            }
        }
        // 输出消费循环：只在主线程动 buffer。批量抽干同帧到达的输出再统一重绘；
        // 持续洪泛时 receiveCatching 不挂起，必须显式 yield 让 Compose 有机会绘制。
        scope.launch(Dispatchers.Main) {
            var pendingSyncFrame = false
            var syncHoldStartMs = 0L
            while (true) {
                val first =
                    if (pendingSyncFrame) {
                        val remaining = (SYNC_OUTPUT_MAX_HOLD_MS - (nowMs() - syncHoldStartMs)).coerceAtLeast(1L)
                        val r = withTimeoutOrNull(remaining) { outputQueue.receiveCatching() }
                        if (r == null) {
                            // 远端长时间未发 ?2026l：超时兜底强制刷新，不永久扣帧
                            pendingSyncFrame = false
                            syncHoldStartMs = 0L
                            frame++
                            yield()
                            continue
                        }
                        val chunk = r.getOrNull()
                        if (chunk == null) {
                            frame++
                            break
                        }
                        chunk
                    } else {
                        outputQueue.receiveCatching().getOrNull() ?: break
                    }
                // mosh 已接管显示：丢弃引导通道迟到字节（含已在队列中的），
                // 防止写在 mosh 状态之上永久残留
                if (moshDisplayTakeover) {
                    pendingSyncFrame = false
                    syncHoldStartMs = 0L
                    frame++
                    yield()
                    continue
                }
                // 单批字节解析异常（模拟器残留索引 bug 等）不能杀死消费循环——
                // 否则终端静默冻屏且无任何诊断。记日志丢弃本批续跑：跳过一段输出
                // 最多花屏，远好于会话永久失去响应
                try {
                    emulator.write(first)
                    lastOutputAtMs = nowMs()
                    val mark = TimeSource.Monotonic.markNow()
                    while (mark.elapsedNow().inWholeMilliseconds < OUTPUT_BATCH_BUDGET_MS) {
                        val next = outputQueue.tryReceive().getOrNull() ?: break
                        emulator.write(next)
                        lastOutputAtMs = nowMs()
                    }
                } catch (t: Throwable) {
                    TermLog.e("term") { "emulator.write 异常，丢弃该批次续跑: ${t.stackTraceToString()}" }
                }
                if (buffer.synchronizedOutput) {
                    val now = nowMs()
                    if (!pendingSyncFrame) {
                        pendingSyncFrame = true
                        syncHoldStartMs = now
                    }
                    if (now - syncHoldStartMs >= SYNC_OUTPUT_MAX_HOLD_MS) {
                        pendingSyncFrame = false
                        syncHoldStartMs = 0L
                        frame++
                        yield()
                    }
                } else {
                    pendingSyncFrame = false
                    syncHoldStartMs = 0L
                    frame++
                    yield()
                }
            }
        }
    }

    fun connect(
        columns: Int,
        rows: Int,
    ) = connector.connect(columns, rows)

    /** 按最近一次窗口尺寸重连（保留屏幕缓冲）；用于退到后台后回前台恢复会话。 */
    fun reconnect() = connector.reconnect()

    /** herdr 引导安装：远端未安装时，在已认证连接上执行官网安装脚本并继续连接。 */
    fun installHerdr() = connector.installHerdr()

    /** Mosh 模式：远端未安装时按系统包管理器安装并继续 mosh 连接。
     *  @param password sudo 密码（远端非 root 且 sudo 需密码时由引导卡片传入；
     *  仅本次安装使用，不经 Compose 状态存储、不进日志）。 */
    fun installMosh(password: String? = null) = connector.installMosh(password)

    /** Mosh 引导卡片上的「降级 SSH」：放弃安装，继续用当前 SSH 连接。 */
    fun degradeMoshToSsh() = connector.degradeMoshToSsh()

    /** 关闭错误 banner（清除 [errorMessage]）。 */
    fun dismissError() {
        errorMessage = null
    }

    /** 是否允许自动重连（由打开会话时的设置决定）。 */
    val autoReconnectEnabled: Boolean get() = autoReconnect

    internal fun callbacks(
        trace: TermTrace.Span? = null,
        generation: Int = connectionGeneration,
    ) = object : SshCallbacks {
        override fun onTraceStep(step: String) {
            trace?.step(step)
        }

        override suspend fun onOutput(data: ByteArray) {
            if (generation == connectionGeneration) enqueueOutput(data)
        }

        override suspend fun onStderr(data: ByteArray) {
            if (generation == connectionGeneration) enqueueOutput(data)
        }

        override fun onExitStatus(status: Int) {
            if (generation == connectionGeneration) exitStatus = status
        }

        override fun onClosed(reason: String?) {
            if (generation != connectionGeneration) {
                TermLog.d("ssh") { "ignore stale close ${host.name} generation=$generation current=$connectionGeneration" }
                return
            }
            if (swallowClosed) return // Mosh 成功路径主动关闭引导通道
            if (status == ConnStatus.CLOSED) return // 用户主动断开
            connector.onUnexpectedClose(reason)
        }

        override suspend fun onPrompt(prompt: AuthPrompt): List<String>? {
            if (generation != connectionGeneration) return null
            val req = AuthPromptRequest(prompt)
            authPrompt = req
            // 超时按取消处理：弹窗随页面销毁/长期无人应答时不让连接协程悬挂
            val r = awaitAuthPromptAnswer(req.deferred)
            if (authPrompt === req && r == null) authPrompt = null
            return if (generation == connectionGeneration) r else null
        }

        override fun verifyHostKey(hostKey: HostKeyInfo): Boolean {
            if (generation != connectionGeneration) return false
            // 优先读仓库里最新保存的指纹：连接成功后 touchConnected 只写了仓库，
            // 内存中的 Host（AppRoot hosts 状态/本控制器）不会刷新，直接读 host 的
            // 话同一进程内首次连接后每次重连都会看到 null 而重复弹信任窗。
            val known =
                repository.getHost(host.id)?.knownHostFingerprint
                    ?: host.knownHostFingerprint
            if (known != null) {
                if (known == hostKey.fingerprintSha256) {
                    TermLog.d("ssh") { "hostkey ok ${host.name} ${hostKey.algorithm}" }
                    return true
                }
                // 指纹已变更：不再硬失败（否则改地址/服务器换钥后永远连不上、且无重置入口），
                // 改为弹窗让用户核对新旧指纹后决定。
                TermLog.w("ssh") { "hostkey CHANGED ${host.name}: $known -> ${hostKey.fingerprintSha256}" }
                val req = HostKeyRequest(hostKey, changed = true, previousFingerprint = known)
                hostKeyPrompt = req
                val ok = awaitHostKeyAnswer(req)
                if (generation != connectionGeneration) return false
                // 接受即采纳新指纹：即使后续认证失败也不重复弹窗（TOFU 信任的是主机密钥）
                if (ok) repository.recordHostKey(host.id, hostKey.fingerprintSha256)
                return ok
            }
            // 首次连接：用户关闭了「首次连接确认」则直接信任（设置里仍可看到指纹）
            if (!repository.loadSettings().verifyHostKeyOnFirstUse) {
                TermLog.d("ssh") { "hostkey trust-on-first-use skipped (setting off) ${host.name}" }
                return true
            }
            // TOFU：首次连接由用户确认
            TermLog.d("ssh") { "hostkey TOFU prompt ${host.name} ${hostKey.fingerprintSha256}" }
            val req = HostKeyRequest(hostKey)
            hostKeyPrompt = req
            val ok = awaitHostKeyAnswer(req)
            if (generation != connectionGeneration) return false
            // 点信任即记录指纹，与认证成败解耦：否则认证失败（如密码错）时
            // 每次连接都重复弹授信窗
            if (ok) repository.recordHostKey(host.id, hostKey.fingerprintSha256)
            return ok
        }
    }

    /** 等待主机密钥确认并兜底清弹窗状态（正常应答已被 respondToHostKey 清过，超时按拒绝）。 */
    private fun awaitHostKeyAnswer(req: HostKeyRequest): Boolean {
        val r = awaitHostKeyPromptAnswer(req.deferred)
        if (hostKeyPrompt === req) hostKeyPrompt = null
        return r
    }

    /** reader 协程投递输出：队列满则挂起施加背压（TCP 窗口收敛），不丢字节。
     * mosh 接管后丢弃（引导通道使命完结，迟到字节只会污染 mosh 会话画面）。 */
    internal suspend fun enqueueOutput(data: ByteArray) {
        if (destroyed || moshDisplayTakeover) return
        try {
            outputQueue.send(data)
        } catch (_: ClosedSendChannelException) {
            // destroy() 关闭队列后 send 抛 ClosedSendChannelException：会话已死，丢弃
        }
    }

    fun respondToPrompt(answers: List<String>?) {
        authPrompt?.let { req ->
            authPrompt = null
            req.deferred.complete(answers)
        }
    }

    fun respondToHostKey(accept: Boolean) {
        hostKeyPrompt?.let { req ->
            hostKeyPrompt = null
            req.deferred.complete(accept)
        }
    }

    fun sendText(text: String) {
        moshSession?.sendData(text.encodeToByteArray()) ?: session?.sendData(text.encodeToByteArray())
    }

    fun sendBytes(bytes: ByteArray) {
        moshSession?.sendData(bytes) ?: session?.sendData(bytes)
    }

    /** Read DECCKM at dispatch time; it can change without recomposing the toolbar. */
    fun sendSpecialKey(key: SpecialKey) {
        sendBytes(specialKeyBytes(key, buffer.applicationCursorKeys))
    }

    fun resize(
        columns: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
    ) {
        if (columns <= 0 || rows <= 0) return
        lastCols = columns
        lastRows = rows
        if (columns != buffer.cols || rows != buffer.rows) {
            buffer.resize(columns, rows)
            frame++
        }
        moshSession?.resize(columns, rows) ?: session?.resize(columns, rows, widthPx, heightPx)
    }

    /** 光标闪烁：切换渲染相位并触发重绘；稳态样式（2/4/6）不闪。 */
    fun blinkCursor() {
        // DECSCUSR 稳态样式不闪烁，且不改变相位（绘制时稳态样式不读相位）
        if (buffer.cursorStyle == 2 || buffer.cursorStyle == 4 || buffer.cursorStyle == 6) return
        cursorBlinkPhase = !cursorBlinkPhase
        frame++
    }

    internal fun startKeepAlive() {
        // Android 按 sessionId 幂等登记；服务被系统停掉后 isActive() 为 false，
        // 即使控制器仍记得 keepAliveActive，也要重新登记并拉起服务。
        if (!keepAliveActive || !SessionKeepAlive.isActive()) {
            keepAliveActive = true
            SessionKeepAlive.onSessionStart(sessionId)
        }
    }

    /** 保活服务重建后按 sessionId 重新登记；Android 幂等，其他平台为空操作。 */
    internal fun restoreKeepAliveRegistration() {
        if (keepAliveActive && isConnected()) SessionKeepAlive.onSessionStart(sessionId)
    }

    internal fun stopKeepAlive() {
        if (keepAliveActive) {
            keepAliveActive = false
            SessionKeepAlive.onSessionEnd(sessionId)
        }
    }

    /** 前台恢复或默认网络变化时静默探测；健康连接不会改变 UI 状态。 */
    internal fun verifySshConnection(cause: SessionReconnectCause) = connector.verifySshConnection(cause)

    /** 平台明确无法保留 socket（iOS 挂起）时主动重建，并显示真实恢复语义。 */
    internal fun forceReconnect(cause: SessionReconnectCause) = connector.forceReconnect(cause)

    /** 活跃的本地端口转发列表（关闭会话时自动清理）。 */
    val portForwards = androidx.compose.runtime.mutableStateListOf<ActivePortForward>()

    /** 启动一条 SSH Local Port Forwarding（127.0.0.1:localPort -> remoteHost:remotePort）。 */
    fun startPortForward(
        remotePort: Int,
        remoteHost: String = "127.0.0.1",
        localPort: Int = 0,
    ): ActivePortForward? {
        val s = session ?: return null
        portForwards
            .firstOrNull { it.remoteHost == remoteHost && it.remotePort == remotePort }
            ?.let { return it }
        val handle =
            runCatching {
                dev.termish.ssh.startLocalPortForward(localPort) {
                    s.openDirectTcpip(remoteHost, remotePort)
                }
            }.getOrNull() ?: return null
        val entry = ActivePortForward(handle.localPort, remoteHost, remotePort, handle)
        portForwards.add(entry)
        return entry
    }

    fun stopPortForward(localPort: Int) {
        val idx = portForwards.indexOfFirst { it.localPort == localPort }
        if (idx >= 0) {
            val removed = portForwards.removeAt(idx)
            runCatching { removed.handle.close() }
        }
    }

    fun closeAllPortForwards() {
        val all = portForwards.toList()
        portForwards.clear()
        all.forEach { runCatching { it.handle.close() } }
    }

    fun close() {
        closeAllPortForwards()
        // 先使所有在途建连失效；它们即使在底层阻塞调用返回，
        // 也只会释放自己的资源，不会复活会话。
        connectionGeneration++
        status = ConnStatus.CLOSED
        linkLostSeconds = 0
        // herdr agent 监控随会话停止（重连成功后再由 finishConnected 启动）
        stopHerdrMonitor()
        // 取消挂起的自动重连，防止 close 后延迟任务又拉起连接
        reconnectJob?.cancel()
        reconnectJob = null
        healthCheckJob?.cancel()
        healthCheckJob = null
        reconnectCause = null
        // 完成挂起的认证/主机密钥弹窗，释放阻塞在 await 上的 SSH 线程
        authPrompt?.let {
            authPrompt = null
            it.deferred.complete(null)
        }
        hostKeyPrompt?.let {
            hostKeyPrompt = null
            it.deferred.complete(false)
        }
        stopKeepAlive()
        val closingMosh = moshSession
        moshSession = null
        try {
            closingMosh?.close()
        } catch (e: Exception) {
            TermLog.w("mosh") { "close failed ${host.name}: ${e.message}" }
        }
        // 引导安装状态不跨会话残留（重连后重新探测决定）；
        // moshDegradedToSsh / herdrBin 有意保留：降级决策跨重连生效
        moshNeedsInstall = false
        moshInstalling = false
        moshInstallLog = ""
        moshNeedsSudoPassword = false
        val closingSession = session
        session = null
        try {
            closingSession?.close()
        } catch (e: Exception) {
            TermLog.w("ssh") { "close failed ${host.name}: ${e.message}" }
        }
    }

    /**
     * 销毁控制器（从会话列表移除时调用）：关闭连接、关闭输出队列并取消协程
     * 作用域，回收延迟任务（稳定期重置/主题注入/重连退避）占用的资源。
     * 与 [close] 的区别：close 保留重入能力（scope 存活，可 reconnect()），
     * destroy 后控制器不可再用。
     */
    fun destroy() {
        close()
        destroyed = true
        outputQueue.close()
        scope.cancel()
    }

    fun isConnected(): Boolean = status == ConnStatus.CONNECTED || status == ConnStatus.AUTH

    /**
     * 网络切换（Wi-Fi ↔ 流量等）时由平台层调用：语义见 [SessionConnector.onNetworkChanged]。
     */
    fun onNetworkChanged(kind: NetworkChangeKind) = connector.onNetworkChanged(kind)
}

/** 活跃的 SSH 本地端口转发条目。 */
data class ActivePortForward(
    val localPort: Int,
    val remoteHost: String,
    val remotePort: Int,
    internal val handle: dev.termish.ssh.LocalPortForwardHandle,
)
