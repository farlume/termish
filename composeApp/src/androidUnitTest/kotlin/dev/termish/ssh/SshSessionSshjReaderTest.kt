package dev.termish.ssh

import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.delay

class SshSessionSshjReaderTest {
    @Test
    fun backpressureOnStdoutDoesNotDeadlockAgainstBlockingStderr() {
        val outPipeOut = PipedOutputStream()
        val outPipeIn = PipedInputStream(outPipeOut, 64 * 1024)
        // 模拟 PTY shell 的 stderr：连接一直打开但不写入任何字节，read() 永久阻塞直到通道关闭
        val errPipeOut = PipedOutputStream()
        val errPipeIn = PipedInputStream(errPipeOut)

        val closeGate = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val receivedBytes = AtomicInteger(0)
        val expectedBytes = 200 * 64
        val allReceived = CountDownLatch(1)

        val session =
            SshSessionSshj(
                connection = SshConnection(host = "127.0.0.1", port = 22, username = "test"),
                callbacks =
                    object : SshCallbacks {
                        override suspend fun onOutput(data: ByteArray) {
                            // 模拟高速输出填满 outputQueue 触发背压挂起
                            delay(1)
                            if (receivedBytes.addAndGet(data.size) >= expectedBytes) {
                                allReceived.countDown()
                            }
                        }

                        override suspend fun onStderr(data: ByteArray) = Unit

                        override fun onExitStatus(status: Int) = Unit

                        override fun onClosed(reason: String?) {
                            closedLatch.countDown()
                        }

                        override suspend fun onPrompt(prompt: AuthPrompt): List<String>? = null

                        override fun verifyHostKey(hostKey: HostKeyInfo): Boolean = true
                    },
            )

        session.startStreamReaders(
            stdout = outPipeIn,
            stderr = errPipeIn,
            awaitClose = { closeGate.await(5, TimeUnit.SECONDS) },
        )

        val chunk = ByteArray(64) { 'A'.code.toByte() }
        repeat(200) {
            outPipeOut.write(chunk)
            outPipeOut.flush()
        }

        // 旧实现（limitedParallelism(1)）在第 1 次 onOutput 挂起时就会切到阻塞的 stderr.read() 永久死锁
        assertTrue(
            allReceived.await(5, TimeUnit.SECONDS),
            "stdout 在背压挂起后被阻塞的 stderr reader 饿死，仅收到 ${receivedBytes.get()}/$expectedBytes 字节",
        )
        assertEquals(expectedBytes, receivedBytes.get())

        outPipeOut.close()
        errPipeOut.close()
        closeGate.countDown()
        assertTrue(closedLatch.await(3, TimeUnit.SECONDS), "通道关闭后应正常触发 onClosed")
    }
}
