package dev.termish.ui

import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.data.resolveCredentials
import dev.termish.ssh.AuthPrompt
import dev.termish.ssh.CommandOutput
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** herdr-core (`hc ls --json` / `herdr-app` 文档) 单条终端信息。 */
data class HerdrTerminalItem(
    val address: String,
    val agent: String,
    val cwd: String,
    val state: String,
    val where: String,
    val status: String = "",
    val spaceId: String = "",
    val tabId: String = "",
    val cols: Int = 0,
    val rows: Int = 0,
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

    /** 优先返回真实 agent 状态（working / blocked / done / error），缺省回退进程状态（live）。 */
    val effectiveStatus: String
        get() = status.trim().ifEmpty { state.trim() }
}

/** 全局 agent 活跃状态汇总（用于 Herdr App 顶栏第 2 行，如 "1 working" / "1 blocked"）。 */
data class HerdrAgentSummary(
    val total: Int = 0,
    val blocked: Int = 0,
    val working: Int = 0,
    val error: Int = 0,
) {
    val hasAlert: Boolean get() = blocked > 0 || error > 0
    val hasWorking: Boolean get() = working > 0

    val label: String
        get() {
            val parts = ArrayList<String>(3)
            if (blocked > 0) parts += "$blocked blocked"
            if (error > 0) parts += "$error error"
            if (working > 0) parts += "$working working"
            return when {
                parts.isNotEmpty() -> parts.joinToString(" · ")
                total > 0 -> "idle"
                else -> ""
            }
        }
}

/** 汇总全部终端的活跃状态。 */
fun summarizeHerdrAgents(terminals: List<HerdrTerminalItem>): HerdrAgentSummary {
    var blocked = 0
    var working = 0
    var error = 0
    for (item in terminals) {
        when (item.effectiveStatus.lowercase()) {
            "blocked" -> blocked++
            "working" -> working++
            "error" -> error++
        }
    }
    return HerdrAgentSummary(
        total = terminals.size,
        blocked = blocked,
        working = working,
        error = error,
    )
}

