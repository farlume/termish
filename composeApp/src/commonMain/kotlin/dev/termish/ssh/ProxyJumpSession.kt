package dev.termish.ssh

/**
 * ProxyJump 会话包装器：代理所有 [SshSession] 调用至目标会话，
 * 关闭时一并释放本地转发句柄与跳板机 SSH 会话。
 */
class ProxyJumpSession(
    private val target: SshSession,
    private val forward: LocalPortForwardHandle,
    private val jumpSession: SshSession,
) : SshSession by target {
    override fun close() {
        runCatching { target.close() }
        runCatching { forward.close() }
        runCatching { jumpSession.close() }
    }
}
