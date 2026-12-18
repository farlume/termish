package dev.termish.ui

import com.russhwolf.settings.MapSettings
import dev.termish.TermishApplication
import dev.termish.data.ConnectionMode
import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.ssh.AuthPrompt
import dev.termish.ssh.CommandOutput
import dev.termish.ssh.CommandResult
import dev.termish.ssh.HostKeyInfo
import dev.termish.ssh.PromptField
import dev.termish.ssh.SessionInfo
import dev.termish.ssh.SshAuthMethod
import dev.termish.ssh.SshCallbacks
import dev.termish.ssh.SshExecChannel
import dev.termish.ssh.SshSession
import dev.termish.util.NetworkChangeKind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TerminalController 状态机与输出管线（fake SshSession + 可控主调度器）：
 * 连接状态转换、TOFU 指纹保存、启动命令、意外断线重连、close/destroy 语义、
 * CancellationException 不误报失败、输出经主线程消费进 buffer。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TermishApplication::class)
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalControllerTest {
    private val scheduler = TestCoroutineScheduler()
    private val mainDispatcher = StandardTestDispatcher(scheduler)

    @BeforeTest
    fun setupMain() {
        Dispatchers.setMain(mainDispatcher)
    }

    @AfterTest
    fun tearDownMain() {
        Dispatchers.resetMain()
    }

    private fun repo() = HostRepository(MapSettings())

    private fun host(startup: String = "") = Host(id = "h1", name = "dev", hostname = "example.com", username = "root", startupCommand = startup)

    /** Mosh + Herdr 会话（mosh 引导直接跑 herdr）。 */
    private fun herdrMoshHost() = host().copy(connectionMode = ConnectionMode.MOSH)

    // herdr --version 输出（探测判「已安装」用；snapshot 判 daemon 运行用）
    private val versionOutput = "herdr 0.8.0"

    @Test
    fun sharedHostKeyWaiterIsReleasedWhenOwnerRejectsOnDispose() {
        val answer = CompletableDeferred<Boolean>()
        val started = CountDownLatch(1)
        var accepted = true
        val waiter =
            Thread {
                started.countDown()
                accepted = awaitHostKeyPromptAnswer(answer)
            }

        waiter.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        answer.complete(false)
        waiter.join(1_000)

        assertFalse(waiter.isAlive)
        assertFalse(accepted)
    }

    private class FakeExec(
        val onWrite: (ByteArray) -> Unit = {},
        /** true = read 立即返回 null（模拟脚本/程序已退出 EOF）；默认返回空块保持通道活跃。 */
        val eof: Boolean = false,
    ) : SshExecChannel {
        var closed = false

        override fun read(): ByteArray? = if (closed || eof) null else ByteArray(0)

        override fun write(data: ByteArray) = onWrite(data)

        override fun close() {
            closed = true
        }
    }

    private class FakeSsh(
        var connectError: Throwable? = null,
        var commandHandler: (String) -> String? = { null },
        var execFactory: ((String) -> SshExecChannel?)? = null,
        var healthy: Boolean = true,
    ) : SshSession {
        lateinit var callbacks: SshCallbacks
        val sent = mutableListOf<ByteArray>()
        val execCommands = mutableListOf<String>()
        var closed = false
        var resized = 0
        val healthChecks = AtomicInteger()

        override fun connectAndStart(
            columns: Int,
            rows: Int,
        ): SessionInfo {
            connectError?.let { throw it }
            return SessionInfo(
                serverVersion = "SSH-2.0-fake",
                hostKey = HostKeyInfo("ssh-ed25519", "SHA256:test", "md5"),
                kexAlgorithm = "curve25519-sha256",
            )
        }

        override fun resize(
            columns: Int,
            rows: Int,
            widthPx: Int,
            heightPx: Int,
        ) {
            resized++
        }

        override fun sendData(data: ByteArray) {
            sent += data
        }

        override fun connectAndRun(
            command: String,
            timeoutMs: Long,
        ): CommandResult = throw UnsupportedOperationException()

        override fun runCommandDetailed(
            command: String,
            timeoutMs: Long,
        ): CommandOutput? = commandHandler(command)?.let { CommandOutput(it, "", 0) }

        override fun startExec(
            command: String,
            columns: Int,
            rows: Int,
        ): SshExecChannel? {
            execCommands += command
            return execFactory?.invoke(command)
        }

        override fun close() {
            closed = true
        }

        override fun isActive(): Boolean = !closed

        override fun checkAlive(timeoutMillis: Long): Boolean {
            healthChecks.incrementAndGet()
            return !closed && healthy
        }
    }

    private fun controller(
        fake: FakeSsh,
        repo: HostRepository = repo(),
        autoReconnect: Boolean = true,
        startup: String = "",
    ): Triple<TerminalController, FakeSsh, HostRepository> {
        val r = repo
        val c =
            TerminalController(host(startup), "pw", null, r, autoReconnect) { _, cb ->
                fake.callbacks = cb
                fake
            }
        return Triple(c, fake, r)
    }

    private fun herdrController(
        fake: FakeSsh,
        repo: HostRepository = repo(),
    ): Pair<TerminalController, FakeSsh> {
        val c =
            TerminalController(host(), "pw", null, repo, false, launchMode = TerminalLaunchMode.HERDR) { _, cb ->
                fake.callbacks = cb
                fake
            }
        return c to fake
    }

    private fun herdrMoshController(
        fake: FakeSsh,
        repo: HostRepository = repo(),
        autoReconnect: Boolean = false,
    ): Pair<TerminalController, FakeSsh> {
        val c =
            TerminalController(
                herdrMoshHost(),
                "pw",
                null,
                repo,
                autoReconnect,
                launchMode = TerminalLaunchMode.HERDR,
            ) { _, cb ->
                fake.callbacks = cb
                fake
            }
        return c to fake
    }

    private fun moshController(
        fake: FakeSsh,
        repo: HostRepository = repo(),
    ): Pair<TerminalController, FakeSsh> {
        val c =
            TerminalController(host().copy(connectionMode = ConnectionMode.MOSH), "pw", null, repo, false) { _, cb ->
                fake.callbacks = cb
                fake
            }
        return c to fake
    }

    private fun awaitStatus(
        c: TerminalController,
        expected: ConnStatus,
    ) = runBlocking {
        withTimeout(5_000) {
            while (c.status != expected) {
                delay(10)
                // 泵主线程消费者：fake exec 的读循环热转产空块会把 256 容量
                // 输出队列灌满，不排干则读循环卡在背压上、后续状态永远等不到
                scheduler.advanceUntilIdle()
            }
        }
    }

    /** 等待 shell 发送内容包含目标命令（带超时）。
     *  finishConnected 先置 CONNECTED 再 sendData（UI 先亮连接态再注入启动命令，
     *  有意顺序）：awaitStatus 返回后注入可能尚未落地，直接断言 f.sent 会撞
     *  窗口——CI 慢机器上必现 flaky（v1.1.7 tag run 即此）。轮询等注入到达。 */
    private fun awaitSent(
        f: FakeSsh,
        expected: String,
    ) = runBlocking {
        withTimeout(5_000) {
            while (f.sent.none { it.decodeToString() == expected }) {
                delay(10)
                scheduler.advanceUntilIdle()
            }
        }
    }

    /** 等待 shell 注入 herdr 启动命令（延迟 + 清屏前缀形态；带超时）。 */
    private fun awaitHerdrLaunch(
        f: FakeSsh,
        bin: String,
    ) = runBlocking {
        withTimeout(5_000) {
            while (f.sent.none {
                    it.decodeToString().contains("printf") && it.decodeToString().contains(bin)
                }
            ) {
                delay(10)
                scheduler.advanceUntilIdle()
            }
        }
    }

    private fun herdrLaunchIn(
        f: FakeSsh,
        bin: String,
    ): String? =
        f.sent
            .firstOrNull { it.decodeToString().contains("printf") && it.decodeToString().contains(bin) }
            ?.decodeToString()

    private fun TerminalController.bufferText(): String =
        buildString {
            val b = buffer
            for (r in 0 until b.rows) {
                val line = b.absLine(b.totalLines() - b.rows + r)
                for (col in 0 until b.cols) append(line.cells[col].codePoint.toChar())
                append('\n')
            }
        }

    @Test
    fun connectSuccessSetsConnectedAndRecordsFingerprint() {
        val (c, fake, r) = controller(FakeSsh())
        r.upsertHost(host())
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        assertEquals("SHA256:test", r.getHost("h1")!!.knownHostFingerprint)
        assertTrue(!fake.closed)
        c.destroy()
    }

    @Test
    fun systemProbeDoesNotEraseFingerprint() {
        // 回归：连接成功后系统探测用 c.host 创建时快照整条 upsert，把
        // touchConnected/TOFU 刚记录的指纹抹掉 → 每次重连/新会话/SFTP
        // 都重复弹确认窗（新主机 system 必为空，探测必触发）
        val (c, _, r) =
            controller(
                FakeSsh(commandHandler = { cmd ->
                    if (cmd.contains("os-release")) "ID=ubuntu" else null
                }),
            )
        r.upsertHost(host())
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        // 等探测完成（system 落盘）后断言指纹仍在：两者共存
        runBlocking {
            withTimeout(5_000) { while (r.getHost("h1")?.system.isNullOrBlank()) delay(10) }
        }
        assertEquals("ubuntu", r.getHost("h1")!!.system)
        assertEquals("SHA256:test", r.getHost("h1")!!.knownHostFingerprint, "系统探测不应抹掉已记录指纹")
        c.destroy()
    }

    @Test
    fun connectSendsStartupCommand() {
        val (c, fake, _) = controller(FakeSsh(), startup = "tmux new -A -s main")
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        // CONNECTED 置位后启动命令在同一协程稍后发出：轮询等待，避免竞态
        runBlocking {
            withTimeout(5_000) {
                while (fake.sent.none { it.decodeToString().trim() == "tmux new -A -s main" }) delay(10)
            }
        }

        assertTrue(fake.sent.any { it.decodeToString().trim() == "tmux new -A -s main" })
        c.destroy()
    }

    @Test
    fun connectFailureSetsError() {
        val (c, _, _) = controller(FakeSsh(connectError = IllegalStateException("boom")))
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.ERROR)

        assertTrue(c.errorMessage!!.contains("boom"))
        c.destroy()
    }

    @Test
    fun cancellationIsNotReportedAsError() {
        val (c, _, _) = controller(FakeSsh(connectError = CancellationException("cancelled")))
        c.connect(80, 24)
        runBlocking { delay(200) } // 让 IO 上的连接协程跑完

        assertNotEquals(ConnStatus.ERROR, c.status)
        c.destroy()
    }

    @Test
    fun outputReachesEmulatorViaMainConsumer() {
        val (c, fake, _) = controller(FakeSsh())
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        runBlocking { fake.callbacks.onOutput("hello\n".encodeToByteArray()) }
        scheduler.advanceUntilIdle()

        val text = c.bufferText()
        assertTrue(text.startsWith("hello"), "buffer 应包含输出，实际: $text")
        c.destroy()
    }

    @Test
    fun specialKeyDispatchReadsRemoteCursorModeWithoutRecreatingCallback() {
        val (c, fake, _) = controller(FakeSsh())
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        val onKey = c::sendSpecialKey
        val keys =
            listOf(
                SpecialKey.UP to 'A',
                SpecialKey.DOWN to 'B',
                SpecialKey.RIGHT to 'C',
                SpecialKey.LEFT to 'D',
                SpecialKey.HOME to 'H',
                SpecialKey.END to 'F',
            )

        try {
            for ((mode, prefix) in listOf(false to 0x5b, true to 0x4f, false to 0x5b)) {
                // Split DECSET/DECRST across output chunks as a real SSH stream can do.
                runBlocking {
                    fake.callbacks.onOutput("\u001b[?1".encodeToByteArray())
                    fake.callbacks.onOutput((if (mode) "h" else "l").encodeToByteArray())
                }
                scheduler.advanceUntilIdle()
                assertEquals(mode, c.buffer.applicationCursorKeys)
                for ((key, final) in keys) {
                    onKey(key)
                    assertContentEquals(byteArrayOf(0x1b, prefix.toByte(), final.code.toByte()), fake.sent.last(), key.name)
                }
            }
        } finally {
            c.destroy()
        }
    }

    @Test
    fun existingSessionTabsKeepIndependentCursorModesAcrossBackgroundResume() {
        val r = repo()
        val (first, firstSsh, _) = controller(FakeSsh(), repo = r)
        val (second, secondSsh, _) = controller(FakeSsh(), repo = r)
        val manager = SessionManager(r)
        manager.sessions.addAll(listOf(first, second))
        first.connect(80, 24)
        second.connect(80, 24)
        awaitStatus(first, ConnStatus.CONNECTED)
        awaitStatus(second, ConnStatus.CONNECTED)
        val firstBuffer = first.buffer
        val firstTab = SessionTab.Terminal(first)
        val secondTab = SessionTab.Terminal(second)

        try {
            runBlocking { firstSsh.callbacks.onOutput("\u001b[?1h".encodeToByteArray()) }
            scheduler.advanceUntilIdle()
            secondTab.controller.sendSpecialKey(SpecialKey.UP)
            assertContentEquals(byteArrayOf(0x1b, 0x5b, 0x41), secondSsh.sent.last())
            firstTab.controller.sendSpecialKey(SpecialKey.UP)
            assertContentEquals(byteArrayOf(0x1b, 0x4f, 0x41), firstSsh.sent.last())

            manager.noteBackgrounded()
            // Output still updates each session's emulator while its UI is absent.
            runBlocking { secondSsh.callbacks.onOutput("\u001b[?1h".encodeToByteArray()) }
            scheduler.advanceUntilIdle()
            manager.reconnectDroppedSessions()

            val resumed = SessionTab.Terminal(manager.sessions.first { it.sessionId == firstTab.id })
            assertTrue(resumed.controller === first)
            assertTrue(resumed.controller.buffer === firstBuffer)
            resumed.controller.sendSpecialKey(SpecialKey.DOWN)
            assertContentEquals(byteArrayOf(0x1b, 0x4f, 0x42), firstSsh.sent.last())

            runBlocking { firstSsh.callbacks.onOutput("\u001b[?1l".encodeToByteArray()) }
            scheduler.advanceUntilIdle()
            resumed.controller.sendSpecialKey(SpecialKey.UP)
            assertContentEquals(byteArrayOf(0x1b, 0x5b, 0x41), firstSsh.sent.last())
            secondTab.controller.sendSpecialKey(SpecialKey.UP)
            assertContentEquals(byteArrayOf(0x1b, 0x4f, 0x41), secondSsh.sent.last())
        } finally {
            manager.sessions.forEach { it.destroy() }
        }
    }

    @Test
    fun unexpectedCloseInitiatesReconnect() {
        val (c, fake, _) = controller(FakeSsh())
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        fake.callbacks.onClosed(null)

        assertEquals(ConnStatus.CONNECTING, c.status)
        assertEquals(1, c.reconnectCount)
        c.destroy()
    }

    @Test
    fun healthyForegroundVerificationKeepsCurrentSession() {
        val (c, fake, _) = controller(FakeSsh())
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        runBlocking { fake.callbacks.onOutput("\u001b[?1h".encodeToByteArray()) }
        scheduler.advanceUntilIdle()

        c.verifySshConnection(SessionReconnectCause.FOREGROUND_RESUME)
        runBlocking {
            withTimeout(5_000) {
                while (fake.healthChecks.get() == 0) delay(10)
            }
        }

        assertEquals(ConnStatus.CONNECTED, c.status)
        assertTrue(c.session === fake)
        assertFalse(fake.closed)
        assertEquals(0, c.reconnectCount)
        assertTrue(c.buffer.applicationCursorKeys)
        c.sendSpecialKey(SpecialKey.UP)
        assertContentEquals(byteArrayOf(0x1b, 0x4f, 0x41), fake.sent.last())
        c.destroy()
    }

    @Test
    fun failedForegroundVerificationRebuildsExactlyOnce() {
        val first = FakeSsh(healthy = false)
        val second = FakeSsh()
        val factoryCalls = AtomicInteger()
        val c =
            TerminalController(host(), "pw", null, repo(), true) { _, callbacks ->
                when (factoryCalls.getAndIncrement()) {
                    0 -> first.also { it.callbacks = callbacks }
                    else -> second.also { it.callbacks = callbacks }
                }
            }
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        c.verifySshConnection(SessionReconnectCause.FOREGROUND_RESUME)
        runBlocking {
            withTimeout(5_000) {
                while (factoryCalls.get() < 2 || c.status != ConnStatus.CONNECTED) delay(10)
            }
        }

        assertEquals(1, first.healthChecks.get())
        assertTrue(first.closed)
        assertTrue(c.session === second)
        assertEquals(2, factoryCalls.get())
        assertEquals(0, c.reconnectCount)
        assertNull(c.reconnectCause)
        c.destroy()
    }

    @Test
    fun networkChangeVerifiesHealthySshWithoutDisconnecting() {
        val (c, fake, _) = controller(FakeSsh())
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        c.networkImmuneUntilMs = 0L

        c.onNetworkChanged(NetworkChangeKind.DEFAULT_NETWORK_CHANGED)
        runBlocking {
            withTimeout(5_000) {
                while (fake.healthChecks.get() == 0) delay(10)
            }
        }

        assertEquals(ConnStatus.CONNECTED, c.status)
        assertFalse(fake.closed)
        c.destroy()
    }

    @Test
    fun failedReconnectContinuesUntilConfiguredLimit() {
        val fake = FakeSsh()
        val (c, _, _) = controller(fake)
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        fake.connectError = IllegalStateException("offline")
        fake.callbacks.onClosed("lost")

        runBlocking {
            withTimeout(15_000) {
                while (c.status != ConnStatus.CLOSED) delay(10)
            }
        }

        assertEquals(3, c.reconnectCount)
        assertEquals("offline", c.errorMessage)
        c.destroy()
    }

    @Test
    fun noAutoReconnectLeavesClosed() {
        val (c, fake, _) = controller(FakeSsh(), autoReconnect = false)
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        fake.callbacks.onClosed("bye")

        assertEquals(ConnStatus.CLOSED, c.status)
        assertEquals("bye", c.errorMessage)
        c.destroy()
    }

    @Test
    fun closeStopsReconnect() {
        val (c, fake, _) = controller(FakeSsh())
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        c.close()
        assertEquals(ConnStatus.CLOSED, c.status)

        fake.callbacks.onClosed(null)
        assertEquals(ConnStatus.CLOSED, c.status)
    }

    @Test
    fun staleSessionFactoryCannotOverwriteReconnectAfterClose() {
        val factoryEntered = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val factoryCalls = AtomicInteger()
        val first = FakeSsh()
        val second = FakeSsh()
        val c =
            TerminalController(host(startup = "echo ready"), "pw", null, repo(), false) { _, callbacks ->
                when (factoryCalls.getAndIncrement()) {
                    0 -> {
                        factoryEntered.countDown()
                        releaseFactory.await(5, TimeUnit.SECONDS)
                        first.callbacks = callbacks
                        first
                    }
                    else -> {
                        second.callbacks = callbacks
                        second
                    }
                }
            }

        c.connect(80, 24)
        assertTrue(factoryEntered.await(5, TimeUnit.SECONDS))
        c.close()
        c.reconnect()
        awaitStatus(c, ConnStatus.CONNECTED)

        releaseFactory.countDown()
        runBlocking {
            withTimeout(5_000) {
                while (!first.closed) delay(10)
            }
        }

        assertTrue(c.session === second)
        assertTrue(first.sent.isEmpty(), "旧连接不应在新会话建立后发送启动命令")
        c.destroy()
    }

    @Test
    fun destroyDropsFurtherOutput() {
        val (c, fake, _) = controller(FakeSsh())
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        val frameBefore = c.frame

        c.destroy()
        runBlocking { fake.callbacks.onOutput("late".encodeToByteArray()) }
        scheduler.advanceUntilIdle()

        assertEquals(frameBefore, c.frame)
    }

    // ---------- Herdr 会话启动类型 ----------

    @Test
    fun herdrProbeFailureGuidesInstall() {
        // 全部候选 runCommand 返回 null → 远端无 herdr：保留 SSH 连接进入「待安装」
        // （banner 引导安装），不报错、不降级、不重连（SSH + Herdr 会话）
        val (c, f) = herdrController(FakeSsh())
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        assertTrue(c.herdrNeedsInstall, "应进入引导安装状态")
        assertTrue(!f.closed, "SSH 引导通道应保留（安装脚本在它上面执行）")
        c.destroy()
    }

    @Test
    fun installHerdrReProbesAndInjectsCommand() {
        // 首次探测无 herdr → 引导安装；安装脚本执行后重新探测成功 → SSH 模式直接
        // 向 shell 注入 herdr 命令（非 exec 通道：herdr 是 shell 子进程，退出回 shell）
        var installed = false
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    when {
                        cmd.contains("--version") -> if (installed) versionOutput else null
                        else -> null
                    }
                },
                execFactory = { cmd ->
                    // 安装脚本经 startExec 流式执行（不经过 commandHandler）：这里模拟安装成功
                    if (cmd.contains("install.sh")) installed = true
                    FakeExec(eof = true)
                },
            )
        val (c, f) = herdrController(fake)
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        assertTrue(c.herdrNeedsInstall)

        c.installHerdr()
        // 安装成功后：退出待安装态，经 shell 注入 herdr（延迟 + 清屏前缀，
        // 防 Ubuntu MOTD 迟到输出顶掉 herdr 画面）
        runBlocking { withTimeout(5_000) { while (!(!c.herdrInstalling && !c.herdrNeedsInstall)) delay(10) } }

        assertTrue(!c.herdrNeedsInstall, "安装成功应退出待安装状态")
        assertTrue(!c.herdrInstalling)
        assertTrue(f.execCommands.any { it.contains("install.sh") }, "应执行安装脚本")
        // 注入带 1.5s 延迟：轮询等待（scheduler 推进虚拟时间），断言清屏前缀 + 二进制路径
        runBlocking {
            withTimeout(5_000) {
                while (f.sent.none {
                        it.decodeToString().contains(
                            "printf",
                        ) &&
                            it.decodeToString().contains("herdr")
                    }
                ) {
                    delay(10)
                    scheduler.advanceUntilIdle()
                }
            }
        }
        val injected =
            f.sent
                .first { it.decodeToString().contains("printf") && it.decodeToString().contains("herdr") }
                .decodeToString()
        assertTrue(injected.contains("\\0033[2J"), "注入应先清屏（含 scrollback），实际: $injected")
        assertTrue(injected.endsWith("'herdr'\n") || injected.endsWith("herdr\n"), "注入应以 herdr 启动命令结尾，实际: $injected")
        c.destroy()
    }

    @Test
    fun parseInstallPathExtractsFromLog() {
        // install.sh 打印 "installed herdr to /path/herdr"（含颜色码前缀与多行日志）
        assertEquals(
            "/home/user/.local/bin/herdr",
            parseInstallPath("  > installed herdr to /home/user/.local/bin/herdr\n"),
        )
        assertEquals("/opt/herdr", parseInstallPath("downloading...\ninstalled herdr to /opt/herdr\n  > ready"))
        assertNull(parseInstallPath("download failed"))
        assertNull(parseInstallPath(""))
    }

    @Test
    fun shSingleQuoteEscapesForSudoPipe() {
        // 普通密码：原样包单引号
        assertEquals("'abc'", shSingleQuote("abc"))
        // 含单引号：拆段转义 `'` → `'\''`，shell 拼接后还原原密码
        assertEquals("'a'\\''b'", shSingleQuote("a'b"))
        assertEquals("'a'\\''b'\\''c'", shSingleQuote("a'b'c"))
        // 含 shell 敏感字符：单引号内全部安全，无需额外转义
        assertEquals("'a\$b c\\d\"e'", shSingleQuote("a\$b c\\d\"e"))
        // 空密码
        assertEquals("''", shSingleQuote(""))
    }

    @Test
    fun herdrLaunchDoesNotDependOnClearCommandSuccess() {
        val command = herdrShellLaunchCommand("/home/user/.local/bin/herdr")

        assertTrue(command.contains("printf"))
        assertTrue(command.contains("2>/dev/null;"), "清屏失败应静默并继续启动 Herdr: $command")
        assertFalse(command.contains("&&"), "Herdr 启动不得依赖 printf 成功: $command")
        assertTrue(command.endsWith("'/home/user/.local/bin/herdr'\n"))
    }

    @Test
    fun herdrUnexpectedCloseReconnectsAndLaunchesHerdrAgain() {
        val first = FakeSsh(commandHandler = { cmd -> if (cmd.contains("--version")) versionOutput else null })
        val second = FakeSsh(commandHandler = { cmd -> if (cmd.contains("--version")) versionOutput else null })
        val factoryCalls = AtomicInteger()
        val c =
            TerminalController(
                host = host(),
                password = "pw",
                privateKeyPem = null,
                repository = repo(),
                autoReconnect = true,
                launchMode = TerminalLaunchMode.HERDR,
            ) { _, callbacks ->
                val session = if (factoryCalls.getAndIncrement() == 0) first else second
                session.callbacks = callbacks
                session
            }

        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        awaitHerdrLaunch(first, "herdr")

        first.callbacks.onClosed("lost")
        assertEquals(ConnStatus.CONNECTING, c.status)
        awaitHerdrLaunch(second, "herdr")

        assertEquals(ConnStatus.CONNECTED, c.status)
        assertTrue(herdrLaunchIn(second, "herdr")?.contains("2>/dev/null;") == true)
        c.destroy()
    }

    @Test
    fun herdrMoshMissingShowsInstallGuide() {
        // Mosh + Herdr 会话：herdr 在但 mosh-server 未装 → mosh 引导安装卡片（非静默
        // 降级——装上 mosh 才有漫游能力）；状态必须置 CONNECTED（回归：此前
        // 状态停在 CONNECTING，banner 常驻「连接中…」）
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    when {
                        cmd.contains("--version") -> versionOutput
                        else -> "mosh: command not found"
                    }
                },
                execFactory = { FakeExec() },
            )
        val (c, f) = herdrMoshController(fake)
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        assertTrue(c.moshNeedsInstall, "应进入 mosh 引导安装状态")
        assertTrue(!f.closed, "SSH 引导通道应保留（安装在其上执行）")
        c.destroy()
    }

    @Test
    fun herdrDegradedInjectsShellCommand() {
        // 已降级条目（moshDegradedToSsh）+ Herdr 会话：直走 SSH shell 并注入
        // herdr 命令（herdr 是 shell 子进程，退出后回到 shell）
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    if (cmd.contains("--version")) versionOutput else null
                },
                execFactory = { null },
            )
        val (c, f) = herdrMoshController(fake)
        c.moshDegradedToSsh = true
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        awaitHerdrLaunch(f, "herdr")

        val injected = herdrLaunchIn(f, "herdr")
        assertTrue(injected != null, "应经 shell 注入 herdr 命令")
        assertTrue(injected!!.contains("\\0033[2J"), "注入应先清屏")
        c.destroy()
    }

    @Test
    fun herdrProbeUsesFullPathCandidates() {
        // 裸 herdr 不在 PATH、全路径命中：探测记录候选顺序，命中路径贯穿注入命令
        val probed = mutableListOf<String>()
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    if (cmd.contains("--version")) {
                        probed += cmd
                        if (cmd.startsWith("/usr/local/bin/herdr")) versionOutput else null
                    } else {
                        null
                    }
                },
                execFactory = { FakeExec() },
            )
        val (c, f) = herdrController(fake)
        c.moshDegradedToSsh = true // 降级条目直走 SSH shell（跳过 mosh 引导）
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        // 探测按候选顺序（HerdrProbe 固定候选为裸命令）：herdr →
        // \$HOME/.local/bin/herdr → /usr/local/bin/herdr（命中）；注入为命中路径
        assertEquals(3, probed.size)
        assertTrue(probed[0].startsWith("herdr "))
        assertTrue(probed[2].startsWith("/usr/local/bin/herdr "))
        // 命中路径贯穿注入（非裸 herdr）；注入带 1.5s 延迟，需轮询等待
        awaitHerdrLaunch(f, "/usr/local/bin/herdr")
        assertTrue(
            herdrLaunchIn(f, "/usr/local/bin/herdr") != null,
            "应注入命中的全路径，实际: ${f.sent.map { it.decodeToString() }}",
        )
        c.destroy()
    }

    @Test
    fun herdrProbeResolvesHomeCandidateToAbsolutePath() {
        // 真机踩坑（远端 Linux 服务器）：sshd 非交互 exec PATH 不含 ~/.local/bin →
        // 裸 herdr 探测失败、$HOME 候选命中（经远端 shell 展开）；但下游
        // mosh 引导 `-- '<bin>'` 单引号不展开、mosh-server 子进程直接 execvp
        // 不过 shell，字面 $HOME 报
        // `execvp: $HOME/.local/bin/herdr: No such file or directory`。
        // 断言：命中后解析成绝对路径（echo $HOME），注入拿到绝对路径
        val commands = mutableListOf<String>()
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    commands += cmd
                    when (cmd) {
                        "herdr --version" -> null
                        "\$HOME/.local/bin/herdr --version" -> versionOutput
                        "echo \$HOME" -> "/root"
                        else -> null
                    }
                },
                execFactory = { FakeExec() },
            )
        val (c, f) = herdrController(fake)
        c.moshDegradedToSsh = true // 降级条目直走 SSH shell（跳过 mosh 引导）
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        assertTrue(commands.contains("echo \$HOME"), "命中 \$HOME 候选后应解析绝对路径")
        awaitHerdrLaunch(f, "/root/.local/bin/herdr")
        val injected = herdrLaunchIn(f, "/root/.local/bin/herdr")
        assertTrue(
            injected != null,
            "应注入解析后的绝对路径，实际: ${f.sent.map { it.decodeToString() }}",
        )
        c.destroy()
    }

    @Test
    fun herdrMoshBootstrapUsesResolvedAbsolutePath() {
        // mosh 引导命令必须带解析后的绝对路径：mosh-server 对 `--` 后参数直接
        // execvp（不过 shell），字面 $HOME 必失败（见上）。Main 换 Unconfined：
        // doConnectMosh 在引导解析后经 withContext(Main) 做主题准备，测试默认
        // 的 StandardTestDispatcher 不会自跑，会把连接协程挂死在那
        val bootstraps = mutableListOf<String>()
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    when {
                        cmd.contains("mosh-server new") -> {
                            bootstraps += cmd
                            // key 必须 22 字符规范 base64：客户端构造会校验，
                            // 非法 key 抛异常走 ERROR 分支到不了本断言
                            "MOSH CONNECT 60000 AAAAAAAAAAAAAAAAAAAAAA"
                        }
                        // exec PATH 无 ~/.local/bin：裸 herdr 失败，$HOME 候选命中
                        cmd == "herdr --version" -> null
                        cmd == "\$HOME/.local/bin/herdr --version" -> versionOutput
                        cmd == "echo \$HOME" -> "/root"
                        else -> null
                    }
                },
                execFactory = { FakeExec() },
            )
        Dispatchers.setMain(Dispatchers.Unconfined)
        val (c, f) = herdrMoshController(fake)
        c.connect(80, 24)
        // 等引导命令发出即断言（不等 UDP 首包确认：那是 5s 超时路径，与本断言无关）
        runBlocking { withTimeout(5_000) { while (bootstraps.isEmpty()) delay(10) } }
        assertTrue(
            bootstraps[0].contains("-- ${shSingleQuote("/root/.local/bin/herdr")}"),
            "mosh 引导必须是解析后的绝对路径（非字面 \$HOME）: ${bootstraps[0]}",
        )
        assertTrue(
            bootstraps[0].contains("mosh-server new -s"),
            "mosh 引导必须绑定入站 SSH 使用的本地地址: ${bootstraps[0]}",
        )
        c.destroy()
    }

    @Test
    fun moshUdpTimeoutCleansOnlyItsDetachedServer() {
        val commands = mutableListOf<String>()
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    commands += cmd
                    when {
                        cmd.contains("mosh-server new") ->
                            "MOSH CONNECT 60998 AAAAAAAAAAAAAAAAAAAAAA\n" +
                                "[mosh-server detached, pid = 4242]"
                        cmd.contains("MOSH_PID=4242") -> "MOSH_CLEANUP_OK"
                        else -> null
                    }
                },
                execFactory = { FakeExec() },
            )
        Dispatchers.setMain(Dispatchers.Unconfined)
        val r = repo()
        val host =
            host().copy(
                hostname = "203.0.113.1",
                connectionMode = ConnectionMode.MOSH,
            )
        val c =
            TerminalController(host, "pw", null, r, false) { _, cb ->
                fake.callbacks = cb
                fake
            }

        c.connect(80, 24)
        runBlocking {
            withTimeout(10_000) {
                while (!c.moshDegradedToSsh) delay(10)
            }
        }

        val cleanup = commands.single { it.contains("MOSH_PID=4242") }
        assertTrue(cleanup.contains("ps -p \"\$MOSH_PID\" -o comm="), cleanup)
        assertTrue(cleanup.contains("kill -USR1 \"\$MOSH_PID\""), cleanup)
        assertTrue(!cleanup.contains("pkill"), cleanup)
        c.destroy()
    }

    @Test
    fun herdrInstallMoshReGuidesWithHerdrArg() {
        // Mosh + Herdr 会话 + mosh 未装 → 引导安装；安装完成后重新引导必须带
        // -- 'herdr'（mosh 会话直接跑 herdr）。此处模拟装后 PATH 未刷新仍
        // not found → 回到引导卡片，但引导命令必须已带上 herdr 参数
        var installed = false
        val bootstraps = mutableListOf<String>()
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    when {
                        cmd.contains("mosh-server new") -> {
                            bootstraps += cmd
                            "mosh: command not found"
                        }
                        cmd.contains("command -v mosh-server") -> if (installed) "/usr/bin/mosh-server" else null
                        cmd.contains("os-release") -> "ID=ubuntu"
                        cmd.contains("id -u") -> "0"
                        cmd.contains("--version") -> versionOutput
                        else -> null
                    }
                },
                execFactory = { cmd ->
                    if (cmd.contains("apt-get install -y mosh")) installed = true
                    FakeExec(eof = true)
                },
            )
        val (c, f) = herdrMoshController(fake)
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        assertTrue(c.moshNeedsInstall)

        c.installMosh()
        // 终态：安装完成 + 重引导仍 not found → 回到引导卡片（已带 herdr 参数）
        runBlocking {
            withTimeout(5_000) { while (!(!c.moshInstalling && c.moshNeedsInstall && bootstraps.size >= 2)) delay(10) }
        }

        assertEquals(2, bootstraps.size, "安装后应重新引导，实际: $bootstraps")
        assertTrue(bootstraps[1].contains("mosh-server new"), "引导命令: ${bootstraps[1]}")
        assertTrue(bootstraps[1].contains("-- ${shSingleQuote("herdr")}"), "Herdr 会话引导应带 -- herdr: ${bootstraps[1]}")
        c.destroy()
    }

    @Test
    fun herdrDegradeButtonInjectsHerdrAndSticksForReconnect() {
        // Mosh + Herdr 会话 + mosh 未装 → 卡片「降级 SSH」= 注入 herdr 命令；
        // 用户明确选择后置 sticky 标记，断链重连直走 SSH shell（仍注入 herdr），
        // 不再引导 mosh
        var bootstrapCount = 0
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    when {
                        cmd.contains("mosh-server new") -> {
                            bootstrapCount++
                            "mosh: command not found"
                        }
                        cmd.contains("--version") -> versionOutput
                        else -> null
                    }
                },
                execFactory = { FakeExec() },
            )
        val (c, f) = herdrMoshController(fake, autoReconnect = true)
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        assertTrue(c.moshNeedsInstall)

        // 用户点「降级 SSH」：注入 herdr（探到的裸命令）
        c.degradeMoshToSsh()
        awaitHerdrLaunch(f, "herdr")
        assertTrue(herdrLaunchIn(f, "herdr") != null, "降级应注入 herdr 命令，实际: ${f.sent.map { it.decodeToString() }}")
        assertTrue(c.moshDegradedToSsh, "降级应置 sticky 标记")

        // 断链 → 自动重连 → 直走 SSH shell 注入 herdr（无 mosh 引导）
        fake.closed = true
        fake.callbacks.onClosed("lost")
        awaitStatus(c, ConnStatus.CONNECTING)
        awaitStatus(c, ConnStatus.CONNECTED)
        // 第二次注入带 1.5s 延迟：轮询等到计数为 2 再断言
        runBlocking {
            withTimeout(5_000) {
                while (f.sent.count {
                        it.decodeToString().contains(
                            "printf",
                        ) &&
                            it.decodeToString().contains("herdr")
                    } <
                    2
                ) {
                    delay(10)
                    scheduler.advanceUntilIdle()
                }
            }
        }

        assertEquals(1, bootstrapCount, "重连不应再次引导 mosh-server（首次引导除外）")
        assertEquals(
            2,
            f.sent.count { it.decodeToString().contains("printf") && it.decodeToString().contains("herdr") },
            "重连后应再次注入 herdr（共 2 次）",
        )
        c.destroy()
    }

    @Test
    fun moshDegradedReconnectUsesPlainShell() {
        // MOSH 模式同样遵守 sticky 降级：重连不再引导 mosh-server，直接 SSH shell
        var bootstrapCount = 0
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    if (cmd.contains("mosh-server new")) {
                        bootstrapCount++
                        "MOSH CONNECT 60000 key"
                    } else {
                        null
                    }
                },
            )
        val (c, _) = moshController(fake)
        c.moshDegradedToSsh = true
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        assertEquals(0, bootstrapCount, "降级过的会话不应再引导 mosh-server")
        assertTrue(c.moshSession == null, "不应创建 mosh 会话")
        c.destroy()
    }

    // ---------- Mosh 引导安装 ----------

    @Test
    fun moshMissingGuidesInstall() {
        // Mosh 模式：mosh-server 缺失（not found）→ 保留 SSH 连接进入「待安装」
        // （引导卡片：安装或降级 SSH），不直接降级
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    when {
                        cmd.contains("mosh-server new") -> "mosh: command not found"
                        cmd.contains("os-release") -> "ID=ubuntu"
                        else -> null
                    }
                },
            )
        val (c, f) = moshController(fake)
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)

        assertTrue(c.moshNeedsInstall, "应进入引导安装状态")
        assertTrue(!f.closed, "SSH 引导通道应保留（安装/降级都靠它）")
        c.destroy()
    }

    @Test
    fun installMoshRunsPackageManagerAndReGuides() {
        // 免密 sudo：安装命令（sudo -n apt-get…）执行 → command -v 验证通过 →
        // 重新引导仍缺（模拟装后 PATH 未刷新）→ 回到引导卡片（可重试/降级）
        var installed = false
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    when {
                        // bootstrap 命令串也含 os-release：mosh-server 分支必须在最前
                        cmd.contains("mosh-server new") -> "mosh: command not found"
                        cmd.contains("command -v mosh-server") ->
                            if (installed) "/usr/bin/mosh-server" else null
                        cmd.contains("os-release") -> "ID=ubuntu"
                        cmd.contains("id -u") -> "1000"
                        cmd.contains("command -v sudo") -> "/usr/bin/sudo"
                        cmd.contains("sudo -n true") -> "SUDO_OK"
                        else -> null
                    }
                },
                execFactory = { cmd ->
                    if (cmd.contains("apt-get install -y mosh")) installed = true
                    FakeExec(eof = true)
                },
            )
        val (c, f) = moshController(fake)
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        assertTrue(c.moshNeedsInstall)

        c.installMosh()
        // 等组合终态而非仅 !moshInstalling：安装完会重引导（失败才回置
        // moshNeedsInstall），单等标志会抢在重引导完成前断言（flaky 根因）
        runBlocking { withTimeout(5_000) { while (!(!c.moshInstalling && c.moshNeedsInstall)) delay(10) } }

        assertTrue(installed, "应执行包管理器安装命令")
        assertTrue(f.execCommands.any { it.contains("sudo -n apt-get") }, "非 root 免密 sudo 前缀")
        assertTrue(c.moshNeedsInstall, "重引导仍缺 → 回到引导卡片（可重试/降级）")
        c.destroy()
    }

    @Test
    fun installMoshWithSudoPasswordFeedsStdin() {
        // 需要 sudo 密码：首次点击无密码 → 卡片提示输入；输入后安装命令走
        // `sudo -S` 且密码经 exec stdin 写入（不进命令字符串）
        var passwordSeen = ""
        val fake =
            FakeSsh(
                commandHandler = { cmd ->
                    when {
                        cmd.contains("mosh-server new") -> "mosh: command not found"
                        cmd.contains("command -v mosh-server") -> "/usr/bin/mosh-server"
                        cmd.contains("os-release") -> "ID=debian"
                        cmd.contains("id -u") -> "1000"
                        cmd.contains("command -v sudo") -> "/usr/bin/sudo"
                        cmd.contains("sudo -n true") -> "sudo: a password is required"
                        else -> null
                    }
                },
                execFactory = { cmd ->
                    if (cmd.contains("sudo -S")) {
                        FakeExec(onWrite = { passwordSeen = it.decodeToString() }, eof = true)
                    } else {
                        FakeExec(eof = true)
                    }
                },
            )
        val (c, f) = moshController(fake)
        c.connect(80, 24)
        awaitStatus(c, ConnStatus.CONNECTED)
        assertTrue(c.moshNeedsInstall)

        // 首次点击（无密码）：探测发现需要 sudo 密码 → 卡片提示输入（终态 =
        // !moshInstalling && moshNeedsSudoPassword）
        c.installMosh()
        runBlocking { withTimeout(5_000) { while (!(!c.moshInstalling && c.moshNeedsSudoPassword)) delay(10) } }
        assertTrue(c.moshNeedsSudoPassword, "应提示输入 sudo 密码")
        assertTrue(!f.execCommands.any { it.contains("sudo -S") }, "无密码时不应执行安装")

        // 输入密码后重试：sudo -S 经 exec stdin 收密码（终态 = 安装全链路结束）
        c.installMosh("p@ss'w0rd")
        runBlocking { withTimeout(5_000) { while (!(!c.moshInstalling && !c.moshNeedsSudoPassword)) delay(10) } }

        assertTrue(f.execCommands.any { it.contains("sudo -S -p '' sh -c") }, "应走 sudo -S 非交互")
        assertEquals("p@ss'w0rd\n", passwordSeen, "密码经 stdin 送达，不进命令字符串")
        assertTrue(f.execCommands.none { it.contains("p@ss") }, "命令串不含密码明文")
        assertTrue(!c.moshNeedsSudoPassword, "安装成功应退出密码输入态")
        c.destroy()
    }

    @Test
    fun networkChangeInterruptsStalledConnectingAndReconnects() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        var firstClosed = false
        val firstSession =
            object : SshSession {
                override fun connectAndStart(
                    columns: Int,
                    rows: Int,
                ): SessionInfo {
                    firstEntered.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                    throw RuntimeException("aborted by network change")
                }

                override fun resize(
                    columns: Int,
                    rows: Int,
                    widthPx: Int,
                    heightPx: Int,
                ) = Unit

                override fun sendData(data: ByteArray) = Unit

                override fun connectAndRun(
                    command: String,
                    timeoutMs: Long,
                ): CommandResult = throw UnsupportedOperationException()

                override fun runCommandDetailed(
                    command: String,
                    timeoutMs: Long,
                ): CommandOutput? = null

                override fun startExec(
                    command: String,
                    columns: Int,
                    rows: Int,
                ): SshExecChannel? = null

                override fun close() {
                    firstClosed = true
                    releaseFirst.countDown()
                }

                override fun isActive(): Boolean = !firstClosed
            }
        val secondSession = FakeSsh()
        val calls = AtomicInteger(0)
        val c =
            TerminalController(host(), "pw", null, repo(), autoReconnect = true) { _, cb ->
                if (calls.incrementAndGet() == 1) {
                    firstSession
                } else {
                    secondSession.callbacks = cb
                    secondSession
                }
            }

        c.connect(80, 24)
        assertTrue(firstEntered.await(3, TimeUnit.SECONDS), "首次建连应进入阻塞态")
        assertEquals(ConnStatus.CONNECTING, c.status)

        // 模拟在卡死建连途中切换网络：应立刻中断旧连接并按新网络重连成功
        c.onNetworkChanged(NetworkChangeKind.DEFAULT_NETWORK_CHANGED)
        awaitStatus(c, ConnStatus.CONNECTED)

        assertTrue(firstClosed, "旧建连会话应被立即关闭打断")
        assertEquals(2, calls.get(), "网络切换后应发起新连接")
        assertTrue(c.session === secondSession)
        c.destroy()
    }

    private class ReadOnlySsh(
        val callbacks: SshCallbacks,
    ) : SshSession by FakeSsh() {
        val closed = CompletableDeferred<Unit>()

        override fun connectAuthOnly() = SessionInfo("SSH-2.0-fake", null, "kex")

        // sshj 的 isActive() 要求 shell 已打开；只读通道没有 shell。
        override fun isActive() = false

        override fun close() {
            closed.complete(Unit)
        }
    }

    @Test
    fun workspaceKeepsOtherHostsWhenOneBecomesATerminalOrChanges() =
        runBlocking {
            val saved = HerdrCoreManager.sessionFactory
            val workspace = WorkspaceState(this)
            val studio = host()
            val nas = studio.copy(id = "nas", hostname = "nas.local")
            val hosts = listOf(studio, nas)
            val repo = repo()
            HerdrCoreManager.sessionFactory = { _, cb -> ReadOnlySsh(cb) }
            try {
                hosts.forEach { workspace.connect(it, repo, { null }, { true }) }
                val first = workspace.control(studio) as ReadOnlySsh
                val second = workspace.control(nas) as ReadOnlySsh
                val rows = listOf(HerdrTerminalItem("t1", "zsh", "/tmp", "live", "a / one"))
                workspace.update(studio, first, rows)
                val snapshot = WorkspaceSnapshot()
                workspace.snapshots[nas.id] = snapshot
                workspace.reconcile(hosts, emptyList())
                assertTrue(first === workspace.source(studio, emptyList()))
                assertTrue(second === workspace.source(nas, emptyList()))
                workspace.reconcile(hosts, listOf(studio))
                assertNull(workspace.control(studio))
                assertEquals(rows, workspace.snapshots[studio.id]?.items)
                assertEquals(0L, workspace.refreshIn(studio, first))
                withTimeout(3_000) { first.closed.await() }
                val renamed = nas.copy(name = "Home", lastConnectedAt = 1)
                workspace.reconcile(listOf(studio, renamed), listOf(studio))
                assertTrue(second === workspace.source(renamed, emptyList()))
                assertTrue(snapshot === workspace.snapshots[nas.id])
                assertFalse(second.closed.isCompleted)

                val moved = nas.copy(port = 2222)
                assertNull(workspace.control(moved))
                workspace.reconcile(listOf(studio, moved), listOf(studio))
                assertNull(workspace.control(nas))
                withTimeout(3_000) { second.closed.await() }
            } finally {
                workspace.dispose()
                HerdrCoreManager.sessionFactory = saved
            }
        }

    @Test
    fun workspaceIgnoresStaleDisconnectAndHandlesRemoteClose() =
        runBlocking {
            val saved = HerdrCoreManager.sessionFactory
            val workspace = WorkspaceState(this)
            val a = host()
            val b = a.copy(id = "b")
            val repo = repo()
            HerdrCoreManager.sessionFactory = { _, cb -> ReadOnlySsh(cb) }
            try {
                workspace.connect(a, repo, { null }, { true })
                workspace.connect(b, repo, { null }, { true })
                val old = workspace.control(a) as ReadOnlySsh
                val other = workspace.control(b) as ReadOnlySsh
                workspace.release(a.id)
                workspace.connect(a, repo, { null }, { true })
                val current = workspace.control(a) as ReadOnlySsh
                old.callbacks.onClosed(null)
                yield()
                assertTrue(current === workspace.control(a))
                current.callbacks.onClosed(null)
                yield()
                assertNull(workspace.control(a))
                assertTrue(workspace.snapshots[a.id]?.failure != null)
                assertTrue(other === workspace.control(b))
                workspace.dispose()
                withTimeout(3_000) { other.closed.await() }
            } finally {
                workspace.dispose()
                HerdrCoreManager.sessionFactory = saved
            }
        }

    @Test
    fun workspaceDisconnectDuringAuthenticationDoesNotResurrectConnection() =
        runBlocking {
            val saved = HerdrCoreManager.sessionFactory
            val workspace = WorkspaceState(this)
            val started = CompletableDeferred<ReadOnlySsh>()
            val proceed = CountDownLatch(1)
            val host = host()
            HerdrCoreManager.sessionFactory = { _, cb ->
                ReadOnlySsh(cb).also {
                    started.complete(it)
                    check(proceed.await(5, TimeUnit.SECONDS))
                }
            }
            try {
                val connecting = launch { workspace.connect(host, repo(), { null }, { true }) }
                val opened = withTimeout(3_000) { started.await() }
                workspace.release(host.id)
                proceed.countDown()
                connecting.join()
                assertTrue(opened.closed.isCompleted)
                assertNull(workspace.control(host))
                assertNull(workspace.snapshots[host.id])
                assertNull(workspace.connecting)
            } finally {
                proceed.countDown()
                workspace.dispose()
                HerdrCoreManager.sessionFactory = saved
            }
        }

    @Test
    fun herdrCoreManagerInvalidateAllClosesCachedSessionAndForcesReconnect() {
        val origFactory = HerdrCoreManager.sessionFactory
        val created = mutableListOf<FakeSsh>()
        val hcJson = """{"terminals":[{"address":"t1","agent":"pi","cwd":"/tmp","state":"live","where":"w / 1"}]}"""
        HerdrCoreManager.sessionFactory = { _, cb ->
            val s =
                object : SshSession {
                    val delegate = FakeSsh(commandHandler = { hcJson }).also { it.callbacks = cb }

                    override fun connectAndStart(
                        columns: Int,
                        rows: Int,
                    ): SessionInfo = delegate.connectAndStart(columns, rows)

                    override fun connectAuthOnly(): SessionInfo = SessionInfo("SSH-2.0-fake", HostKeyInfo("ssh-ed25519", "SHA256:test", "md5"), "kex")

                    override fun resize(
                        columns: Int,
                        rows: Int,
                        widthPx: Int,
                        heightPx: Int,
                    ) = Unit

                    override fun sendData(data: ByteArray) = Unit

                    override fun connectAndRun(
                        command: String,
                        timeoutMs: Long,
                    ): CommandResult = throw UnsupportedOperationException()

                    override fun runCommandDetailed(
                        command: String,
                        timeoutMs: Long,
                    ): CommandOutput? = delegate.runCommandDetailed(command, timeoutMs)

                    override fun startExec(
                        command: String,
                        columns: Int,
                        rows: Int,
                    ): SshExecChannel? = null

                    override fun close() = delegate.close()

                    override fun isActive(): Boolean = delegate.isActive()
                }
            created += s.delegate
            s
        }

        try {
            val h = host()
            val r = repo()
            runBlocking {
                HerdrCoreManager.invalidateAllNow()
                val first = HerdrCoreManager.listTerminals(h, r).getOrThrow()
                val second = HerdrCoreManager.listTerminals(h, r).getOrThrow()
                assertEquals(1, first.size)
                assertEquals(1, second.size)
                assertEquals(1, created.size, "同一网络下应复用常驻会话")
                assertFalse(created[0].closed)

                HerdrCoreManager.invalidateAllNow()
                assertTrue(created[0].closed, "invalidateAllNow 应关闭旧常驻会话")

                val third = HerdrCoreManager.listTerminals(h, r).getOrThrow()
                assertEquals(1, third.size)
                assertEquals(2, created.size, "清理后下次请求应建立全新会话")
                HerdrCoreManager.invalidateAllNow()
            }
        } finally {
            HerdrCoreManager.sessionFactory = origFactory
        }
    }

    @Test
    fun herdrCoreManagerReusesActiveSessionWithoutOpeningAuthOnlyConnection() {
        val origFactory = HerdrCoreManager.sessionFactory
        val authOnlyCreations = AtomicInteger(0)
        val hcJson = """{"terminals":[{"address":"t9","agent":"codex","cwd":"/work","state":"live","where":"proj / 1"}]}"""
        HerdrCoreManager.sessionFactory = { _, _ ->
            authOnlyCreations.incrementAndGet()
            error("已有活跃终端会话时不应另起 auth-only 连接")
        }

        try {
            val active = FakeSsh(commandHandler = { hcJson })
            val result =
                runBlocking {
                    HerdrCoreManager.invalidateAllNow()
                    HerdrCoreManager.listTerminals(host(), repo(), activeSession = active).getOrThrow()
                }
            assertEquals(1, result.size)
            assertEquals("t9", result[0].address)
            assertEquals(0, authOnlyCreations.get(), "复用活跃连接时不应触发独立 SSH 握手")
        } finally {
            HerdrCoreManager.sessionFactory = origFactory
        }
    }

    @Test
    fun herdrCoreManagerForwardsPassphrasePromptWhenOpeningFallbackSession() {
        val origFactory = HerdrCoreManager.sessionFactory
        val hcJson = """{"terminals":[{"address":"t10","agent":"pi","cwd":"/work","state":"live","where":"proj / 2"}]}"""
        val promptedMethods = mutableListOf<SshAuthMethod>()
        HerdrCoreManager.sessionFactory = { _, cb ->
            object : SshSession {
                val delegate = FakeSsh(commandHandler = { hcJson }).also { it.callbacks = cb }

                override fun connectAndStart(
                    columns: Int,
                    rows: Int,
                ): SessionInfo = delegate.connectAndStart(columns, rows)

                override fun connectAuthOnly(): SessionInfo? {
                    val answer =
                        runBlocking {
                            cb.onPrompt(
                                AuthPrompt(
                                    method = SshAuthMethod.PASSPHRASE,
                                    name = "私钥口令",
                                    instruction = "请输入口令",
                                    prompts = listOf(PromptField("Passphrase", echo = false)),
                                ),
                            )
                        }?.firstOrNull()
                    if (answer != "my-passphrase") return null
                    return SessionInfo("SSH-2.0-fake", HostKeyInfo("ssh-ed25519", "SHA256:test", "md5"), "kex")
                }

                override fun resize(
                    columns: Int,
                    rows: Int,
                    widthPx: Int,
                    heightPx: Int,
                ) = Unit

                override fun sendData(data: ByteArray) = Unit

                override fun connectAndRun(
                    command: String,
                    timeoutMs: Long,
                ): CommandResult = throw UnsupportedOperationException()

                override fun runCommandDetailed(
                    command: String,
                    timeoutMs: Long,
                ): CommandOutput? = delegate.runCommandDetailed(command, timeoutMs)

                override fun startExec(
                    command: String,
                    columns: Int,
                    rows: Int,
                ): SshExecChannel? = null

                override fun close() = delegate.close()

                override fun isActive(): Boolean = delegate.isActive()
            }
        }

        try {
            val h = host()
            val r = repo()
            runBlocking {
                HerdrCoreManager.invalidateAllNow()
                // 无 onAuthPrompt 时加密私钥失败（复现 Issue #4 原行为）
                val withoutPrompt = HerdrCoreManager.listTerminals(h, r)
                assertTrue(withoutPrompt.isFailure)

                // 透传 onAuthPrompt 后，输入正确口令可认证成功并返回列表
                val withPrompt =
                    HerdrCoreManager
                        .listTerminals(
                            host = h,
                            repository = r,
                            onAuthPrompt = { prompt ->
                                promptedMethods += prompt.method
                                listOf("my-passphrase")
                            },
                        ).getOrThrow()
                assertEquals(listOf(SshAuthMethod.PASSPHRASE), promptedMethods)
                assertEquals(1, withPrompt.size)
                assertEquals("t10", withPrompt[0].address)
                HerdrCoreManager.invalidateAllNow()
            }
        } finally {
            HerdrCoreManager.sessionFactory = origFactory
        }
    }

    @Test
    fun herdrAppModeLaunchesSwitcherAndSwitchesInPlaceWithoutNewSession() {
        val repo = repo()
        val fakes = mutableListOf<FakeSsh>()
        val installedScripts = mutableListOf<String>()
        val controller =
            TerminalController(
                host = host(),
                password = "pw",
                privateKeyPem = null,
                repository = repo,
                autoReconnect = false,
                launchMode = TerminalLaunchMode.HERDR_APP,
            ) { _, cb ->
                FakeSsh(
                    commandHandler = { cmd ->
                        if (cmd.contains("hc-switch.sh")) installedScripts += cmd
                        "HERDR_SCRIPT_OK\n"
                    },
                ).also {
                    it.callbacks = cb
                    fakes += it
                }
            }

        try {
            controller.connect(100, 30)
            awaitStatus(controller, ConnStatus.CONNECTED)
            val firstSsh = fakes.single()
            // 等待静默注入完成（与 herdr 工作台同逻辑）
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (firstSsh.sent.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(20)
            }
            assertEquals(1, installedScripts.size, "应通过带外 exec 通道落盘切换脚本")
            assertEquals(1, firstSsh.sent.size)
            val launchCmd = firstSsh.sent[0].decodeToString()
            assertEquals(" sh ~/.cache/termish/hc-switch.sh ${controller.herdrAppControlToken}\n", launchCmd)
            assertTrue(launchCmd.length < 128, "PTY 注入命令必须远小于 macOS 1024 字节 MAX_CANON")

            // 点同一 pane（SAME）：记录地址但不发 Ctrl+\，零闪烁
            controller.applyHerdrSwitchResult("t2r", HerdrSwitchResult.SAME)
            assertEquals("t2r", controller.herdrAppAddress)
            assertEquals(1, firstSsh.sent.size)

            // 桌面端接管尺寸（106x34 != 100x30）：herdrAppSizeMismatch 置位，点 fit/reattach 发单字节 Ctrl+\ 并重置预期尺寸
            controller.resize(100, 30, 1000, 600)
            controller.syncHerdrAppTerminals(
                listOf(
                    HerdrTerminalItem(
                        address = "t2r",
                        agent = "antigravity",
                        cwd = "/work",
                        state = "live",
                        where = "work / 1",
                        status = "working",
                        cols = 106,
                        rows = 34,
                    ),
                ),
            )
            assertTrue(controller.herdrAppSizeMismatch, "远端 106x34 与本地 100x30 不一致时应标记 sizeMismatch")
            controller.reattachHerdrApp()
            assertFalse(controller.herdrAppSizeMismatch, "reattach 后应乐观复位为本地尺寸")
            assertEquals(2, firstSsh.sent.size)
            assertContentEquals(byteArrayOf(0x1C), firstSsh.sent[1])

            // 切到新 pane（DETACH）：只发单字节 0x1c（Ctrl+\），不灌任何 shell 文本
            controller.applyHerdrSwitchResult("t2s", HerdrSwitchResult.DETACH)
            assertEquals("t2s", controller.herdrAppAddress)
            assertEquals(3, firstSsh.sent.size)
            assertContentEquals(byteArrayOf(0x1C), firstSsh.sent[2])

            // 循环正在等待时切换（QUEUED）：不发多余字节
            controller.applyHerdrSwitchResult("t2t", HerdrSwitchResult.QUEUED)
            assertEquals("t2t", controller.herdrAppAddress)
            assertEquals(3, firstSsh.sent.size)

            // 刚建连保护窗口内收到 RESTART 不重复启动；超过窗口后允许原地重启循环
            controller.applyHerdrSwitchResult("t2v", HerdrSwitchResult.RESTART)
            assertEquals("t2v", controller.herdrAppAddress)
            assertEquals(3, firstSsh.sent.size)
            controller.herdrAppLaunchedAtMs -= TerminalController.HERDR_APP_RESTART_GRACE_MS + 100L
            controller.applyHerdrSwitchResult("t2v", HerdrSwitchResult.RESTART)
            assertEquals(4, firstSsh.sent.size)
            assertEquals(" sh ~/.cache/termish/hc-switch.sh ${controller.herdrAppControlToken} t2v\n", firstSsh.sent[3].decodeToString())

            // 断开重连：复用同一个 controller，旋转控制令牌并直接附着到最近选中的 pane
            val tokenBeforeReconnect = controller.herdrAppControlToken
            controller.close()
            controller.reconnect()
            awaitStatus(controller, ConnStatus.CONNECTED)
            assertEquals(2, fakes.size)
            val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (fakes[1].sent.isEmpty() && System.nanoTime() < deadline2) {
                Thread.sleep(20)
            }
            assertNotEquals(tokenBeforeReconnect, controller.herdrAppControlToken)
            val reconnectCmd = fakes[1].sent.single().decodeToString()
            assertEquals(" sh ~/.cache/termish/hc-switch.sh ${controller.herdrAppControlToken} t2v\n", reconnectCmd)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun herdrSwitcherScriptPassesPosixShSyntaxCheck() {
        val tmp = java.io.File.createTempFile("hc-switch-", ".sh")
        try {
            tmp.writeText(HerdrCoreManager.SWITCHER_SCRIPT_BODY)
            val proc = ProcessBuilder("sh", "-n", tmp.absolutePath).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            assertEquals(0, proc.waitFor(), "POSIX sh -n failed: $out")
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun herdrCoreManagerSwitchTerminalReusesActiveSessionAndParsesMarkers() {
        val origFactory = HerdrCoreManager.sessionFactory
        HerdrCoreManager.sessionFactory = { _, _ -> error("不应另起 auth-only 连接") }
        try {
            val active =
                FakeSsh(
                    commandHandler = { cmd ->
                        when {
                            cmd.contains("'t2r'") -> "HERDR_SWITCH:SAME\n"
                            cmd.contains("'t2s'") -> "HERDR_SWITCH:DETACH\n"
                            else -> "HERDR_SWITCH:QUEUED\n"
                        }
                    },
                )
            runBlocking {
                HerdrCoreManager.invalidateAllNow()
                assertEquals(
                    HerdrSwitchResult.SAME,
                    HerdrCoreManager.switchTerminal(host(), repo(), "tok_a", "t2r", activeSession = active).getOrThrow(),
                )
                assertEquals(
                    HerdrSwitchResult.DETACH,
                    HerdrCoreManager.switchTerminal(host(), repo(), "tok_a", "t2s", activeSession = active).getOrThrow(),
                )
            }
        } finally {
            HerdrCoreManager.sessionFactory = origFactory
        }
    }

    @Test
    fun herdrCoreManagerSpawnAndKillSyncHerdrAppDocumentWithCasRetry() {
        val origFactory = HerdrCoreManager.sessionFactory
        HerdrCoreManager.sessionFactory = { _, _ -> error("不应另起 auth-only 连接") }
        var docVersion = 10L
        var docJson =
            """{"spaces":[{"id":"sp_1","name":"","folder":"/Users/liubing","tabs":[{"id":"tb_1","name":"","root":{"id":"tb_1","type":"row","children":[{"id":"p_1","type":"block","content":{"terminal":"t2v"}}]}}]}]}"""
        var injectedConflictOnce = true
        var setCalls = 0
        var labelCalls = 0
        var labelSentBeforeDocCommit = false
        val liveTerminals = mutableListOf("t2v")

        val active =
            FakeSsh(
                commandHandler = { cmd ->
                    when {
                        cmd.contains("hc run ") -> {
                            liveTerminals += "t2y"
                            """{"address":"t2y","cwd":"/Users/liubing/life-workspace"}"""
                        }
                        cmd.contains("hc kill ") -> {
                            liveTerminals.remove("t2y")
                            ""
                        }
                        cmd.contains("\"method\":\"doc.set\"") -> {
                            setCalls++
                            if (cmd.contains("\"method\":\"terminal.label\"")) {
                                labelSentBeforeDocCommit = true
                            }
                            if (injectedConflictOnce) {
                                injectedConflictOnce = false
                                docVersion++
                                """{"id":1,"jsonrpc":"2.0","error":{"code":-32000,"data":{"kind":"conflict"},"message":"conflict"}}"""
                            } else {
                                // 提取 doc.set 中的 value 字段持久化到假服务端
                                val line = cmd.lineSequence().first { it.contains("\"method\":\"doc.set\"") }
                                val reqObj =
                                    Json
                                        .parseToJsonElement(line)
                                        .let { it as JsonObject }
                                val params = reqObj["params"] as JsonObject
                                docJson = params["value"].toString()
                                docVersion++
                                """{"id":1,"jsonrpc":"2.0","result":{"version":$docVersion}}"""
                            }
                        }
                        cmd.contains("\"method\":\"terminal.label\"") -> {
                            labelCalls++
                            if (!docJson.contains("\"terminal\":\"t2y\"")) {
                                labelSentBeforeDocCommit = true
                            }
                            """{"id":1,"jsonrpc":"2.0","result":{}}"""
                        }
                        cmd.contains("\"method\":\"doc.get\"") -> {
                            val termsJson =
                                liveTerminals.joinToString(",") { addr ->
                                    val tab = if (addr == "t2v") "1" else "tab 2"
                                    """{"address":"$addr","argv":["zsh"],"cwd":"/Users/liubing/life-workspace","foreground":{"cwd":"/Users/liubing/life-workspace","name":"antigravity"},"labels":{"where":"life-workspace / $tab"},"parent":null,"state":"live","status":{"app":"antigravity","state":"done"}}"""
                                }
                            """{"id":1,"jsonrpc":"2.0","result":{"value":$docJson,"version":$docVersion}}""" +
                                "\n" +
                                """{"id":2,"jsonrpc":"2.0","result":{"terminals":[$termsJson]}}"""
                        }
                        else -> ""
                    }
                },
            )

        try {
            runBlocking {
                HerdrCoreManager.invalidateAllNow()
                val afterSpawn =
                    HerdrCoreManager
                        .spawnTerminal(
                            host = host(),
                            repository = repo(),
                            cwd = "/Users/liubing/life-workspace",
                            command = "",
                            spaceName = "life-workspace",
                            tabName = "tab 2",
                            targetSpaceId = "sp_1",
                            activeSession = active,
                        ).getOrThrow()

                assertEquals(2, setCalls, "首次 doc.set 冲突后应自动重读 version 重试成功")
                assertEquals(1, labelCalls, "doc.set 成功后才应发送一次 terminal.label")
                assertFalse(labelSentBeforeDocCommit, "不得在 doc.set 提交成功前发送 terminal.label")
                assertEquals("t2y", afterSpawn.createdAddress)
                assertEquals("t2y", afterSpawn.createdItem?.address)
                assertEquals(listOf("t2v", "t2y"), afterSpawn.terminals.map { it.address })
                assertEquals("sp_1", afterSpawn.terminals[1].spaceId)
                assertTrue(docJson.contains("\"terminal\":\"t2y\""), "新 Tab 必须写入 herdr-app 文档供桌面端展示")

                val afterKill =
                    HerdrCoreManager
                        .killTerminal(
                            host = host(),
                            repository = repo(),
                            address = "t2y",
                            activeSession = active,
                        ).getOrThrow()
                assertEquals(listOf("t2v"), afterKill.map { it.address })
                assertFalse(docJson.contains("\"terminal\":\"t2y\""), "关闭终端后应同步从 herdr-app 文档移除")
            }
        } finally {
            HerdrCoreManager.sessionFactory = origFactory
        }
    }

    @Test
    fun herdrCoreManagerSpawnSurfacesStderrErrorInsteadOfSilentSuccess() {
        val origFactory = HerdrCoreManager.sessionFactory
        HerdrCoreManager.sessionFactory = { _, _ -> error("不应另起 auth-only 连接") }
        val active =
            object : SshSession by FakeSsh() {
                override fun runCommandDetailed(
                    command: String,
                    timeoutMs: Long,
                ): CommandOutput =
                    CommandOutput(
                        stdout = "",
                        stderr = """{"error":{"hint":"check the program name and cwd","kind":"spawn_failed","message":"cannot start \"zsh\": No such file or directory"}}""",
                        exitCode = 1,
                    )
            }
        try {
            runBlocking {
                HerdrCoreManager.invalidateAllNow()
                val res =
                    HerdrCoreManager.spawnTerminal(
                        host = host(),
                        repository = repo(),
                        cwd = "/home/icelew/llm_deploy",
                        command = "zsh",
                        spaceName = "llm-studio",
                        tabName = "tab 2",
                        activeSession = active,
                    )
                assertTrue(res.isFailure, "hc run 失败时必须返回失败，禁止静默吞错")
                val msg = res.exceptionOrNull()?.message.orEmpty()
                assertTrue(msg.contains("cannot start \"zsh\""), "错误文案应包含远端 stderr 真实原因: $msg")
            }
        } finally {
            HerdrCoreManager.sessionFactory = origFactory
        }
    }

    @Test
    fun herdrCoreManagerSpawnRecoversViaRequestIdWithoutDuplicateRunWhenChannelDrops() {
        val origFactory = HerdrCoreManager.sessionFactory
        var hcRunCount = 0
        var capturedReqId: String? = null
        var docVersion = 5L
        var docJson = """{"spaces":[]}"""
        val liveTerminals = mutableListOf<Pair<String, String>>() // (addr, reqId)

        val freshDelegate =
            FakeSsh(
                commandHandler = { cmd ->
                    when {
                        cmd.contains("hc run ") -> {
                            hcRunCount++
                            """{"address":"t_dup","cwd":"/work"}"""
                        }
                        cmd.contains("\"method\":\"doc.get\"") -> {
                            val termsJson =
                                liveTerminals.joinToString(",") { (addr, reqId) ->
                                    """{"address":"$addr","argv":["bash"],"cwd":"/work","foreground":{"cwd":"/work","name":"bash"},"labels":{"termish.req":"$reqId"},"parent":null,"state":"live"}"""
                                }
                            """{"id":1,"jsonrpc":"2.0","result":{"value":$docJson,"version":$docVersion}}""" +
                                "\n" +
                                """{"id":2,"jsonrpc":"2.0","result":{"terminals":[$termsJson]}}"""
                        }
                        cmd.contains("\"method\":\"doc.set\"") -> {
                            val line = cmd.lineSequence().first { it.contains("\"method\":\"doc.set\"") }
                            val params = (Json.parseToJsonElement(line) as JsonObject)["params"] as JsonObject
                            docJson = params["value"].toString()
                            docVersion++
                            """{"id":1,"jsonrpc":"2.0","result":{"version":$docVersion}}"""
                        }
                        cmd.contains("\"method\":\"terminal.label\"") -> """{"id":1,"jsonrpc":"2.0","result":{}}"""
                        else -> ""
                    }
                },
            )
        val freshSession =
            object : SshSession by freshDelegate {
                override fun connectAuthOnly(): SessionInfo = SessionInfo("SSH-2.0-fake", HostKeyInfo("ssh-ed25519", "SHA256:test", "md5"), "kex")
            }
        HerdrCoreManager.sessionFactory = { _, _ -> freshSession }

        // 模拟 activeSession 上执行 hc run 已在远端创建 t99，但读回 stdout 前连接断掉返回 null
        val flakyActive =
            object : SshSession by FakeSsh() {
                override fun runCommandDetailed(
                    command: String,
                    timeoutMs: Long,
                ): CommandOutput? {
                    if (command.contains("hc run ")) {
                        hcRunCount++
                        capturedReqId = Regex("termish\\.req=([A-Za-z0-9_-]+)").find(command)?.groupValues?.get(1)
                        liveTerminals += "t99" to capturedReqId.orEmpty()
                        return null
                    }
                    return null
                }
            }

        try {
            runBlocking {
                HerdrCoreManager.invalidateAllNow()
                val res =
                    HerdrCoreManager
                        .spawnTerminal(
                            host = host(),
                            repository = repo(),
                            cwd = "/work",
                            command = "",
                            spaceName = "work",
                            tabName = "1",
                            activeSession = flakyActive,
                        ).getOrThrow()

                assertEquals(1, hcRunCount, "远端已创建成功后通道断开，必须按 termish.req 回收，绝不可二次执行 hc run")
                assertEquals("t99", res.createdAddress)
                assertEquals(listOf("t99"), res.terminals.map { it.address })
                assertEquals(1, Regex("\"terminal\":\"t99\"").findAll(docJson).count())
            }
        } finally {
            HerdrCoreManager.sessionFactory = origFactory
        }
    }

    @Test
    fun herdrSyncTerminalsClearsDeadSelectionWhenLastPaneExits() {
        val fake = FakeSsh()
        val (ctrl, _, _) = controller(fake)
        try {
            val onlyPane =
                HerdrTerminalItem(
                    address = "t4b",
                    agent = "zsh",
                    cwd = "/Users/liubing/life-workspace",
                    state = "live",
                    where = "life-workspace / tab 2",
                    cols = 120,
                    rows = 40,
                )
            ctrl.setPendingHerdrAppAddress("t4b")
            ctrl.syncHerdrAppTerminals(listOf(onlyPane))
            assertEquals("t4b", ctrl.herdrAppAddress)
            assertEquals("life-workspace", ctrl.herdrAppSpace)
            assertEquals("tab 2", ctrl.herdrAppTab)

            // 最后一个 pane 退出后，列表变空：应清空顶栏状态与残留 address
            ctrl.syncHerdrAppTerminals(emptyList())
            assertNull(ctrl.herdrAppAddress)
            assertEquals("", ctrl.herdrAppSpace)
            assertEquals("", ctrl.herdrAppTab)
            assertEquals("", ctrl.herdrAppStatus)
            assertFalse(ctrl.herdrAppSizeMismatch)

            // 当前 pane 退出但仍有其他 pane 时，应清除失效 address 避免切 pane 短路
            val otherPane =
                HerdrTerminalItem(
                    address = "t4h",
                    agent = "antigravity",
                    cwd = "/Users/liubing",
                    state = "live",
                    where = "termish-workspace / 1",
                )
            ctrl.setPendingHerdrAppAddress("t4b")
            ctrl.syncHerdrAppTerminals(listOf(otherPane))
            assertNull(ctrl.herdrAppAddress)
            assertTrue(ctrl.herdrNeedsSelection)
            assertEquals("", ctrl.herdrAppSpace)
            assertEquals("", ctrl.herdrAppTab)
            ctrl.syncHerdrAppTerminals(listOf(otherPane))
            assertEquals("", ctrl.herdrAppSpace)
            ctrl.setPendingHerdrAppAddress(otherPane.address)
            ctrl.syncHerdrAppTerminals(listOf(otherPane))
            assertFalse(ctrl.herdrNeedsSelection)
            assertEquals("termish-workspace", ctrl.herdrAppSpace)
            assertEquals("1", ctrl.herdrAppTab)
        } finally {
            ctrl.destroy()
        }
    }

    @Test
    fun workspaceReuseIsBoundToLiveConnectionTargetAndRefreshInterval() =
        runBlocking {
            val clock = TestTimeSource()
            val state = WorkspaceState(this, clock)
            val host = host()
            val source = FakeSsh()
            val item = HerdrTerminalItem("t1", "zsh", "/tmp", "live", "p / a", spaceId = "s1", tabId = "a")
            val target = WorkspaceTarget(host, item)
            state.update(host, source, listOf(item, item.copy(address = "-x"), item))
            state.rememberPreview(target, source, "output")
            clock += 700.milliseconds
            assertEquals(WORKSPACE_REFRESH_MS - 700, state.refreshIn(host, source))
            assertTrue(state.canReuse(target, source, fromPreview = false))
            assertFalse(state.canReuse(target, source, fromPreview = true))
            assertFalse(state.canReuse(target, FakeSsh(), false))
            assertFalse(state.canReuse(target.copy(host = host.copy(port = 2222)), source, false))
            val moved = target.copy(item = item.copy(tabId = "b"))
            assertFalse(state.canReuse(moved, source, false))
            assertNull(state.previewText(moved, source))
            assertNull(state.previewText(target, FakeSsh()))
            assertEquals("output", state.previewText(target, source))
            clock += WORKSPACE_REFRESH_MS.milliseconds
            assertEquals(0L, state.refreshIn(host, source))
            assertFalse(state.canReuse(target, source, false))
            assertTrue(state.canReuse(target, source, fromPreview = false, alreadyAttached = true))
            assertFalse(state.canReuse(target, source, fromPreview = true, alreadyAttached = true))
            assertNull(state.previewText(target, source))
            assertEquals(listOf(item), state.snapshots[host.id]?.items)
            state.update(host, source, listOf(item))
            state.rememberPreview(target, source, "updated")
            state.reconcile(listOf(host), emptyList())
            assertNull(state.snapshots[host.id])
            assertNull(state.previewText(target, source))
        }

    @Test
    fun workspaceClickJoinsOngoingRefreshEvenIfListLeavesComposition() =
        runBlocking {
            val calls = AtomicInteger()
            val state = WorkspaceState(this)
            val ssh =
                FakeSsh(commandHandler = { command ->
                    calls.incrementAndGet()
                    if ("hc connect" in command) "" else """{"terminals":[{"address":"t1"}]}"""
                })
            val poll = async(start = CoroutineStart.UNDISPATCHED) { state.inspect(ssh) }
            val click = async(start = CoroutineStart.UNDISPATCHED) { state.inspect(ssh) }
            poll.cancel()
            assertEquals("t1", click.await().single().address)
            assertEquals(2, calls.get())
            state.inspect(ssh)
            assertEquals(4, calls.get())
            state.dispose()
        }

    @Test
    fun workspacePreviewUsesAuthOnlyChannelWithoutOpeningAnotherSsh() =
        runBlocking {
            val calls = mutableListOf<String>()
            val source =
                object : SshSession by FakeSsh(commandHandler = { command ->
                    calls.add(command)
                    """{"text":"preview"}"""
                }) {
                    override fun isActive() = false
                }
            val saved = HerdrCoreManager.sessionFactory
            HerdrCoreManager.sessionFactory = { _, _ -> error("unexpected SSH handshake") }
            try {
                assertEquals("preview", HerdrCoreManager.readTerminal(host(), repo(), "t1", activeSession = source).getOrThrow())
                assertTrue(calls.single().contains("hc read"))
            } finally {
                HerdrCoreManager.sessionFactory = saved
            }
        }

    @Test
    fun workspaceInspectionOnlyReadsAndNeverAttachesOrRepairsTheLayout() =
        runBlocking {
            val commands = mutableListOf<String>()
            val fake =
                FakeSsh(commandHandler = { cmd ->
                    commands.add(cmd)
                    if ("hc connect" in cmd) {
                        ""
                    } else {
                        """{"terminals":[{"address":"t1","where":"project / shell"},{"address":"t1"},{"address":"-x"}]}"""
                    }
                })
            assertEquals(listOf("t1"), HerdrCoreManager.inspectTerminals(fake).map { it.address })
            assertEquals(2, commands.size)
            assertTrue(commands.first().contains("doc.get") && commands.first().contains("terminal.list"))
            assertTrue(commands.last().contains("hc ls --json"))
            assertTrue(commands.none { "doc.set" in it || "attach" in it || "hc run" in it || "terminal.label" in it })
            assertTrue(fake.sent.isEmpty())
        }
}
