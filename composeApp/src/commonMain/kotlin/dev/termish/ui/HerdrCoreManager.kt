package dev.termish.ui

import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.data.SECRET_SERVICE
import dev.termish.data.SecretStore
import dev.termish.data.secretAccountFor
import dev.termish.ssh.AuthPrompt
import dev.termish.ssh.HostKeyInfo
import dev.termish.ssh.SshCallbacks
import dev.termish.ssh.SshConnection
import dev.termish.ssh.SshSession
import dev.termish.ssh.createSshSession
import dev.termish.util.TermLog
import dev.termish.util.ioDispatcher
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** herdr-core (`hc ls --json`) 单条终端信息。 */
data class HerdrTerminalItem(
    val address: String,
    val agent: String,
    val cwd: String,
    val state: String,
    val where: String,
) {
    val spaceName: String
        get() = where.substringBefore(" / ").trim().ifEmpty { cwd.substringAfterLast('/').ifEmpty { "~" } }

    val tabName: String
        get() = where.substringAfter(" / ", missingDelimiterValue = address).trim().ifEmpty { address }

    val isCodingAgent: Boolean
        get() =
            agent.lowercase().let { a ->
                a.isNotEmpty() && a !in setOf("zsh", "bash", "sh", "fish", "nu", "tcsh", "dash")
            }
}

/** 原地切换 Herdr App pane 的远端状态结果。 */
enum class HerdrSwitchResult {
    /** 当前已附着目标 pane，无需 detach/重连。 */
    SAME,

    /** 已写入新目标且当前处于 attach 中，需向 PTY 发送 Ctrl+\ (0x1c) 触发原地切换。 */
    DETACH,

    /** 已写入新目标且远端循环当前未附着（已唤醒 sleep），无需发送 Ctrl+\。 */
    QUEUED,

    /** 远端切换循环未运行（例如被用户退出到 shell），需重新启动循环。 */
    RESTART,
}

object HerdrCoreManager {
    private const val PATH_PREFIX =
        "export PATH=\"\$HOME/.local/bin:\$HOME/.cargo/bin:/opt/homebrew/bin:/usr/local/bin:\$PATH\""

