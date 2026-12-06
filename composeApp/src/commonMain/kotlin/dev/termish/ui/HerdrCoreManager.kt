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
import dev.termish.util.ioDispatcher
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

object HerdrCoreManager {
    private const val PATH_PREFIX =
        "export PATH=\"\$HOME/.local/bin:\$HOME/.cargo/bin:/opt/homebrew/bin:/usr/local/bin:\$PATH\""

    private val json = Json { ignoreUnknownKeys = true }
    private val cache = mutableMapOf<String, List<HerdrTerminalItem>>()
    private val sessions = mutableMapOf<String, SshSession>()
    private val sessionMutex = Mutex()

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

    /** 生成在 Termish 终端内 attach 到指定 herdr-core 终端的启动命令。 */
    fun attachCommand(
        address: String,
        observe: Boolean = false,
    ): String {
        val safe = address.replace(Regex("[^A-Za-z0-9._:-]"), "")
        val flag = if (observe) " --observe" else ""
        // attach 退出（被另一客户端接管 / 链路抖动 / 终端被关）时自动重连，
        // 不把 shell exec 掉；退出原因打印出来便于排查。
        // 带 --history 1000：主屏终端（zsh/bash 等）一进来就有本地 scrollback 可划，
        // 备用屏 TUI（pi 等）在切入备用屏后走自身鼠标滚轮，互不冲突。
        return "$PATH_PREFIX; while :; do hc attach$flag --history 1000 '$safe'; " +
            "echo \"[attach exited: \$?] reattaching in 1s...\"; sleep 1; done"
    }

    suspend fun listTerminals(
        host: Host,
        repository: HostRepository,
    ): Result<List<HerdrTerminalItem>> {
        val cmd = "$PATH_PREFIX; command -v hc >/dev/null 2>&1 || { echo 'HC_MISSING'; exit 1; }; hc ls --json"
        return runRemote(host, repository, cmd, timeoutMs = 15_000).mapCatching { out ->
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
    ): Result<String> {
        val safe = address.replace(Regex("[^A-Za-z0-9._:-]"), "")
        val cmd = "$PATH_PREFIX; hc read --json --lines $lines '$safe'"
        return runRemote(host, repository, cmd, timeoutMs = 15_000).mapCatching { out ->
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
        return runRemote(host, repository, full, timeoutMs = 15_000).mapCatching { out ->
            parseHcListJson(out).also { cache[host.id] = it }
        }
    }

    suspend fun killTerminal(
        host: Host,
        repository: HostRepository,
        address: String,
    ): Result<List<HerdrTerminalItem>> {
        val safe = address.replace(Regex("[^A-Za-z0-9._:-]"), "")
        val full = "$PATH_PREFIX; hc kill '$safe' >/dev/null 2>&1; hc ls --json"
        return runRemote(host, repository, full, timeoutMs = 15_000).mapCatching { out ->
            parseHcListJson(out).also { cache[host.id] = it }
        }
    }

    suspend fun installHerdrCore(
        host: Host,
        repository: HostRepository,
    ): Result<String> {
        val cmd =
            "$PATH_PREFIX; curl -fsSL https://releases.herdr.dev/app/install.sh | sh && " +
                "(command -v hc >/dev/null 2>&1 && echo OK || echo INSTALLED)"
        return runRemote(host, repository, cmd, timeoutMs = 120_000)
    }

    private suspend fun openAuthOnlySession(
        host: Host,
        repository: HostRepository,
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
                connectTimeoutMillis = 15_000,
            )
        val callbacks =
            object : SshCallbacks {
                override suspend fun onOutput(data: ByteArray) {}

                override suspend fun onStderr(data: ByteArray) {}

                override fun onExitStatus(status: Int) {}

                override fun onClosed(reason: String?) {}

                override suspend fun onPrompt(prompt: AuthPrompt): List<String>? = null

                override fun verifyHostKey(hostKey: HostKeyInfo): Boolean {
                    val known = host.knownHostFingerprint
                    return known == null || known == hostKey.fingerprintSha256
                }
            }
        val session: SshSession = createSshSession(conn, callbacks)
        session.connectAuthOnly() ?: run {
            runCatching { session.close() }
            error("SSH auth-only session unavailable")
        }
        return session
    }

    /** 复用按 host.id 常驻的已认证 SSH 连接执行 exec 通道，省去每次重新握手；断线自动重连一次。 */
    private suspend fun runRemote(
        host: Host,
        repository: HostRepository,
        command: String,
        timeoutMs: Long,
    ): Result<String> =
        withContext(ioDispatcher()) {
            sessionMutex.withLock {
                runCatching {
                    val existing = sessions[host.id]
                    if (existing != null) {
                        val out = runCatching { existing.runCommand(command, timeoutMs = timeoutMs) }.getOrNull()
                        if (out != null) return@runCatching out
                        runCatching { existing.close() }
                        sessions.remove(host.id)
                    }
                    val fresh = openAuthOnlySession(host, repository)
                    sessions[host.id] = fresh
                    fresh.runCommand(command, timeoutMs = timeoutMs) ?: run {
                        runCatching { fresh.close() }
                        sessions.remove(host.id)
                        error("Remote command failed")
                    }
                }
            }
        }
}
