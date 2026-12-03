package dev.termish.ssh

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

actual fun startLocalPortForward(
    localPort: Int,
    openChannel: () -> SshExecChannel?,
): LocalPortForwardHandle {
    val server = ServerSocket(localPort, 16, InetAddress.getByName("127.0.0.1"))
    val closed = AtomicBoolean(false)
    val activeSockets = CopyOnWriteArrayList<Socket>()

    val acceptThread =
        Thread(
            {
                while (!closed.get()) {
                    val client =
                        try {
                            server.accept()
                        } catch (_: Exception) {
                            break
                        }
                    activeSockets.add(client)
                    Thread(
                        {
                            val channel = openChannel()
                            if (channel == null) {
                                runCatching { client.close() }
                                activeSockets.remove(client)
                                return@Thread
                            }
                            val pumpFromRemote =
                                Thread(
                                    {
                                        try {
                                            val out = client.getOutputStream()
                                            while (!closed.get()) {
                                                val chunk = channel.read() ?: break
                                                if (chunk.isNotEmpty()) {
                                                    out.write(chunk)
                                                    out.flush()
                                                }
                                            }
                                        } catch (_: Exception) {
                                        } finally {
                                            runCatching { client.shutdownOutput() }
                                        }
                                    },
                                    "termish-fwd-r2l",
                                ).apply {
                                    isDaemon = true
                                    start()
                                }
                            try {
                                val input = client.getInputStream()
                                val buf = ByteArray(16 * 1024)
                                while (!closed.get()) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    channel.write(if (n == buf.size) buf.copyOf() else buf.copyOf(n))
                                }
                            } catch (_: Exception) {
                            } finally {
                                runCatching { channel.close() }
                                runCatching { client.close() }
                                activeSockets.remove(client)
                                runCatching { pumpFromRemote.join(500) }
                            }
                        },
                        "termish-fwd-conn",
                    ).apply {
                        isDaemon = true
                        start()
                    }
                }
            },
            "termish-fwd-accept-${server.localPort}",
        ).apply {
            isDaemon = true
            start()
        }

    return object : LocalPortForwardHandle {
        override val localPort: Int = server.localPort

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { server.close() }
            for (s in activeSockets) {
                runCatching { s.close() }
            }
            activeSockets.clear()
            acceptThread.interrupt()
        }
    }
}
