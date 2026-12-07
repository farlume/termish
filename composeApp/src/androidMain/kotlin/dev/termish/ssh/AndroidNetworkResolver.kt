package dev.termish.ssh

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import dev.termish.AppContext
import dev.termish.util.TermLog
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

/**
 * Android 网络与去缓存 DNS 解析工具。
 *
 * 解决动态 DDNS（如 IPv6 前缀变更）与 Wi-Fi ↔ 蜂窝切网后的两类典型问题：
 * 1. 默认 `InetAddress.getByName` 容易命中系统陈旧 DNS 缓存，且只尝试首条地址；
 * 2. 默认 `SocketFactory` 在切网过渡期可能落到旧路由。
 *
 * 在非 Android 运行时（JVM 单元/集成测试）或低版本系统上自动优雅回退到标准 JVM 行为。
 */
internal object AndroidNetworkResolver {
    private val directExecutor = Executor { runnable -> runnable.run() }

    private val ipv4LiteralRegex =
        Regex("^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$")

    /** 解析结果：绑定的 SocketFactory（优先当前活跃网络）与去重后的候选地址列表。 */
    internal data class ResolvedTarget(
        val socketFactory: SocketFactory,
        val addresses: List<InetAddress>,
    )

    internal fun isIpLiteral(host: String): Boolean {
        val trimmed = host.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isEmpty()) return false
        return trimmed.contains(':') || ipv4LiteralRegex.matches(trimmed)
    }

    internal fun activeNetworkOrNull(): Network? =
        runCatching {
            val ctx = AppContext.get()
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.activeNetwork
        }.getOrNull()

    /**
     * 解析目标主机：
     * - 字面量 IP 直接解析，不触发网络 DNS；
     * - 域名在 Android 10+ 上走 `DnsResolver.FLAG_NO_CACHE_LOOKUP` 绕过陈旧缓存，
     *   失败或超时后回退 `Network.getAllByName` → `InetAddress.getAllByName`。
     */
    internal fun resolve(
        host: String,
        timeoutMs: Long,
        onRegisterCancel: (((() -> Unit)?) -> Unit) = {},
    ): ResolvedTarget {
        val network = activeNetworkOrNull()
        val baseFactory =
            runCatching { network?.socketFactory }.getOrNull() ?: SocketFactory.getDefault()
        val trimmed = host.trim()
        val cleanHost = trimmed.removePrefix("[").removeSuffix("]")

        if (isIpLiteral(cleanHost)) {
            return ResolvedTarget(baseFactory, listOf(InetAddress.getByName(cleanHost)))
        }

        val fresh =
            if (network != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                queryNoCacheApi29(
                    network = network,
                    host = cleanHost,
                    timeoutMs = timeoutMs.coerceIn(1_500L, 5_000L),
                    onRegisterCancel = onRegisterCancel,
                )
            } else {
                null
            }

        val addresses =
            when {
                !fresh.isNullOrEmpty() -> fresh
                network != null ->
                    runCatching { network.getAllByName(cleanHost).toList() }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?: InetAddress.getAllByName(cleanHost).toList()
                else -> InetAddress.getAllByName(cleanHost).toList()
            }

        return ResolvedTarget(baseFactory, addresses.distinct())
    }

    private fun queryNoCacheApi29(
        network: Network,
        host: String,
        timeoutMs: Long,
        onRegisterCancel: (((() -> Unit)?) -> Unit),
    ): List<InetAddress>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<List<InetAddress>?>(null)
        val errorRef = AtomicReference<Throwable?>(null)
        val signal = CancellationSignal()
        onRegisterCancel { runCatching { signal.cancel() } }
        return try {
            DnsResolver.getInstance().query(
                network,
                host,
                DnsResolver.FLAG_NO_CACHE_LOOKUP,
                directExecutor,
                signal,
                object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(
                        answer: List<InetAddress>,
                        rcode: Int,
                    ) {
                        resultRef.set(answer)
                        latch.countDown()
                    }

                    override fun onError(error: DnsResolver.DnsException) {
                        errorRef.set(error)
                        latch.countDown()
                    }
                },
            )
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                runCatching { signal.cancel() }
                TermLog.w("ssh") { "no-cache DNS timeout (${timeoutMs}ms) for $host, falling back" }
                null
            } else {
                val err = errorRef.get()
                if (err != null) {
                    TermLog.d("ssh") { "no-cache DNS error for $host: ${err.message}" }
                }
                resultRef.get()
            }
        } catch (t: Throwable) {
            TermLog.d("ssh") { "no-cache DNS unavailable for $host: ${t.message}" }
            null
        } finally {
            onRegisterCancel(null)
        }
    }
}

/**
 * 追踪当前底层 Socket 的包装工厂：允许 `close()` 立即强关阻塞在 `connect()` / KEX 上的 socket，
 * 不必干等 TCP 超时或靠开关飞行模式强制打断。
 */
internal class TrackingSocketFactory(
    private val delegate: SocketFactory,
    private val activeSocket: AtomicReference<Socket?>,
    private val closed: AtomicBoolean,
) : SocketFactory() {
    private fun track(socket: Socket): Socket {
        if (closed.get()) {
            runCatching { socket.close() }
            throw IOException("SSH session closed")
        }
        val previous = activeSocket.getAndSet(socket)
        if (previous != null && previous !== socket) {
            runCatching { previous.close() }
        }
        if (closed.get()) {
            activeSocket.compareAndSet(socket, null)
            runCatching { socket.close() }
            throw IOException("SSH session closed")
        }
        return socket
    }

    override fun createSocket(): Socket = track(delegate.createSocket())

    override fun createSocket(
        host: String,
        port: Int,
    ): Socket = track(delegate.createSocket(host, port))

    override fun createSocket(
        host: String,
        port: Int,
        localHost: InetAddress,
        localPort: Int,
    ): Socket = track(delegate.createSocket(host, port, localHost, localPort))

    override fun createSocket(
        host: InetAddress,
        port: Int,
    ): Socket = track(delegate.createSocket(host, port))

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = track(delegate.createSocket(address, port, localAddress, localPort))
}
