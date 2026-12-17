package dev.termish.ssh
import dev.termish.util.TermLog
import java.io.IOException
import java.io.StringReader
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.connection.channel.AbstractChannel
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.SessionChannel
import net.schmizz.sshj.transport.DisconnectListener
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.keyprovider.FileKeyProvider
import net.schmizz.sshj.userauth.keyprovider.PKCS8KeyFile
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthMethod
import net.schmizz.sshj.userauth.method.AuthNone
import net.schmizz.sshj.userauth.method.AuthPassword
import net.schmizz.sshj.userauth.method.AuthPublickey
import net.schmizz.sshj.userauth.method.ChallengeResponseProvider
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.Resource

/**
 * sshj 引擎（Android）。传输层、KEX、认证、加密全部交给
 * 久经考验的 sshj + BouncyCastle；本类只负责会话生命周期与回调。
 */
class SshSessionSshj(
    private val connection: SshConnection,
    private val callbacks: SshCallbacks,
    /** socket 读超时（毫秒，0 = 不限时）。终端 shell 传 0（交互流不能限时）；
     *  SFTP 等请求-响应式通道传有限值（如 30s）：单次请求超时必是连接异常，
     *  否则 write/list 挂在无线等待上，断线后 UI 永远“传输中”。 */
    private val readTimeoutMs: Long = 0L,
) : SshSession {
    private val client = SSHClient()
    private var session: Session? = null
    private var shell: Session.Shell? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // 单线程写调度器：既避免在主线程做 socket 写（Android 会抛 NetworkOnMainThreadException），又保证输入顺序
    private val writeDispatcher = Dispatchers.IO.limitedParallelism(1)

    // 串行回调锁：保证 stdout/stderr 不会并发进入上层回调。
    // 注意：绝不可用 limitedParallelism(1) 把 stdout.read / stderr.read / channel.join
    // 绑到同一线程——PTY 会话的 stderr 永久阻塞不产出，一旦 stdout 在背压（如高速输出
    // 填满 outputQueue）时挂起让出唯一线程，stderr.read 会立刻霸占该线程直至通道关闭，
    // 导致 stdout 永久饿死（画面卡死、输入输出全无响应）。各路阻塞读必须运行在独立 IO 线程。
    private val callbackMutex = Mutex()

    private val closed = AtomicBoolean(false)
    private val activeSocketRef = AtomicReference<Socket?>(null)
    private val dnsCancelRef = AtomicReference<(() -> Unit)?>(null)

    /** 可测试注入点：生产默认走 [AndroidNetworkResolver.resolve]。 */
    internal var targetResolver: (String, Long, (((() -> Unit)?) -> Unit)) -> AndroidNetworkResolver.ResolvedTarget =
        AndroidNetworkResolver::resolve

    private var hostKeyInfo: HostKeyInfo? = null
    private var serverVersion: String = ""
    private var privateKeyError: String? = null

    override fun connectAndStart(
        columns: Int,
        rows: Int,
    ): SessionInfo {
        connectTransport()
        val s = client.startSession()
        session = s
        s.allocatePTY(connection.terminalType, columns, rows, 0, 0, emptyMap())
        val sh = s.startShell()
        shell = sh
        applySteadyReadTimeout()
        callbacks.onTraceStep("shell")

        startReaders(sh)
        return SessionInfo(
            serverVersion = serverVersion,
            hostKey = hostKeyInfo,
            kexAlgorithm = hostKeyInfo?.algorithm ?: "",
        )
    }

    override fun connectAuthOnly(): SessionInfo? {
        try {
            connectTransport()
            applySteadyReadTimeout()
            return SessionInfo(
                serverVersion = serverVersion,
                hostKey = hostKeyInfo,
                kexAlgorithm = hostKeyInfo?.algorithm ?: "",
            )
        } catch (e: Exception) {
            TermLog.w("ssh") { "connectAuthOnly failed: ${e.message}" }
            return null
        }
    }

    private fun applySteadyReadTimeout() {
        val steady = readTimeoutMs.toInt()
        client.setTimeout(steady)
        runCatching { activeSocketRef.get()?.soTimeout = steady }
    }

    /**
     * 按解析出的候选地址依次建连：单个地址 TCP 不通（例如旧 IPv6 / 双栈中不可达地址）时
     * 立刻切换到下一地址，不再像 `InetAddress.getByName` 那样只赌首条缓存地址。
     */
    private fun connectWithFallback(
        addresses: List<InetAddress>,
        port: Int,
        totalTimeoutMs: Int,
    ) {
        if (addresses.isEmpty()) {
            client.setConnectTimeout(totalTimeoutMs)
            client.connect(connection.host, port)
            return
        }
        val deadline = System.currentTimeMillis() + totalTimeoutMs
        var lastError: Exception? = null
        for (i in addresses.indices) {
            if (closed.get()) throw IOException("SSH session closed")
            val addr = addresses[i]
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1_000L).toInt()
            val attemptTimeout =
                if (addresses.size == 1) {
                    totalTimeoutMs
                } else {
                    val left = addresses.size - i
                    (remaining / left).coerceAtLeast(minOf(remaining, 3_000))
                }
            client.setConnectTimeout(attemptTimeout)
            try {
                client.connect(addr, port)
                return
            } catch (e: Exception) {
                lastError = e
                // 若 TCP 已建连（失败发生在 Banner/KEX 阶段）或已被外部关闭，不再用同一 SSHClient 重试
                if (closed.get() || client.isConnected || i == addresses.lastIndex) {
                    throw e
                }
                runCatching { activeSocketRef.getAndSet(null)?.close() }
                TermLog.d("ssh") {
                    "connect ${addr.hostAddress}:$port failed (${e.message}), trying next (${i + 2}/${addresses.size})"
                }
            }
        }
        throw lastError ?: IOException("Unable to connect to ${connection.host}:$port")
    }

    private fun connectTransport() {
        if (closed.get()) throw IOException("SSH session closed")

        client.addHostKeyVerifier(
            object : HostKeyVerifier {
                override fun verify(
                    hostname: String,
                    port: Int,
                    key: PublicKey,
                ): Boolean {
                    val algorithm = keyTypeName(key)
                    val info =
                        HostKeyInfo(
                            algorithm = algorithm,
                            fingerprintSha256 = fingerprintSha256(key),
                            fingerprintMd5 = fingerprintMd5(key),
                        )
                    hostKeyInfo = info
                    return callbacks.verifyHostKey(info)
                }

                override fun findExistingAlgorithms(
                    hostname: String,
                    port: Int,
                ): List<String> = emptyList()
            },
        )

        val totalTimeoutMs = connection.connectTimeoutMillis.toInt().coerceAtLeast(1_000)
        // 握手阶段（Banner/KEX/认证/开 PTY）必须设有限读超时：
        // 交互 shell 的 readTimeoutMs=0 若在 connect() 前就生效，TCP 连上但对端/中间设备
        // 丢弃 Banner 或 KEX 包时会永久卡死，只能靠开关飞行模式由内核强杀 socket 才能恢复。
        val handshakeTimeoutMs = if (readTimeoutMs > 0L) readTimeoutMs.toInt() else totalTimeoutMs
        client.setTimeout(handshakeTimeoutMs)
        client.transport.timeoutMs = handshakeTimeoutMs
        client.connection.timeoutMs = handshakeTimeoutMs

        val resolved =
            targetResolver(connection.host, totalTimeoutMs.toLong()) { cancel ->
                dnsCancelRef.set(cancel)
            }
        if (closed.get()) throw IOException("SSH session closed")

        client.socketFactory = TrackingSocketFactory(resolved.socketFactory, activeSocketRef, closed)
        connectWithFallback(resolved.addresses, connection.port, totalTimeoutMs)
        // sshj 的 connect() 阻塞到 KEX 完成：TCP 与 KEX 合并为一个阶段
        callbacks.onTraceStep("tcp+kex")
        serverVersion = client.transport.serverVersion
        authenticate()
        callbacks.onTraceStep("auth")

        // 空闲保活（<=0 关闭）：统一放这里，所有连接路径生效
        // （此前只在终端 shell 路径设置，SFTP 连接无保活、断线完全无感知）
        try {
            if (connection.keepAliveSeconds > 0) {
                client.connection.keepAlive.setKeepAliveInterval(connection.keepAliveSeconds)
            }
        } catch (_: Exception) {
        }

        // 传输层断开（对端关闭/FIN/RST/keepalive 失败）→ 转发 onClosed：
        // 终端路径有 startReaders 的通道 join 兜底，SFTP 等无 shell 的会话
        // 此前没有注册任何监听，断线后 UI 无感知（只能靠下次操作失败暴露）
        try {
            client.transport.setDisconnectListener(
                object : DisconnectListener {
                    override fun notifyDisconnect(
                        reason: DisconnectReason,
                        message: String,
                    ) {
                        TermLog.w("ssh") { "transport disconnect $reason: $message" }
                        handleClosed()
                    }
                },
            )
        } catch (_: Exception) {
        }
    }

    override fun connectAndRun(
        command: String,
        timeoutMs: Long,
    ): CommandResult {
        connectTransport()
        return try {
            val s = client.startSession()
            val cmd = s.exec(command)
            val out = java.io.ByteArrayOutputStream()
            cmd.inputStream.copyTo(out)
            cmd.join(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            CommandResult(out.toString(Charsets.UTF_8.name()), hostKeyInfo)
        } finally {
            close()
        }
    }

    override fun runCommandDetailed(
        command: String,
        timeoutMs: Long,
    ): CommandOutput? {
        if (closed.get() || !client.isConnected) return null
        var s: Session? = null
        return try {
            // 复用已认证连接：新开一个 exec 通道，不重新认证、不打断交互 shell
            s = client.startSession()
            val cmd = s.exec(command)
            // stdout/stderr 必须并发读：sshj 流是阻塞的，单流满（远端 stderr 大量
            // 输出）会让另一流阻塞到超时——只读 stdout 还会丢掉诊断信息
            val out = java.io.ByteArrayOutputStream()
            val err = java.io.ByteArrayOutputStream()
            val outT = Thread { runCatching { cmd.inputStream.copyTo(out) } }.apply { start() }
            val errT = Thread { runCatching { cmd.errorStream.copyTo(err) } }.apply { start() }
            val deadline = System.currentTimeMillis() + timeoutMs
            cmd.join(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            // 命令退出后等两路读到 EOF：不能写死短超时，否则输出较长（如终端
            // 很多时的 `hc ls --json`）会被截断成半截 JSON，被误判为无数据/卡住。
            outT.join(maxOf(1L, deadline - System.currentTimeMillis()))
            errT.join(maxOf(1L, deadline - System.currentTimeMillis()))
            if (outT.isAlive || errT.isAlive) {
                // 到时仍未读完：显式失败，不返回可能被截断的内容
                return null
            }
            CommandOutput(
                stdout = out.toString(Charsets.UTF_8.name()),
                stderr = err.toString(Charsets.UTF_8.name()),
                exitCode = cmd.exitStatus,
            )
        } catch (_: Exception) {
            null
        } finally {
            try {
                s?.close()
            } catch (_: Exception) {
            }
        }
    }

    override fun startExec(
        command: String,
        columns: Int,
        rows: Int,
    ): SshExecChannel? {
        if (closed.get() || !client.isConnected) return null
        val s = client.startSession()
        return try {
            // 带 PTY 的 exec：交互式 CLI（herdr TUI）需要 tty，crossterm 无 tty 会 panic
            s.allocatePTY(connection.terminalType, columns, rows, 0, 0, emptyMap())
            val cmd = s.exec(command)
            val mutex = Any()
            object : SshExecChannel {
                override fun read(): ByteArray? =
                    try {
                        val buf = ByteArray(8192)
                        val n = cmd.inputStream.read(buf)
                        if (n < 0) null else buf.copyOf(n)
                    } catch (e: Exception) {
                        null
                    }

                override fun readErr(): ByteArray? =
                    try {
                        val buf = ByteArray(8192)
                        val n = cmd.errorStream.read(buf)
                        if (n < 0) null else buf.copyOf(n)
                    } catch (e: Exception) {
                        null
                    }

                override fun write(data: ByteArray) {
                    // 异步写：调用方可能是主线程（emulator.onResponse 应答 OSC 查询——
                    // herdr 启动连发 256 个 OSC 4 查询，同步 socket 写会把主线程卡死）
                    scope.launch(writeDispatcher) {
                        synchronized(mutex) {
                            try {
                                cmd.outputStream.write(data)
                                cmd.outputStream.flush()
                            } catch (_: Exception) {
                            }
                        }
                    }
                }

                override fun close() {
                    try {
                        s.close()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
            TermLog.w("ssh") { "startExec failed: ${e.message}" }
            try {
                s.close()
            } catch (_: Exception) {
            }
            null
        }
    }

    override fun startExecRaw(command: String): SshExecChannel? {
        if (closed.get() || !client.isConnected) return null
        val s = client.startSession()
        return try {
            // 无 PTY：二进制输出（屏幕帧流）不能被 pty 改写（\n 转换等）
            val cmd = s.exec(command)
            val mutex = Any()
            object : SshExecChannel {
                override fun read(): ByteArray? =
                    try {
                        val buf = ByteArray(64 * 1024)
                        val n = cmd.inputStream.read(buf)
                        if (n < 0) null else buf.copyOf(n)
                    } catch (e: Exception) {
                        null
                    }

                override fun readErr(): ByteArray? =
                    try {
                        val buf = ByteArray(8192)
                        val n = cmd.errorStream.read(buf)
                        if (n < 0) null else buf.copyOf(n)
                    } catch (e: Exception) {
                        null
                    }

                override fun write(data: ByteArray) {
                    scope.launch(writeDispatcher) {
                        synchronized(mutex) {
                            try {
                                cmd.outputStream.write(data)
                                cmd.outputStream.flush()
                            } catch (_: Exception) {
                            }
                        }
                    }
                }

                override fun close() {
                    try {
                        cmd.close()
                    } catch (_: Exception) {
                    }
                    try {
                        s.close()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
            TermLog.w("ssh") { "startExecRaw failed: ${e.message}" }
            try {
                s.close()
            } catch (_: Exception) {
            }
            null
        }
    }

    override fun openDirectTcpip(
        host: String,
        port: Int,
    ): SshExecChannel? {
        if (closed.get() || !client.isConnected || !client.isAuthenticated) return null
        return try {
            val direct = client.newDirectConnection(host, port)
            val mutex = Any()
            object : SshExecChannel {
                override fun read(): ByteArray? =
                    try {
                        val buf = ByteArray(64 * 1024)
                        val n = direct.inputStream.read(buf)
                        if (n < 0) null else buf.copyOf(n)
                    } catch (_: Exception) {
                        null
                    }

                override fun write(data: ByteArray) {
                    scope.launch(writeDispatcher) {
                        synchronized(mutex) {
                            try {
                                direct.outputStream.write(data)
                                direct.outputStream.flush()
                            } catch (_: Exception) {
                            }
                        }
                    }
                }

                override fun close() {
                    try {
                        direct.close()
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
            TermLog.w("ssh") { "openDirectTcpip $host:$port failed: ${e.message}" }
            null
        }
    }

    /** 在已认证连接上打开 SFTP 通道（SFTP 会话独立持有本对象；调用方负责 close）。 */
    fun openSftp(): net.schmizz.sshj.sftp.SFTPClient {
        connectTransport()
        return client.newSFTPClient()
    }

    // ---------- 认证 ----------

    private fun authenticate() {
        val methods = ArrayList<AuthMethod>()

        methods.add(AuthNone())

        connection.privateKeyPem?.let { pem ->
            loadKeyProvider(pem)?.let { methods.add(AuthPublickey(it)) }
        }
        connection.password?.let { pw ->
            val finder =
                object : PasswordFinder {
                    override fun reqPassword(resource: Resource<*>?): CharArray = pw.toCharArray()

                    override fun shouldRetry(resource: Resource<*>?): Boolean = false
                }
            methods.add(AuthPassword(finder))
        }
        // keyboard-interactive：作为密码/二次验证的兜底
        methods.add(AuthKeyboardInteractive(kbiProvider))

        try {
            client.auth(connection.username, methods)
        } catch (e: Exception) {
            // 私钥若加载失败（格式不支持/口令错误/已取消输入），把原因拼进错误，
            // 避免用户只看到「认证失败」却不知道私钥根本没参与认证
            val hint = privateKeyError?.let { "（私钥加载失败：$it）" } ?: ""
            throw SshException("SSH 认证失败$hint：${e.message}", e)
        }
    }

    private fun loadKeyProvider(pem: String): FileKeyProvider? {
        val isOpenSsh = pem.contains("OPENSSH PRIVATE KEY")

        fun newProvider(): FileKeyProvider =
            if (isOpenSsh) {
                com.hierynomus.sshj.userauth.keyprovider
                    .OpenSSHKeyV1KeyFile()
            } else {
                PKCS8KeyFile()
            }

        // 加密私钥：sshj 的 init 对加密 key 不会抛异常（解密延迟到认证时），
        // 必须先静态判断并提示用户输入口令
        if (isEncryptedPem(pem)) {
            val passphrase =
                runBlocking {
                    callbacks.onPrompt(
                        AuthPrompt(
                            method = SshAuthMethod.PASSPHRASE,
                            name = "私钥口令",
                            instruction = "该私钥已加密（passphrase-protected），请输入口令。",
                            prompts = listOf(PromptField("Passphrase", echo = false)),
                        ),
                    )
                }?.firstOrNull()
            if (passphrase.isNullOrEmpty()) {
                privateKeyError = "加密私钥需要口令，已取消输入"
                return null
            }
            return try {
                val kp = newProvider()
                kp.init(
                    StringReader(pem),
                    null,
                    object : PasswordFinder {
                        override fun reqPassword(resource: Resource<*>?): CharArray = passphrase.toCharArray()

                        override fun shouldRetry(resource: Resource<*>?): Boolean = false
                    },
                )
                privateKeyError = null
                kp
            } catch (e: Exception) {
                privateKeyError = "口令错误或密钥无法解析：${e.message ?: e.javaClass.simpleName}"
                null
            }
        }

        // 明文私钥
        return try {
            val kp = newProvider()
            kp.init(StringReader(pem), null, null)
            privateKeyError = null
            kp
        } catch (e: Exception) {
            privateKeyError = e.message ?: e.javaClass.simpleName
            null
        }
    }

    private val kbiProvider =
        object : ChallengeResponseProvider {
            @Volatile private var cancelled = false

            @Volatile private var name = ""

            @Volatile private var instruction = ""

            override fun getSubmethods(): List<String> = emptyList()

            override fun init(
                resource: Resource<*>,
                name: String,
                instruction: String,
            ) {
                this.name = name
                this.instruction = instruction
            }

            override fun getResponse(
                prompt: String,
                echo: Boolean,
            ): CharArray {
                val answers =
                    runBlocking {
                        callbacks.onPrompt(
                            AuthPrompt(
                                method = SshAuthMethod.KEYBOARD_INTERACTIVE,
                                name = name,
                                instruction = instruction,
                                prompts = listOf(PromptField(prompt, echo)),
                            ),
                        )
                    }
                if (answers.isNullOrEmpty()) {
                    cancelled = true
                    return CharArray(0)
                }
                return answers.first().toCharArray()
            }

            override fun shouldRetry(): Boolean = !cancelled
        }

    // ---------- 数据收发 ----------

    private fun startReaders(sh: Session.Shell) {
        startStreamReaders(
            stdout = sh.inputStream,
            stderr = sh.errorStream,
            awaitClose = {
                try {
                    (sh as? AbstractChannel)?.join()
                } catch (_: Exception) {
                    // 通道可能以断开结束
                    while ((sh as? AbstractChannel)?.isOpen == true) Thread.sleep(50)
                }
            },
        )
    }

    internal fun startStreamReaders(
        stdout: java.io.InputStream,
        stderr: java.io.InputStream?,
        awaitClose: () -> Unit,
    ) {
        val outJob =
            scope.launch(Dispatchers.IO) {
                try {
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = stdout.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            val chunk = buf.copyOf(n)
                            callbackMutex.withLock { callbacks.onOutput(chunk) }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        scope.launch(Dispatchers.IO) {
            try {
                val err = stderr ?: return@launch
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = err.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        val chunk = buf.copyOf(n)
                        callbackMutex.withLock { callbacks.onStderr(chunk) }
                    }
                }
            } catch (_: Exception) {
            }
        }
        scope.launch(Dispatchers.IO) {
            // 等待通道关闭，报告退出状态；先给 stdout 短暂窗口抽干尾部字节
            awaitClose()
            withTimeoutOrNull(500L) { outJob.join() }
            handleClosed()
        }
    }

    private fun handleClosed() {
        if (!closed.compareAndSet(false, true)) return
        try {
            val sc = shell as? SessionChannel
            if (sc != null) {
                // 通道关闭后退出状态可能稍后到达，短暂轮询
                var status: Int? = null
                val deadline = System.currentTimeMillis() + 2000
                while (status == null && System.currentTimeMillis() < deadline) {
                    status = sc.getExitStatus()
                    if (status == null) Thread.sleep(20)
                }
                status?.let { callbacks.onExitStatus(it) }
            }
        } catch (_: Exception) {
        }
        callbacks.onClosed(null)
    }

    override fun resize(
        columns: Int,
        rows: Int,
        widthPx: Int,
        heightPx: Int,
    ) {
        scope.launch(writeDispatcher) {
            try {
                shell?.changeWindowDimensions(columns, rows, widthPx, heightPx)
            } catch (_: Exception) {
            }
        }
    }

    override fun sendData(data: ByteArray) {
        scope.launch(writeDispatcher) {
            try {
                shell?.outputStream?.write(data)
                shell?.outputStream?.flush()
            } catch (_: Exception) {
            }
        }
    }

    override fun close() {
        val firstClose = closed.compareAndSet(false, true)
        // 立刻取消在途 DNS 查询并强关底层 socket：直接打断阻塞在 TCP connect / KEX / read 上的线程，
        // 走独立 Dispatchers.IO，避免被单线程 writeDispatcher 阻塞，也避免主线程网络调用异常。
        runCatching { dnsCancelRef.getAndSet(null)?.invoke() }
        val rawSocket = activeSocketRef.getAndSet(null)
        if (rawSocket != null) {
            scope.launch(Dispatchers.IO) {
                runCatching { rawSocket.close() }
            }
        }
        scope.launch(writeDispatcher) {
            try {
                shell?.close()
            } catch (_: Exception) {
            }
            try {
                session?.close()
            } catch (_: Exception) {
            }
            try {
                client.disconnect()
            } catch (_: Exception) {
            }
        }
        if (firstClose) {
            callbacks.onClosed(null)
        }
    }

    override fun checkAlive(timeoutMillis: Long): Boolean {
        if (!isActive()) return false
        return try {
            // SSH_MSG_IGNORE 只能证明本地 write 没立即失败；带 want-reply 的全局请求
            // 必须等服务器返回 REQUEST_SUCCESS/FAILURE，才能识别休眠后半开的 TCP。
            // OpenSSH 不识别该请求时会返回 FAILURE，同样是有效的存活确认。
            client.connection
                .sendGlobalRequest("keepalive@openssh.com", true, byteArrayOf())
                .retrieve(timeoutMillis.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
            isActive()
        } catch (e: ConnectionException) {
            // OpenSSH 对未知全局请求返回 REQUEST_FAILURE；sshj 将它包装成异常，
            // 但收到这条响应本身已经证明双向 SSH 链路存活。超时/传输异常的
            // 文案不同，仍按失败处理。
            val serverRejectedRequest =
                e.message?.contains("Global request [global req for keepalive@openssh.com] failed") == true
            if (serverRejectedRequest && isActive()) return true
            TermLog.w("ssh") { "health check failed: ${e.message}" }
            false
        } catch (e: Exception) {
            TermLog.w("ssh") { "health check failed: ${e.message}" }
            false
        }
    }

    override fun isActive(): Boolean =
        !closed.get() &&
            client.isConnected &&
            client.isAuthenticated &&
            client.transport.isRunning &&
            shell?.isOpen == true

    // ---------- 指纹 ----------

    private fun keyTypeName(key: PublicKey): String =
        try {
            KeyType.fromKey(key).toString()
        } catch (_: Exception) {
            key.algorithm
        }

    private fun fingerprintSha256(key: PublicKey): String {
        val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    private fun fingerprintMd5(key: PublicKey): String {
        val blob = Buffer.PlainBuffer().putPublicKey(key).compactData
        val digest = MessageDigest.getInstance("MD5").digest(blob)
        return digest.joinToString(":") { "%02x".format(it) }
    }
}