/** 新建 Herdr 终端结果：返回新建终端地址与同步后的完整列表，便于 UI 创建后自动跳转附着。 */
data class HerdrSpawnResult(
    val createdAddress: String,
    val terminals: List<HerdrTerminalItem>,
) {
    val createdItem: HerdrTerminalItem?
        get() = terminals.firstOrNull { it.address == createdAddress }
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
        val status: JsonElement? = null,
    )

    private fun extractStatusWord(el: JsonElement?): String =
        when (el) {
            is JsonPrimitive -> el.contentOrNull.orEmpty()
            is JsonObject -> (el["state"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            else -> ""
        }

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
                    status = extractStatusWord(it.status),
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

    internal const val SWITCHER_SCRIPT_PATH = "~/.cache/termish/hc-switch.sh"

    /**
     * 远端单 Tab 切换控制脚本正文（POSIX sh）。
     * 通过 SSH exec 通道落盘到 `~/.cache/termish/hc-switch.sh`，避免经 PTY 注入超长命令时
     * 触发 macOS/BSD 1024 字节 `MAX_CANON` 行缓冲截断。
     */
    internal const val SWITCHER_SCRIPT_BODY =
        "#!/bin/sh\n" +
            "export PATH=\"\$HOME/.local/bin:\$HOME/.cargo/bin:/opt/homebrew/bin:/usr/local/bin:\$PATH\"\n" +
            "TOKEN=\"\${1:-default}\"\n" +
            "INIT_ADDR=\"\${2:-}\"\n" +
            "DIR=\"\$HOME/.cache/termish\"\n" +
            "mkdir -p \"\$DIR\"\n" +
            "TARGET=\"\$DIR/target-\$TOKEN\"\n" +
            "ACTIVE=\"\$DIR/active-\$TOKEN\"\n" +
            "SPID=\"\$DIR/sleep-\$TOKEN\"\n" +
            "LPID=\"\$DIR/loop-\$TOKEN\"\n" +
            "echo \$\$ > \"\$LPID\"\n" +
            "rm -f \"\$ACTIVE\" \"\$SPID\"\n" +
            "trap ':' QUIT\n" +
            "trap 'rm -f \"\$TARGET\" \"\$ACTIVE\" \"\$SPID\" \"\$LPID\"' EXIT HUP INT TERM\n" +
            "[ -n \"\$INIT_ADDR\" ] && printf '%s' \"\$INIT_ADDR\" > \"\$TARGET\"\n" +
            "while :; do\n" +
            "  if [ ! -t 0 ] || [ ! -t 1 ]; then\n" +
            "    exit 0\n" +
            "  fi\n" +
            "  ADDR=\$(cat \"\$TARGET\" 2>/dev/null)\n" +
            "  if [ -z \"\$ADDR\" ] && [ -z \"\$INIT_ADDR\" ]; then\n" +
            "    ADDR=\$(hc ls --json 2>/dev/null | grep -o '\"address\":\"[^\"]*\"' | head -n1 | cut -d'\"' -f4)\n" +
            "    [ -n \"\$ADDR\" ] && printf '%s' \"\$ADDR\" > \"\$TARGET\"\n" +
            "  fi\n" +
            "  if [ -z \"\$ADDR\" ]; then\n" +
            "    rm -f \"\$ACTIVE\"\n" +
            "    printf '\\033[?1049l\\033[!p\\033[3J\\033[2J\\033[H' || exit 0\n" +
            "    echo '[Herdr App] waiting for terminal (tap switch)...' || exit 0\n" +
            "    sleep 2 & echo \$! > \"\$SPID\"; wait \$! 2>/dev/null; rm -f \"\$SPID\"\n" +
            "    continue\n" +
            "  fi\n" +
            "  printf '%s' \"\$ADDR\" > \"\$ACTIVE\"\n" +
            "  printf '\\033[?1049l\\033[!p\\033[3J\\033[2J\\033[H' || exit 0\n" +
            "  hc attach --history 1000 \"\$ADDR\"\n" +
            "  RC=\$?\n" +
            "  rm -f \"\$ACTIVE\"\n" +
            "  NEXT=\$(cat \"\$TARGET\" 2>/dev/null)\n" +
            "  if [ \"\$RC\" -eq 0 ] || ( [ -n \"\$NEXT\" ] && [ \"\$NEXT\" != \"\$ADDR\" ] ); then\n" +
            "    continue\n" +
            "  fi\n" +
            "  if [ \"\$RC\" -eq 3 ] || [ \"\$RC\" -eq 11 ]; then\n" +
            "    rm -f \"\$TARGET\"\n" +
            "    continue\n" +
            "  fi\n" +
            "  LIVE_JSON=\$(hc ls --json 2>/dev/null)\n" +
            "  if [ \$? -eq 0 ] && ! printf '%s' \"\$LIVE_JSON\" | grep -q \"\\\"address\\\":\\\"\$ADDR\\\"\"; then\n" +
            "    rm -f \"\$TARGET\"\n" +
            "    continue\n" +
            "  fi\n" +
            "  echo \"[attach exited: \$RC] reattaching in 1s...\" || exit 0\n" +
            "  sleep 1 & echo \$! > \"\$SPID\"; wait \$! 2>/dev/null; rm -f \"\$SPID\"\n" +
            "done\n"

    /** 生成通过 SSH exec 通道原子写入远端切换脚本的命令。 */
    internal fun installSwitcherScriptCommand(): String =
        "DIR=\"\$HOME/.cache/termish\"; mkdir -p \"\$DIR\"; TMP=\"\$DIR/hc-switch.sh.\$\$\"; " +
            "cat <<'__TERMISH_HC_EOF__' > \"\$TMP\"\n" +
            SWITCHER_SCRIPT_BODY +
            "__TERMISH_HC_EOF__\n" +
            "chmod 700 \"\$TMP\" && mv -f \"\$TMP\" \"\$DIR/hc-switch.sh\" && echo HERDR_SCRIPT_OK"

    /**
     * 生成在 PTY 内启动远端切换循环的极短命令（约 55 字节，远低于 macOS 1024 字节
     * `MAX_CANON` 限制，且在 bash/zsh/sh/dash/fish/csh/nu 下均可直接执行）。
     */
    fun switcherCommand(
        controlToken: String,
        initialAddress: String? = null,
    ): String {
        val safeToken = sanitizeControlToken(controlToken)
        val safeInit = initialAddress?.let(::sanitizeAddress).orEmpty()
        return if (safeInit.isNotEmpty()) {
            "sh $SWITCHER_SCRIPT_PATH $safeToken $safeInit"
        } else {
            "sh $SWITCHER_SCRIPT_PATH $safeToken"
        }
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
        ).map { out -> parseSwitchResult(out) }.onSuccess { res ->
            if (res == HerdrSwitchResult.RESTART) {
                runRemote(
                    host = host,
                    repository = repository,
                    command = installSwitcherScriptCommand(),
                    timeoutMs = 10_000,
                    activeSession = activeSession,
                    onAuthPrompt = onAuthPrompt,
                )
            }
        }
    }

    private fun hcRpcCommand(requestLines: List<String>): String {
        val body = requestLines.joinToString("\n")
        return "$PATH_PREFIX; command -v hc >/dev/null 2>&1 || { echo 'HC_MISSING'; exit 1; }; " +
            "hc connect <<'__TERMISH_RPC_EOF__'\n$body\n__TERMISH_RPC_EOF__"
    }

    private suspend fun fetchDocAndRecords(
        host: Host,
        repository: HostRepository,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<Triple<HerdrAppDocument.DocSnapshot?, List<HerdrAppDocument.RawTerminalRecord>?, String>> {
        val cmd =
            hcRpcCommand(
                listOf(
                    HerdrAppDocument.docGetRequest(id = 1),
                    HerdrAppDocument.terminalListRequest(id = 2),
                ),
            )
        return runRemote(
            host = host,
            repository = repository,
            command = cmd,
            timeoutMs = 15_000,
            activeSession = activeSession,
            onAuthPrompt = onAuthPrompt,
        ).mapCatching { out ->
            if (out.contains("HC_MISSING")) error("远端未安装 herdr-core (hc)")
            val responses = HerdrAppDocument.parseRpcResponses(out)
            val docSnap = HerdrAppDocument.parseDocSnapshot(responses[1])
            val records = HerdrAppDocument.parseTerminalListResponse(responses[2])
            Triple(docSnap, records, out)
        }
    }

    private suspend fun applyLabelPatches(
        host: Host,
        repository: HostRepository,
        patches: List<HerdrAppDocument.LabelPatch>,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ) {
        if (patches.isEmpty()) return
        val rpcLines =
            patches.mapIndexed { idx, patch ->
                HerdrAppDocument.terminalLabelRequest(
                    id = idx + 1,
                    address = patch.address,
                    labels = patch.labels,
                )
            }
        runRemote(
            host = host,
            repository = repository,
            command = hcRpcCommand(rpcLines),
            timeoutMs = 15_000,
            activeSession = activeSession,
            onAuthPrompt = onAuthPrompt,
        )
    }

    private suspend fun commitDocumentWithCas(
        host: Host,
        repository: HostRepository,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
        fallbackLabelPatches: List<HerdrAppDocument.LabelPatch> = emptyList(),
        mutate: (
            doc: HerdrAppDocument.DocSnapshot,
            records: List<HerdrAppDocument.RawTerminalRecord>,
        ) -> Pair<JsonObject, List<HerdrAppDocument.LabelPatch>>?,
    ): Result<List<HerdrTerminalItem>> {
        repeat(5) {
            val fetched =
                fetchDocAndRecords(host, repository, activeSession, onAuthPrompt).getOrElse {
                    return Result.failure(it)
                }
            val (docSnap, records, rawOut) = fetched
            if (docSnap == null || records == null) {
                applyLabelPatches(host, repository, fallbackLabelPatches, activeSession, onAuthPrompt)
                val fallback = parseHcListJson(rawOut).also { cache[host.id] = it }
                return Result.success(fallback)
            }
            val mutation = mutate(docSnap, records)
            if (mutation == null) {
                val merged = HerdrAppDocument.mergeTerminals(docSnap.value, records).also { cache[host.id] = it }
                return Result.success(merged)
            }
            val (updatedDoc, labelPatches) = mutation
            if (updatedDoc == docSnap.value) {
                applyLabelPatches(host, repository, labelPatches, activeSession, onAuthPrompt)
                val merged = HerdrAppDocument.mergeTerminals(docSnap.value, records).also { cache[host.id] = it }
                return Result.success(merged)
            }
            // 先提交 doc.set（CAS），确认写入成功后再写 terminal.label，
            // 避免冲突重试或提前打 herdr.space 标签触发桌面端 Herdr.app 并发领养造成重复 pane。
            val writeRes =
                runRemote(
                    host = host,
                    repository = repository,
                    command =
                        hcRpcCommand(
                            listOf(
                                HerdrAppDocument.docSetRequest(
                                    id = 1,
                                    version = docSnap.version,
                                    value = updatedDoc,
                                ),
                            ),
                        ),
                    timeoutMs = 15_000,
                    activeSession = activeSession,
                    onAuthPrompt = onAuthPrompt,
                )
            val writeOut = writeRes.getOrElse { return Result.failure(it) }
            val writeResponses = HerdrAppDocument.parseRpcResponses(writeOut)
            if (HerdrAppDocument.isConflictError(writeResponses[1])) {
                return@repeat
            }
            val docCommitted = writeResponses[1]?.get("result") != null
            if (docCommitted) {
                applyLabelPatches(host, repository, labelPatches, activeSession, onAuthPrompt)
            }
            val effectiveDoc = if (docCommitted) updatedDoc else docSnap.value
            val merged = HerdrAppDocument.mergeTerminals(effectiveDoc, records).also { cache[host.id] = it }
            return Result.success(merged)
        }
        // 重试耗尽仍冲突时兜底打上标签并返回最新读取结果，不阻塞 UI
        applyLabelPatches(host, repository, fallbackLabelPatches, activeSession, onAuthPrompt)
        return fetchDocAndRecords(host, repository, activeSession, onAuthPrompt).mapCatching { (docSnap, records, rawOut) ->
            if (docSnap != null && records != null) {
                HerdrAppDocument.mergeTerminals(docSnap.value, records)
            } else {
                parseHcListJson(rawOut)
            }.also { cache[host.id] = it }
        }
    }

    suspend fun listTerminals(
        host: Host,
        repository: HostRepository,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<List<HerdrTerminalItem>> =
        commitDocumentWithCas(
            host = host,
            repository = repository,
            activeSession = activeSession,
            onAuthPrompt = onAuthPrompt,
        ) { docSnap, records ->
            // 将历史未入档的手机端 where 标签终端自动补录进 herdr-app 文档，桌面端立刻同步出 Tab
            HerdrAppDocument.reconcileUnplacedTerminals(docSnap.value, records)?.let {
                it.updatedDoc to it.labelPatches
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
        // 工作区传入的已认证通道可能没有 PTY。直接读取，避免预览时另开 SSH、重复认证。
        val response =
            if (activeSession != null) {
                withContext(ioDispatcher()) {
                    runCatching { checkNotNull(activeSession.runCommandDetailed(cmd, 15_000)).stdout }
                }
            } else {
                runRemote(host, repository, cmd, timeoutMs = 15_000, onAuthPrompt = onAuthPrompt)
            }
        return response.mapCatching { out ->
            val start = out.indexOf('{')
            val end = out.lastIndexOf('}')
            check(start >= 0 && end >= start) { "hc read" }
            json.decodeFromString<HcReadResponse>(out.substring(start, end + 1)).text
        }
    }

    /** 将用户输入的启动命令拆分为 argv 列表（支持单/双引号）；留空时返回空列表以交给远端默认 Shell。 */
    internal fun tokenizeCommand(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val tokens = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var hasToken = false
        for (ch in trimmed) {
            when {
                quote != null -> {
                    if (ch == quote) {
                        quote = null
                    } else {
                        cur.append(ch)
                    }
                }
                ch == '\'' || ch == '"' -> {
                    quote = ch
                    hasToken = true
                }
                ch.isWhitespace() -> {
                    if (hasToken) {
                        tokens += cur.toString()
                        cur.clear()
                        hasToken = false
                    }
                }
                else -> {
                    cur.append(ch)
                    hasToken = true
                }
            }
        }
        if (hasToken) tokens += cur.toString()
        return tokens
    }

    /**
     * 构造 `hc run` 远端命令：
     * - 未填启动命令时不传 argv，由远端 herdr-core 自动启动宿主默认 Shell（macOS zsh / Linux bash）；
     * - 仅附带内部幂等追踪标签 `termish.req`，不在 `hc run` 阶段提前写入 `herdr.space`/`where`，
     *   避免在 `doc.set` 提交前被桌面端 `Herdr.app` 或手机端轮询提前领养，导致同一终端出现两个 pane。
     */
    internal fun buildSpawnRunCommand(
        cwd: String,
        command: String,
        requestId: String = HerdrAppDocument.freshId("req"),
    ): String {
        val trimmedCwd = cwd.trim()
        val safeReqId = sanitizeControlToken(requestId)
        val cwdFlag =
            when {
                trimmedCwd.isEmpty() || trimmedCwd == "~" -> ""
                trimmedCwd.startsWith("~/") ->
                    " --cwd \"\$HOME\"/'${trimmedCwd.removePrefix("~/").replace("'", "'\\''")}'"
                else -> " --cwd '${trimmedCwd.replace("'", "'\\''")}'"
            }
        val labelFlags = " --label 'termish.req=$safeReqId'"
        val cmdArgs = tokenizeCommand(command)
        val argvSuffix =
            if (cmdArgs.isEmpty()) {
                ""
            } else {
                " -- " + cmdArgs.joinToString(" ") { "'${it.replace("'", "'\\''")}'" }
            }
        return "$PATH_PREFIX; command -v hc >/dev/null 2>&1 || { echo 'HC_MISSING' >&2; exit 127; }; " +
            "hc run --bg --keep --no-parent --json$cwdFlag$labelFlags$argvSuffix"
    }

    private suspend fun executeIdempotentSpawn(
        host: Host,
        repository: HostRepository,
        runCmd: String,
        requestId: String,
        activeSession: SshSession?,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)?,
    ): Result<Pair<String, String>> {
        val firstRes =
            runRemoteDetailed(
                host = host,
                repository = repository,
                command = runCmd,
                timeoutMs = 15_000,
                activeSession = activeSession,
                onAuthPrompt = onAuthPrompt,
                allowFallbackRetry = false,
            )
        if (firstRes.isSuccess) {
            val out = firstRes.getOrThrow()
            val parsed = HerdrAppDocument.parseRunResult(out.stdout)
            if (parsed != null) return Result.success(parsed)
            return Result.failure(IllegalStateException(spawnFailureDetail(out)))
        }
        // SSH 通道中途断开或超时前远端可能已经执行完 `hc run`：先按 `termish.req` 核对，
        // 若远端已存在该终端则直接复用，绝不重复 spawn 第二个终端；确认未创建时再重连重试一次。
        val probe = fetchDocAndRecords(host, repository, activeSession = null, onAuthPrompt = onAuthPrompt)
        val alreadySpawned =
            probe
                .getOrNull()
                ?.second
                ?.firstOrNull {
                    it.labels["termish.req"] == requestId &&
                        (it.state.equals("live", ignoreCase = true) || it.state.isBlank())
                }
        if (alreadySpawned != null) {
            return Result.success(alreadySpawned.address to alreadySpawned.cwd)
        }
        val retryRes =
            runRemoteDetailed(
                host = host,
                repository = repository,
                command = runCmd,
                timeoutMs = 15_000,
                activeSession = null,
                onAuthPrompt = onAuthPrompt,
                allowFallbackRetry = false,
            ).getOrElse { return Result.failure(it) }
        val parsedRetry = HerdrAppDocument.parseRunResult(retryRes.stdout)
        return if (parsedRetry != null) {
            Result.success(parsedRetry)
        } else {
            Result.failure(IllegalStateException(spawnFailureDetail(retryRes)))
        }
    }

    private fun spawnFailureDetail(runRes: CommandOutput): String =
        when {
            runRes.stderr.contains("HC_MISSING") || runRes.stdout.contains("HC_MISSING") ->
                "远端未安装 herdr-core (hc)"
            else ->
                HerdrAppDocument.parseErrorMessage(runRes.stderr)
                    ?: HerdrAppDocument.parseErrorMessage(runRes.stdout)
                    ?: "创建终端失败 (exit ${runRes.exitCode ?: -1})"
        }

    suspend fun spawnTerminal(
        host: Host,
        repository: HostRepository,
        cwd: String,
        command: String,
        spaceName: String = "",
        tabName: String = "1",
        targetSpaceId: String? = null,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<HerdrSpawnResult> {
        val trimmedCwd = cwd.trim()
        val explicitSpaceName = spaceName.trim()
        val resolvedSpace =
            explicitSpaceName
                .ifEmpty { trimmedCwd.trimEnd('/').substringAfterLast('/').ifEmpty { "~" } }
        val resolvedTab = tabName.trim().ifEmpty { "1" }
        val newSpaceId = targetSpaceId?.takeIf { it.isNotBlank() } ?: HerdrAppDocument.freshId("sp")
        val tabId = HerdrAppDocument.freshId("tb")
        val paneId = HerdrAppDocument.freshId("p")
        val requestId = HerdrAppDocument.freshId("req")
        val runCmd =
            buildSpawnRunCommand(
                cwd = trimmedCwd,
                command = command,
                requestId = requestId,
            )
        val (newAddress, spawnedCwd) =
            executeIdempotentSpawn(
                host = host,
                repository = repository,
                runCmd = runCmd,
                requestId = requestId,
                activeSession = activeSession,
                onAuthPrompt = onAuthPrompt,
            ).getOrElse { return Result.failure(it) }
        val folderForDoc = spawnedCwd.ifBlank { trimmedCwd }
        val docSpaceName = if (targetSpaceId.isNullOrBlank()) explicitSpaceName else resolvedSpace
        val fallbackLabels =
            listOf(
                HerdrAppDocument.LabelPatch(
                    address = newAddress,
                    labels =
                        mapOf(
                            "herdr.space" to newSpaceId,
                            "herdr.tab" to tabId,
                            "herdr.seen" to "0",
                            "where" to "$resolvedSpace / $resolvedTab",
                        ),
                ),
            )
        return commitDocumentWithCas(
            host = host,
            repository = repository,
            activeSession = activeSession,
            onAuthPrompt = onAuthPrompt,
            fallbackLabelPatches = fallbackLabels,
        ) { docSnap, records ->
            val byAddr = records.associateBy { it.address }
            val (updatedDoc, resolvedSpaceId) =
                HerdrAppDocument.addTabToDocument(
                    doc = docSnap.value,
                    targetSpaceId = targetSpaceId,
                    spaceName = docSpaceName,
                    folder = folderForDoc,
                    newSpaceId = newSpaceId,
                    tabId = tabId,
                    tabName = resolvedTab,
                    paneId = paneId,
                    address = newAddress,
                    recordsByAddress = byAddr,
                )
            val patches =
                listOf(
                    HerdrAppDocument.LabelPatch(
                        address = newAddress,
                        labels =
                            mapOf(
                                "herdr.space" to resolvedSpaceId,
                                "herdr.tab" to tabId,
                                "herdr.seen" to "0",
                                "where" to "$resolvedSpace / $resolvedTab",
                            ),
                    ),
                )
            updatedDoc to patches
        }.map { terminals ->
            HerdrSpawnResult(
                createdAddress = newAddress,
                terminals = terminals,
            )
        }
    }

    suspend fun killTerminal(
        host: Host,
        repository: HostRepository,
        address: String,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<List<HerdrTerminalItem>> {
        val safe = sanitizeAddress(address)
        val killCmd = "$PATH_PREFIX; hc kill '$safe' >/dev/null 2>&1 || true"
        runRemote(
            host = host,
            repository = repository,
            command = killCmd,
            timeoutMs = 15_000,
            activeSession = activeSession,
            onAuthPrompt = onAuthPrompt,
        ).onFailure { return Result.failure(it) }
        return commitDocumentWithCas(
            host = host,
            repository = repository,
            activeSession = activeSession,
            onAuthPrompt = onAuthPrompt,
        ) { docSnap, _ ->
            HerdrAppDocument.removeTerminalFromDocument(docSnap.value, safe)?.let { it to emptyList() }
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

    // 页面已销毁时，其协程作用域可能已取消，关 socket 仍应执行。
    internal fun closeAuthOnlySession(session: SshSession) {
        cleanupScope.launch { runCatching { session.close() } }
    }

    internal suspend fun openAuthOnlySession(
        host: Host,
        repository: HostRepository,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
        confirmHost: ((HostKeyInfo) -> Boolean)? = null,
        onSessionClosed: ((SshSession) -> Unit)? = null,
    ): SshSession {
        val settings = repository.loadSettings()
        val (password, privateKey) = resolveCredentials(host)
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
                    if (onSessionClosed != null) return onSessionClosed(closed)
                    cleanupScope.launch {
                        sessionsLock.withLock {
                            if (sessions[host.id] === closed) sessions.remove(host.id)
                        }
                    }
                }

                override suspend fun onPrompt(prompt: AuthPrompt): List<String>? = onAuthPrompt?.invoke(prompt)

                override fun verifyHostKey(hostKey: HostKeyInfo): Boolean {
                    if (confirmHost != null) return confirmHost(hostKey)
                    val known =
                        repository.getHost(host.id)?.knownHostFingerprint
                            ?: host.knownHostFingerprint
                    return known == hostKey.fingerprintSha256 || (known == null && !settings.verifyHostKeyOnFirstUse)
                }
            }
        val session: SshSession = sessionFactory(conn, callbacks)
        createdSession = session
        try {
            checkNotNull(session.connectAuthOnly()) { "SSH auth-only session unavailable" }
        } catch (e: Throwable) {
            runCatching { session.close() }
            throw e
        }
        return session
    }

    /** 工作区浏览绝不补录桌面布局、重试认证、发起新连接或触发 attach。 */
    internal suspend fun inspectTerminals(session: SshSession): List<HerdrTerminalItem> =
        withContext(ioDispatcher()) {
            val command =
                hcRpcCommand(
                    listOf(HerdrAppDocument.docGetRequest(1), HerdrAppDocument.terminalListRequest(2)),
                )
            val raw = session.runCommandDetailed(command, 10_000)?.stdout ?: error("SSH")
            if (raw.contains("HC_MISSING")) error("HC_MISSING")
            val responses = HerdrAppDocument.parseRpcResponses(raw)
            val doc = HerdrAppDocument.parseDocSnapshot(responses[1])
            val records = HerdrAppDocument.parseTerminalListResponse(responses[2])
            val rows =
                if (doc != null && records != null) {
                    HerdrAppDocument.mergeTerminals(doc.value, records)
                } else {
                    val legacy = session.runCommandDetailed("$PATH_PREFIX; hc ls --json", 10_000)
                    check(legacy != null && legacy.stdout.contains("\"terminals\"")) { "hc ls" }
                    parseHcListJson(legacy.stdout)
                }
            rows.filter { validHerdrAddress(it.address) }.distinctBy { it.address }
        }

    private suspend fun runRemote(
        host: Host,
        repository: HostRepository,
        command: String,
        timeoutMs: Long,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
    ): Result<String> =
        runRemoteDetailed(
            host = host,
            repository = repository,
            command = command,
            timeoutMs = timeoutMs,
            activeSession = activeSession,
            onAuthPrompt = onAuthPrompt,
        ).map { it.stdout }

    /**
     * 执行远端 `hc` 控制面命令并返回 stdout + stderr + exitCode：
     * 1. 若已有同主机已认证的活跃终端会话 [activeSession]，直接复用其 exec 通道
     *    （零二次握手、无需为加密私钥/2FA 二次输入口令）；
     * 2. 否则复用按 host.id 缓存的独立 auth-only 连接，断线自动重连一次并透传 [onAuthPrompt]。
     */
    private suspend fun runRemoteDetailed(
        host: Host,
        repository: HostRepository,
        command: String,
        timeoutMs: Long,
        activeSession: SshSession? = null,
        onAuthPrompt: (suspend (AuthPrompt) -> List<String>?)? = null,
        allowFallbackRetry: Boolean = true,
    ): Result<CommandOutput> =
        withContext(ioDispatcher()) {
            sessionMutex.withLock {
                runCatching {
                    if (activeSession != null && activeSession.isActive()) {
                        val reused = runCatching { activeSession.runCommandDetailed(command, timeoutMs = timeoutMs) }.getOrNull()
                        if (reused != null) return@runCatching reused
                        if (!allowFallbackRetry) error("Remote command failed on active session")
                    }
                    val existing = sessionsLock.withLock { sessions[host.id] }
                    if (existing != null) {
                        val out = runCatching { existing.runCommandDetailed(command, timeoutMs = timeoutMs) }.getOrNull()
                        if (out != null) return@runCatching out
                        runCatching { existing.close() }
                        sessionsLock.withLock {
                            if (sessions[host.id] === existing) sessions.remove(host.id)
                        }
                        if (!allowFallbackRetry) error("Remote command failed on cached session")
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
                    val out = fresh.runCommandDetailed(command, timeoutMs = timeoutMs)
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
