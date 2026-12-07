package dev.termish.ssh

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SshSessionSshjConnectTest {
    private fun noopCallbacks() =
        object : SshCallbacks {
            override suspend fun onOutput(data: ByteArray) = Unit

            override suspend fun onStderr(data: ByteArray) = Unit

            override fun onExitStatus(status: Int) = Unit

            override fun onClosed(reason: String?) = Unit

            override suspend fun onPrompt(prompt: AuthPrompt): List<String>? = null

            override fun verifyHostKey(hostKey: HostKeyInfo): Boolean = true
        }

    @Test
    fun isIpLiteralDetectsIpv4AndIpv6Only() {
        assertTrue(AndroidNetworkResolver.isIpLiteral("192.168.31.150"))
        assertTrue(AndroidNetworkResolver.isIpLiteral("127.0.0.1"))
        assertTrue(AndroidNetworkResolver.isIpLiteral("2408:820c:822a:e240:18a8:1796:6801:904c"))
        assertTrue(AndroidNetworkResolver.isIpLiteral("[::1]"))
        assertFalse(AndroidNetworkResolver.isIpLiteral("mac.tue.dev"))
        assertFalse(AndroidNetworkResolver.isIpLiteral("example.com"))
        assertFalse(AndroidNetworkResolver.isIpLiteral(""))
    }

    @Test
    fun handshakeTimeoutAbortsSilentPeerEvenWhenReadTimeoutIsZero() {
        // 模拟 TCP 已连上但远端/中间设备静默丢包、不发 SSH Banner 的场景：
        // 即使交互 shell 传 readTimeoutMs=0，握手期也必须在 connectTimeoutMillis 内超时失败，绝不永久卡死。
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = AtomicReference<Socket?>(null)
        val acceptThread =
            Thread {
                runCatching { accepted.set(server.accept()) }
            }.apply { start() }

        try {
            val session =
                SshSessionSshj(
                    connection =
                        SshConnection(
                            host = "127.0.0.1",
                            port = server.localPort,
                            username = "test",
                            connectTimeoutMillis = 1_200L,
                        ),
                    callbacks = noopCallbacks(),
                    readTimeoutMs = 0L,
                )
            val t0 = System.currentTimeMillis()
            val error =
                runCatching { session.connectAndStart(80, 24) }.exceptionOrNull()
            val elapsed = System.currentTimeMillis() - t0

            assertNotNull(error, "静默对端应在握手超时后抛出异常")
            assertTrue(elapsed < 4_500L, "握手应在限定时间内超时，实际耗时 ${elapsed}ms")
        } finally {
            runCatching { accepted.get()?.close() }
            runCatching { server.close() }
            acceptThread.join(1_000)
        }
    }

    @Test
    fun closeImmediatelyAbortsBlockedHandshakeSocket() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val peerAccepted = CountDownLatch(1)
        val accepted = AtomicReference<Socket?>(null)
        val acceptThread =
            Thread {
                runCatching {
                    val s = server.accept()
                    accepted.set(s)
                    peerAccepted.countDown()
                }
            }.apply { start() }

        try {
            val session =
                SshSessionSshj(
                    connection =
                        SshConnection(
                            host = "127.0.0.1",
                            port = server.localPort,
                            username = "test",
                            connectTimeoutMillis = 15_000L,
                        ),
                    callbacks = noopCallbacks(),
                    readTimeoutMs = 0L,
                )
            val finished = CountDownLatch(1)
            val errRef = AtomicReference<Throwable?>(null)
            val connectThread =
                Thread {
                    errRef.set(runCatching { session.connectAndStart(80, 24) }.exceptionOrNull())
                    finished.countDown()
                }.apply { start() }

            assertTrue(peerAccepted.await(3, TimeUnit.SECONDS), "应先完成 TCP 建连进入阻塞握手")
            val t0 = System.currentTimeMillis()
            session.close()

            assertTrue(finished.await(2, TimeUnit.SECONDS), "close() 应立即强关底层 socket 打断阻塞握手")
            val elapsed = System.currentTimeMillis() - t0
            assertNotNull(errRef.get())
            assertTrue(elapsed < 2_000L, "打断耗时应远小于 15s 超时，实际 ${elapsed}ms")
            connectThread.join(1_000)
        } finally {
            runCatching { accepted.get()?.close() }
            runCatching { server.close() }
            acceptThread.join(1_000)
        }
    }

    @Test
    fun connectFallsBackToNextCandidateWhenFirstAddressFailsTcp() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val secondReached = CountDownLatch(1)
        val acceptThread =
            Thread {
                runCatching {
                    server.accept().use { sock ->
                        secondReached.countDown()
                        // 立即发非 SSH 响应让 KEX 迅速退出，证明确实连到了第二个候选地址
                        sock.getOutputStream().write("NOT-SSH\r\n".toByteArray())
                        sock.getOutputStream().flush()
                    }
                }
            }.apply { start() }

        val attempted = CopyOnWriteArrayList<String>()
        val firstAddr = InetAddress.getByName("127.0.0.2")
        val secondAddr = InetAddress.getByName("127.0.0.1")

        // 模拟首地址不可达（立即抛 IOException），次地址放行到真实 ServerSocket
        val stubFactory =
            object : SocketFactory() {
                override fun createSocket(): Socket =
                    object : Socket() {
                        override fun connect(
                            endpoint: SocketAddress?,
                            timeout: Int,
                        ) {
                            val inet = endpoint as? InetSocketAddress
                            val ip = inet?.address?.hostAddress ?: ""
                            attempted.add(ip)
                            if (ip == "127.0.0.2") {
                                throw IOException("simulated stale address unreachable")
                            }
                            super.connect(endpoint, timeout)
                        }
                    }

                override fun createSocket(
                    host: String,
                    port: Int,
                ): Socket = throw UnsupportedOperationException()

                override fun createSocket(
                    host: String,
                    port: Int,
                    localHost: InetAddress,
                    localPort: Int,
                ): Socket = throw UnsupportedOperationException()

                override fun createSocket(
                    host: InetAddress,
                    port: Int,
                ): Socket = throw UnsupportedOperationException()

                override fun createSocket(
                    address: InetAddress,
                    port: Int,
                    localAddress: InetAddress,
                    localPort: Int,
                ): Socket = throw UnsupportedOperationException()
            }

        try {
            val session =
                SshSessionSshj(
                    connection =
                        SshConnection(
                            host = "mac.tue.dev",
                            port = server.localPort,
                            username = "test",
                            connectTimeoutMillis = 5_000L,
                        ),
                    callbacks = noopCallbacks(),
                    readTimeoutMs = 0L,
                )
            session.targetResolver = { _, _, _ ->
                AndroidNetworkResolver.ResolvedTarget(stubFactory, listOf(firstAddr, secondAddr))
            }

            runCatching { session.connectAndStart(80, 24) }
            assertTrue(secondReached.await(3, TimeUnit.SECONDS), "首地址失败后应自动回退连接第二地址")
            assertEquals(listOf("127.0.0.2", "127.0.0.1"), attempted.toList())
        } finally {
            runCatching { server.close() }
            acceptThread.join(1_000)
        }
    }
}
