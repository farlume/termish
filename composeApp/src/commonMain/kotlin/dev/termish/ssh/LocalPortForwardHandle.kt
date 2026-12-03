package dev.termish.ssh

/** 活跃的本地 TCP 端口转发句柄（监听 127.0.0.1:[localPort] 并经 SSH direct-tcpip 转发）。 */
interface LocalPortForwardHandle {
    val localPort: Int

    fun close()
}

/**
 * 在本机回环地址 `127.0.0.1` 绑定 [localPort]（0 表示由系统分配临时端口），
 * 每收到一条本地 TCP 连接就调用 [openChannel] 建立远端 direct-tcpip 通道并双向转发。
 */
expect fun startLocalPortForward(
    localPort: Int,
    openChannel: () -> SshExecChannel?,
): LocalPortForwardHandle