    private val json = Json { ignoreUnknownKeys = true }
    private val cache = mutableMapOf<String, List<HerdrTerminalItem>>()
    private val sessions = mutableMapOf<String, SshSession>()
    private val sessionsLock = Mutex()
    private val sessionMutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + ioDispatcher())

    @Volatile
    private var networkGeneration: Long = 0L

    internal var sessionFactory: (SshConnection, SshCallbacks) -> SshSession = ::createSshSession

    /**
     * 网络切换或恢复前台时主动清理全部常驻连接：
     * 不等待 [sessionMutex]，直接摘除并关闭旧会话（底层 socket 立刻中止），
     * 防止半开死连接占着锁拖死 Herdr 终端列表。
     */
    fun invalidateAll() {
        networkGeneration++
        cleanupScope.launch { invalidateAllNow() }
    }

    internal suspend fun invalidateAllNow() {
        val stale =
            sessionsLock.withLock {
                val copy = sessions.values.toList()
                sessions.clear()
                copy
            }
        if (stale.isNotEmpty()) {
            TermLog.i("herdr") { "invalidate ${stale.size} cached ssh session(s)" }
        }
        stale.forEach { s -> runCatching { s.close() } }
    }

    /** 读取上次成功拉取的终端列表缓存，用于 switch 面板秒开无转圈。 */
    fun cachedTerminals(hostId: String): List<HerdrTerminalItem> = cache[hostId].orEmpty()

    @Serializable
    private data class HcLsResponse(
        val terminals: List<HcTerminalDto> = emptyList(),
    )

    @Serializable
    private data class HcTerminalDto(
        val address: String = "",
        val agent: String = "",
        val cwd: String = "",
        val state: String = "",
        val where: String = "",
    )

    /** 解析 `hc ls --json` 输出（纯 Kotlin，可单测）。允许前后有杂输出。 */
    fun parseHcListJson(raw: String): List<HerdrTerminalItem> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val start = trimmed.indexOf('{')
        if (start < 0) return emptyList()
        val end = trimmed.lastIndexOf('}')
        if (end < start) return emptyList()
        val resp = json.decodeFromString<HcLsResponse>(trimmed.substring(start, end + 1))
        return resp.terminals
            .filter { it.address.isNotBlank() }
            .map {
                HerdrTerminalItem(
                    address = it.address,
                    agent = it.agent,
                    cwd = it.cwd,
                    state = it.state,
                    where = it.where,
                )
            }
    }

    internal fun sanitizeAddress(address: String): String = address.replace(Regex("[^A-Za-z0-9._:-]"), "")

    internal fun sanitizeControlToken(token: String): String = token.replace(Regex("[^A-Za-z0-9_-]"), "").ifEmpty { "default" }

    /** 生成在 Termish 终端内 attach 到指定 herdr-core 终端的启动命令。 */
    fun attachCommand(
        address: String,
        observe: Boolean = false,
    ): String {
        val safe = sanitizeAddress(address)
        val flag = if (observe) " --observe" else ""
        // attach 退出（被另一客户端接管 / 链路抖动 / 终端被关）时自动重连，
        // 不把 shell exec 掉；退出原因打印出来便于排查。
        // 带 --history 1000：主屏终端（zsh/bash 等）一进来就有本地 scrollback 可划，
        // 备用屏 TUI（pi 等）在切入备用屏后走自身鼠标滚轮，互不冲突。
        return "$PATH_PREFIX; while :; do hc attach$flag --history 1000 '$safe'; " +
            "echo \"[attach exited: \$?] reattaching in 1s...\"; sleep 1; done"
    }

    /**
     * 生成单 Tab 原地切换 Herdr App pane 的常驻控制循环命令。
     *
     * 整个脚本包在单引号 `sh -c '...'` 中且内部零单引号（兼容 bash/zsh/sh/dash/fish/nu）；
     * `trap ":" QUIT` 保证父 sh 自身不被 SIGQUIT 杀掉，同时前台 `hc attach` 仍可正常响应
     * `0x1c`（Ctrl+\）或 SIGQUIT 退出，并在退出后立即按最新 TARGET 附着到目标 pane。
     */
    fun switcherCommand(
        controlToken: String,
        initialAddress: String? = null,
    ): String {
        val safeToken = sanitizeControlToken(controlToken)
        val safeInit = initialAddress?.let(::sanitizeAddress).orEmpty()
        val initLine =
            if (safeInit.isNotEmpty()) {
                "printf \"%s\" \"$safeInit\" > \"\$TARGET\"; "
            } else {
                ""
            }
        val script =
            "export PATH=\"\$HOME/.local/bin:\$HOME/.cargo/bin:/opt/homebrew/bin:/usr/local/bin:\$PATH\"; " +
                "DIR=\"\$HOME/.cache/termish\"; mkdir -p \"\$DIR\"; " +
                "TARGET=\"\$DIR/target-$safeToken\"; " +
                "ACTIVE=\"\$DIR/active-$safeToken\"; " +
                "SPID=\"\$DIR/sleep-$safeToken\"; " +
                "LPID=\"\$DIR/loop-$safeToken\"; " +
                "echo \$\$ > \"\$LPID\"; " +
                "rm -f \"\$ACTIVE\" \"\$SPID\"; " +
                "trap \":\" QUIT; " +
                "trap \"rm -f \\\"\$TARGET\\\" \\\"\$ACTIVE\\\" \\\"\$SPID\\\" \\\"\$LPID\\\"\" EXIT HUP INT TERM; " +
                initLine +
                "while :; do " +
                "ADDR=\$(cat \"\$TARGET\" 2>/dev/null); " +
                "if [ -z \"\$ADDR\" ]; then " +
                "ADDR=\$(hc ls --json 2>/dev/null | grep -o \"\\\"address\\\":\\\"[^\\\"]*\\\"\" | head -n1 | cut -d\"\\\"\" -f4); " +
                "[ -n \"\$ADDR\" ] && printf \"%s\" \"\$ADDR\" > \"\$TARGET\"; " +
                "fi; " +
                "if [ -z \"\$ADDR\" ]; then " +
                "rm -f \"\$ACTIVE\"; " +
                "printf \"\\033[?1049l\\033[!p\\033[3J\\033[2J\\033[H\"; " +
                "echo \"[Herdr App] waiting for terminal (tap switch)...\"; " +
                "sleep 2 & echo \$! > \"\$SPID\"; wait \$! 2>/dev/null; rm -f \"\$SPID\"; " +
                "continue; " +
                "fi; " +
                "printf \"%s\" \"\$ADDR\" > \"\$ACTIVE\"; " +
                "printf \"\\033[?1049l\\033[!p\\033[3J\\033[2J\\033[H\"; " +
                "hc attach --history 1000 \"\$ADDR\"; " +
                "RC=\$?; " +
                "rm -f \"\$ACTIVE\"; " +
                "NEXT=\$(cat \"\$TARGET\" 2>/dev/null); " +
                "if [ -n \"\$NEXT\" ] && [ \"\$NEXT\" != \"\$ADDR\" ]; then continue; fi; " +
                "echo \"[attach exited: \$RC] reattaching in 1s...\"; " +
                "sleep 1 & echo \$! > \"\$SPID\"; wait \$! 2>/dev/null; rm -f \"\$SPID\"; " +
                "done"
        return "sh -c '$script'"
    }

    /** 构造原地切换目标 pane 的带外 exec 命令（写入目标并判断当前是否需要 detach）。 */
    internal fun switchPaneCommand(
        controlToken: String,
        address: String,
    ): String {
        val safeToken = sanitizeControlToken(controlToken)
        val safeAddr = sanitizeAddress(address)
        return "DIR=\"\$HOME/.cache/termish\"; mkdir -p \"\$DIR\"; " +
            "TARGET=\"\$DIR/target-$safeToken\"; " +
            "ACTIVE=\"\$DIR/active-$safeToken\"; " +
            "SPID=\"\$DIR/sleep-$safeToken\"; " +
            "LPID=\"\$DIR/loop-$safeToken\"; " +
            "CUR=\$(cat \"\$ACTIVE\" 2>/dev/null || true); " +
            "LOOP_PID=\$(cat \"\$LPID\" 2>/dev/null || true); " +
            "printf '%s' '$safeAddr' > \"\$TARGET\"; " +
            "if [ -n \"\$LOOP_PID\" ] && kill -0 \"\$LOOP_PID\" 2>/dev/null; then " +
            "if [ \"\$CUR\" = '$safeAddr' ]; then echo 'HERDR_SWITCH:SAME'; " +
            "else " +
            "if [ -f \"\$SPID\" ]; then kill \$(cat \"\$SPID\" 2>/dev/null) 2>/dev/null || true; fi; " +
            "if [ -n \"\$CUR\" ]; then echo 'HERDR_SWITCH:DETACH'; else echo 'HERDR_SWITCH:QUEUED'; fi; " +
            "fi; " +
            "else echo 'HERDR_SWITCH:RESTART'; fi"
    }

    /** 解析 [switchPaneCommand] 的标准输出（容忍远端 profile 杂输出）。 */
    internal fun parseSwitchResult(raw: String): HerdrSwitchResult {
        val marker =
            raw
                .lineSequence()
                .map { it.trim() }
                .lastOrNull { it.startsWith("HERDR_SWITCH:") }
                ?.removePrefix("HERDR_SWITCH:")
        return when (marker) {
            "SAME" -> HerdrSwitchResult.SAME
            "DETACH" -> HerdrSwitchResult.DETACH
            "QUEUED" -> HerdrSwitchResult.QUEUED
            else -> HerdrSwitchResult.RESTART
        }
    }

    /** 在不新建 SSH/Tab 的前提下，原地切换指定 Herdr App 会话附着的目标 pane。 */
    suspend fun switchTerminal(
        host: Host,
        repository: HostRepository,
        controlToken: String,
        address: String,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<HerdrSwitchResult> {
        val cmd = switchPaneCommand(controlToken, address)
        return runRemote(
            host = host,
            repository = repository,
            command = cmd,
            timeoutMs = 10_000,
            activeSession = activeSession,
            onAuthPrompt = onAuthPrompt,
        ).map { out -> parseSwitchResult(out) }
    }

    suspend fun listTerminals(
        host: Host,
        repository: HostRepository,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<List<HerdrTerminalItem>> {
        val cmd = "$PATH_PREFIX; command -v hc >/dev/null 2>&1 || { echo 'HC_MISSING'; exit 1; }; hc ls --json"
        return runRemote(host, repository, cmd, timeoutMs = 15_000, activeSession = activeSession, onAuthPrompt = onAuthPrompt).mapCatching { out ->
            if (out.contains("HC_MISSING")) error("远端未安装 herdr-core (hc)")
            parseHcListJson(out).also { cache[host.id] = it }
        }
    }

    @Serializable
    private data class HcReadResponse(
        val text: String = "",
    )

    /**
     * 读取终端当前屏 + 历史文本（`hc read --json --lines N`）。
     * attach 会进备用屏（没有本地 scrollback），所以回看历史走这条只读通道。
     */
    suspend fun readTerminal(
        host: Host,
        repository: HostRepository,
        address: String,
        lines: Int = 800,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<String> {
        val safe = address.replace(Regex("[^A-Za-z0-9._:-]"), "")
        val cmd = "$PATH_PREFIX; hc read --json --lines $lines '$safe'"
        return runRemote(host, repository, cmd, timeoutMs = 15_000, activeSession = activeSession, onAuthPrompt = onAuthPrompt).mapCatching { out ->
            val start = out.indexOf('{')
            val end = out.lastIndexOf('}')
            if (start < 0 || end < start) return@mapCatching ""
            json.decodeFromString<HcReadResponse>(out.substring(start, end + 1)).text
        }
    }

    suspend fun spawnTerminal(
        host: Host,
        repository: HostRepository,
        cwd: String,
        command: String,
        spaceName: String = "",
        tabName: String = "1",
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<List<HerdrTerminalItem>> {
        val trimmedCwd = cwd.trim()
        val safeCwd = trimmedCwd.replace("'", "'\\''")
        val safeCmd = command.trim().ifEmpty { "zsh" }.replace("'", "'\\''")
        val resolvedSpace =
            spaceName
                .trim()
                .ifEmpty { trimmedCwd.trimEnd('/').substringAfterLast('/').ifEmpty { "~" } }
                .replace("'", "'\\''")
        val resolvedTab = tabName.trim().ifEmpty { "1" }.replace("'", "'\\''")
        val cwdFlag =
            when {
                trimmedCwd.isEmpty() || trimmedCwd == "~" -> ""
                trimmedCwd.startsWith("~/") -> " --cwd \"\$HOME/${safeCwd.removePrefix("~/")}\""
                else -> " --cwd '$safeCwd'"
            }
        val labelFlag = " --label 'where=$resolvedSpace / $resolvedTab'"
        val runPart = "hc run --bg --keep$cwdFlag$labelFlag '$safeCmd'"
        val full = "$PATH_PREFIX; $runPart >/dev/null && hc ls --json"
        return runRemote(host, repository, full, timeoutMs = 15_000, activeSession = activeSession, onAuthPrompt = onAuthPrompt).mapCatching { out ->
            parseHcListJson(out).also { cache[host.id] = it }
        }
    }

    suspend fun killTerminal(
        host: Host,
        repository: HostRepository,
        address: String,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<List<HerdrTerminalItem>> {
        val safe = address.replace(Regex("[^A-Za-z0-9._:-]"), "")
        val full = "$PATH_PREFIX; hc kill '$safe' >/dev/null 2>&1; hc ls --json"
        return runRemote(host, repository, full, timeoutMs = 15_000, activeSession = activeSession, onAuthPrompt = onAuthPrompt).mapCatching { out ->
            parseHcListJson(out).also { cache[host.id] = it }
        }
    }

    suspend fun installHerdrCore(
        host: Host,
        repository: HostRepository,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<String> {
        val cmd =
            "$PATH_PREFIX; curl -fsSL https://releases.herdr.dev/app/install.sh | sh && " +
                "(command -v hc >/dev/null 2>&1 && echo OK || echo INSTALLED)"
        return runRemote(host, repository, cmd, timeoutMs = 120_000, activeSession = activeSession, onAuthPrompt = onAuthPrompt)
    }

    private suspend fun openAuthOnlySession(
        host: Host,
        repository: HostRepository,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): SshSession {
        val settings = repository.loadSettings()
        val password = SecretStore.get(SECRET_SERVICE, secretAccountFor(host.id, "password"))
        val privateKey = SecretStore.get(SECRET_SERVICE, secretAccountFor(host.id, "privateKey"))
        val conn =
            SshConnection(
                host = host.hostname,
                port = host.port,
                username = host.username,
                password = password,
                privateKeyPem = privateKey,
                keepAliveSeconds = settings.keepaliveSeconds,
                terminalType = settings.terminalType,
                connectTimeoutMillis = 10_000,
            )
        var createdSession: SshSession? = null
        val callbacks =
            object : SshCallbacks {
                override suspend fun onOutput(data: ByteArray) {}

                override suspend fun onStderr(data: ByteArray) {}

                override fun onExitStatus(status: Int) {}

                override fun onClosed(reason: String?) {
                    val closed = createdSession ?: return
                    cleanupScope.launch {
                        sessionsLock.withLock {
                            if (sessions[host.id] === closed) sessions.remove(host.id)
                        }
                    }
                }

                override suspend fun onPrompt(prompt: AuthPrompt): List<String>? = onAuthPrompt?.invoke(prompt)

                override fun verifyHostKey(hostKey: HostKeyInfo): Boolean {
                    val known =
                        repository.getHost(host.id)?.knownHostFingerprint
                            ?: host.knownHostFingerprint
                    return known == null || known == hostKey.fingerprintSha256
                }
            }
        val session: SshSession = sessionFactory(conn, callbacks)
        createdSession = session
        session.connectAuthOnly() ?: run {
            runCatching { session.close() }
            error("SSH auth-only session unavailable")
        }
        return session
    }

    /**
     * 执行远端 `hc` 控制面命令：
     * 1. 若已有同主机已认证的活跃终端会话 [activeSession]，直接复用其 exec 通道
     *    （零二次握手、无需为加密私钥/2FA 二次输入口令）；
     * 2. 否则复用按 host.id 缓存的独立 auth-only 连接，断线自动重连一次并透传 [onAuthPrompt]。
     */
    private suspend fun runRemote(
        host: Host,
        repository: HostRepository,
        command: String,
        timeoutMs: Long,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<String> =
        withContext(ioDispatcher()) {
            sessionMutex.withLock {
                runCatching {
                    if (activeSession != null && activeSession.isActive()) {
                        val reused = runCatching { activeSession.runCommand(command, timeoutMs = timeoutMs) }.getOrNull()
                        if (reused != null) return@runCatching reused
                    }
                    val existing = sessionsLock.withLock { sessions[host.id] }
                    if (existing != null) {
                        val out = runCatching { existing.runCommand(command, timeoutMs = timeoutMs) }.getOrNull()
                        if (out != null) return@runCatching out
                        runCatching { existing.close() }
                        sessionsLock.withLock {
                            if (sessions[host.id] === existing) sessions.remove(host.id)
                        }
                    }
                    val gen = networkGeneration
                    val fresh = openAuthOnlySession(host, repository, onAuthPrompt)
                    val cached =
                        sessionsLock.withLock {
                            if (networkGeneration == gen) {
                                sessions[host.id] = fresh
                                true
                            } else {
                                false
                            }
                        }
                    val out = fresh.runCommand(command, timeoutMs = timeoutMs)
                    if (!cached) {
                        runCatching { fresh.close() }
                    }
                    out ?: run {
                        runCatching { fresh.close() }
                        sessionsLock.withLock {
                            if (sessions[host.id] === fresh) sessions.remove(host.id)
                        }
                        error("Remote command failed")
                    }
                }
            }
        }
}
