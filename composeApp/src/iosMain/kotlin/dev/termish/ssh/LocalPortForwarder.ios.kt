@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.termish.ssh

import kotlin.concurrent.AtomicInt
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import platform.posix.AF_INET
import platform.posix.INADDR_LOOPBACK
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_REUSEADDR
import platform.posix.accept
import platform.posix.bind
import platform.posix.close
import platform.posix.getsockname
import platform.posix.listen
import platform.posix.read
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.write

private fun htonsLocal(port: Int): UShort = (((port and 0xFF) shl 8) or ((port ushr 8) and 0xFF)).toUShort()

private fun ntohsLocal(port: UShort): Int {
    val v = port.toInt()
    return ((v and 0xFF) shl 8) or ((v ushr 8) and 0xFF)
}

private fun htonlLocal(v: UInt): UInt =
    ((v and 0xFFu) shl 24) or
        ((v and 0xFF00u) shl 8) or
        ((v and 0xFF0000u) shr 8) or
        ((v and 0xFF000000u) shr 24)

actual fun startLocalPortForward(
    localPort: Int,
    openChannel: () -> SshExecChannel?,
): LocalPortForwardHandle {
    val serverFd = socket(AF_INET, SOCK_STREAM, 0)
    if (serverFd < 0) throw SshException("Failed to create local forward socket")

    val boundPort =
        memScoped {
            val one = alloc<kotlinx.cinterop.IntVar>()
            one.value = 1
            setsockopt(serverFd, SOL_SOCKET, SO_REUSEADDR, one.ptr, sizeOf<kotlinx.cinterop.IntVar>().convert())

            val addr = alloc<sockaddr_in>()
            addr.sin_family = AF_INET.convert()
            addr.sin_port = htonsLocal(localPort)
            addr.sin_addr.s_addr = htonlLocal(INADDR_LOOPBACK.toUInt())

            if (bind(serverFd, addr.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) != 0) {
                close(serverFd)
                throw SshException("Failed to bind 127.0.0.1:$localPort")
            }
            if (listen(serverFd, 16) != 0) {
                close(serverFd)
                throw SshException("Failed to listen on 127.0.0.1:$localPort")
            }
            val actualAddr = alloc<sockaddr_in>()
            val addrLen = alloc<socklen_tVar>()
            addrLen.value = sizeOf<sockaddr_in>().convert()
            if (getsockname(serverFd, actualAddr.ptr.reinterpret<sockaddr>(), addrLen.ptr) != 0) {
                close(serverFd)
                throw SshException("Failed to query bound port")
            }
            ntohsLocal(actualAddr.sin_port)
        }

    val closed = AtomicInt(0)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    scope.launch {
        while (closed.value == 0) {
            val clientFd = accept(serverFd, null, null)
            if (clientFd < 0) break
            launch {
                val channel = openChannel()
                if (channel == null) {
                    close(clientFd)
                    return@launch
                }
                val r2l =
                    launch {
                        try {
                            while (closed.value == 0) {
                                val chunk = channel.read() ?: break
                                if (chunk.isNotEmpty()) {
                                    chunk.usePinned { pinned ->
                                        var written = 0
                                        while (written < chunk.size && closed.value == 0) {
                                            val n =
                                                write(
                                                    clientFd,
                                                    pinned.addressOf(written),
                                                    (chunk.size - written).convert(),
                                                ).toInt()
                                            if (n <= 0) return@usePinned
                                            written += n
                                        }
                                    }
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                try {
                    val buf = ByteArray(16 * 1024)
                    buf.usePinned { pinned ->
                        while (closed.value == 0) {
                            val n = read(clientFd, pinned.addressOf(0), buf.size.convert()).toInt()
                            if (n <= 0) break
                            channel.write(if (n == buf.size) buf.copyOf() else buf.copyOf(n))
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    r2l.cancel()
                    runCatching { channel.close() }
                    close(clientFd)
                }
            }
        }
    }

    return object : LocalPortForwardHandle {
        override val localPort: Int = boundPort

        override fun close() {
            if (!closed.compareAndSet(0, 1)) return
            close(serverFd)
            scope.cancel()
        }
    }
}
