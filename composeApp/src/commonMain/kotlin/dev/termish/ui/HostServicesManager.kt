package dev.termish.ui

import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.data.SECRET_SERVICE
import dev.termish.data.SecretStore
import dev.termish.data.secretAccountFor
import dev.termish.ssh.AuthPrompt
import dev.termish.ssh.HostKeyInfo
import dev.termish.ssh.SshCallbacks
import dev.termish.ssh.SshConnection
import dev.termish.ssh.SshSession
import dev.termish.ssh.createSshSession
import dev.termish.util.ioDispatcher
import kotlinx.coroutines.withContext

/** 单项宿主机服务状态快照。 */
data class RemoteServiceInfo(
    val installed: Boolean = false,
    val running: Boolean = false,
    val version: String = "",
    val path: String = "",
    val permissionNote: String = "",
)

/** 宿主机全部托管服务状态汇总。 */
data class HostServicesSnapshot(
    val screen: RemoteServiceInfo = RemoteServiceInfo(),
    val herdr: RemoteServiceInfo = RemoteServiceInfo(),
    val mosh: RemoteServiceInfo = RemoteServiceInfo(),
    val osName: String = "",
)

enum class ManagedServiceKind {
    SCREEN,
    HERDR,
    MOSH,
}

object HostServicesManager {
    private const val PROBE_SCRIPT =
        """
        export PATH="${'$'}HOME/.local/bin:${'$'}HOME/.cargo/bin:/opt/homebrew/bin:/usr/local/bin:${'$'}PATH"
        echo "OS:${'$'}(uname -s 2>/dev/null || echo unknown)"

        # Screen service
        SCREEN_INSTALLED=0
        SCREEN_RUNNING=0
        SCREEN_VER=""
        SCREEN_PATH=""
        SCREEN_PERM=""
        if [ -f "${'$'}HOME/.termish-screen/relay.py" ] || [ -x "${'$'}HOME/.termish-screen/termish-screen" ] || [ -d "${'$'}HOME/Applications/Termish Helper.app" ]; then
          SCREEN_INSTALLED=1
          SCREEN_PATH="${'$'}HOME/.termish-screen"
          [ -f "${'$'}HOME/.termish-screen/version" ] && SCREEN_VER="${'$'}(cat "${'$'}HOME/.termish-screen/version" 2>/dev/null | head -n1)"
        fi
        if pgrep -f 'termish-screen|Termish Helper|relay\.py' >/dev/null 2>&1; then
          SCREEN_RUNNING=1
        fi
        if [ "${'$'}(uname -s 2>/dev/null)" = "Darwin" ]; then
          HELPER="${'$'}HOME/Applications/Termish Helper.app/Contents/MacOS/Termish Helper"
          [ -x "${'$'}HELPER" ] && SCREEN_PERM="${'$'}("${'$'}HELPER" --display-state 2>&1 | tr '\n' ' ' | cut -c1-120)"
        fi
        echo "SCREEN:${'$'}SCREEN_INSTALLED|${'$'}SCREEN_RUNNING|${'$'}SCREEN_VER|${'$'}SCREEN_PATH|${'$'}SCREEN_PERM"

        # Herdr
        HERDR_BIN="${'$'}(command -v herdr 2>/dev/null || true)"
        if [ -n "${'$'}HERDR_BIN" ]; then
          HERDR_VER="${'$'}("${'$'}HERDR_BIN" --version 2>/dev/null | head -n1 || true)"
          echo "HERDR:1|0|${'$'}HERDR_VER|${'$'}HERDR_BIN|"
        else
          echo "HERDR:0|0|||"
        fi

        # Mosh
        MOSH_BIN="${'$'}(command -v mosh-server 2>/dev/null || true)"
        if [ -n "${'$'}MOSH_BIN" ]; then
          MOSH_VER="${'$'}("${'$'}MOSH_BIN" --version 2>&1 | head -n1 || true)"
          echo "MOSH:1|0|${'$'}MOSH_VER|${'$'}MOSH_BIN|"
        else
          echo "MOSH:0|0|||"
        fi
        """

    /** 解析 [PROBE_SCRIPT] 输出为结构化状态（纯 Kotlin，可单测）。 */
    fun parseProbeOutput(output: String): HostServicesSnapshot {
        var osName = ""
        var screen = RemoteServiceInfo()
        var herdr = RemoteServiceInfo()
        var mosh = RemoteServiceInfo()

        fun parseLine(payload: String): RemoteServiceInfo {
            val parts = payload.split("|")
            return RemoteServiceInfo(
                installed = parts.getOrNull(0) == "1",
                running = parts.getOrNull(1) == "1",
                version = parts.getOrNull(2).orEmpty().trim(),
                path = parts.getOrNull(3).orEmpty().trim(),
                permissionNote = parts.getOrNull(4).orEmpty().trim(),
            )
        }

        for (raw in output.lines()) {
            val line = raw.trim()
            when {
                line.startsWith("OS:") -> osName = line.removePrefix("OS:").trim()
                line.startsWith("SCREEN:") -> screen = parseLine(line.removePrefix("SCREEN:"))
                line.startsWith("HERDR:") -> herdr = parseLine(line.removePrefix("HERDR:"))
                line.startsWith("MOSH:") -> mosh = parseLine(line.removePrefix("MOSH:"))
            }
        }
        return HostServicesSnapshot(screen = screen, herdr = herdr, mosh = mosh, osName = osName)
    }

    suspend fun probe(
        host: Host,
        repository: HostRepository,
    ): Result<HostServicesSnapshot> =
        runRemote(host, repository, PROBE_SCRIPT.trimIndent(), timeoutMs = 15_000).map { out ->
            parseProbeOutput(out)
        }

    suspend fun restartScreen(
        host: Host,
        repository: HostRepository,
    ): Result<String> {
        val cmd =
            """
            if [ "${'$'}(uname -s 2>/dev/null)" = "Darwin" ]; then
              UID_NUM=${'$'}(id -u)
              launchctl kickstart -k gui/${'$'}UID_NUM/dev.termish.screen-service 2>/dev/null || \
                pkill -f 'termish-screen|Termish Helper|relay\.py' 2>/dev/null || true
            else
              systemctl --user restart termish-screen.service 2>/dev/null || \
                pkill -f 'termish-screen|relay\.py' 2>/dev/null || true
            fi
            echo OK
            """.trimIndent()
        return runRemote(host, repository, cmd, timeoutMs = 15_000)
    }

    suspend fun uninstall(
        host: Host,
        repository: HostRepository,
        kind: ManagedServiceKind,
    ): Result<String> {
        val cmd =
            when (kind) {
                ManagedServiceKind.SCREEN ->
                    """
                    if [ "${'$'}(uname -s 2>/dev/null)" = "Darwin" ]; then
                      UID_NUM=${'$'}(id -u)
                      launchctl bootout gui/${'$'}UID_NUM/dev.termish.screen-service 2>/dev/null || true
                      rm -f "${'$'}HOME/Library/LaunchAgents/dev.termish.screen-service.plist"
                      rm -rf "${'$'}HOME/Applications/Termish Helper.app"
                    else
                      systemctl --user disable --now termish-screen.service 2>/dev/null || true
                      rm -f "${'$'}HOME/.config/systemd/user/termish-screen.service"
                      systemctl --user daemon-reload 2>/dev/null || true
                    fi
                    pkill -f 'termish-screen|Termish Helper|relay\.py' 2>/dev/null || true
                    rm -rf "${'$'}HOME/.termish-screen" "${'$'}HOME/.termish-screen.conf"
                    echo OK
                    """.trimIndent()
                ManagedServiceKind.HERDR ->
                    """
                    export PATH="${'$'}HOME/.local/bin:${'$'}HOME/.cargo/bin:/opt/homebrew/bin:/usr/local/bin:${'$'}PATH"
                    if command -v brew >/dev/null 2>&1 && brew list herdr >/dev/null 2>&1; then
                      brew uninstall herdr
                    elif command -v cargo >/dev/null 2>&1 && [ -x "${'$'}HOME/.cargo/bin/herdr" ]; then
                      cargo uninstall herdr || rm -f "${'$'}HOME/.cargo/bin/herdr"
                    else
                      BIN="${'$'}(command -v herdr 2>/dev/null || true)"
                      [ -n "${'$'}BIN" ] && rm -f "${'$'}BIN" || true
                    fi
                    echo OK
                    """.trimIndent()
                ManagedServiceKind.MOSH ->
                    """
                    export PATH="/opt/homebrew/bin:/usr/local/bin:${'$'}PATH"
                    if command -v brew >/dev/null 2>&1 && brew list mosh >/dev/null 2>&1; then
                      brew uninstall mosh
                    else
                      echo "Please uninstall mosh via your system package manager (e.g. sudo apt remove mosh)"
                    fi
                    """.trimIndent()
            }
        return runRemote(host, repository, cmd, timeoutMs = 30_000)
    }

    private suspend fun runRemote(
        host: Host,
        repository: HostRepository,
        command: String,
        timeoutMs: Long,
    ): Result<String> =
        withContext(ioDispatcher()) {
            runCatching {
                val settings = repository.loadSettings()
                val password = SecretStore.get(SECRET_SERVICE, secretAccountFor(host.id, "password"))
                val privateKey = SecretStore.get(SECRET_SERVICE, secretAccountFor(host.id, "privateKey"))
                val conn =
                    SshConnection(
                        host = host.hostname,
                        port = host.port,
                        username = host.username,
                        password = password,
                        privateKeyPem = privateKey,
                        keepAliveSeconds = settings.keepaliveSeconds,
                        terminalType = settings.terminalType,
                        connectTimeoutMillis = 15_000,
                    )
                val callbacks =
                    object : SshCallbacks {
                        override suspend fun onOutput(data: ByteArray) {}

                        override suspend fun onStderr(data: ByteArray) {}

                        override fun onExitStatus(status: Int) {}

                        override fun onClosed(reason: String?) {}

                        override suspend fun onPrompt(prompt: AuthPrompt): List<String>? = null

                        override fun verifyHostKey(hostKey: HostKeyInfo): Boolean {
                            val known = host.knownHostFingerprint
                            return known == null || known == hostKey.fingerprintSha256
                        }
                    }
                val session: SshSession = createSshSession(conn, callbacks)
                try {
                    session.connectAuthOnly() ?: error("SSH auth-only session unavailable")
                    session.runCommand(command, timeoutMs = timeoutMs) ?: error("Remote command failed")
                } finally {
                    runCatching { session.close() }
                }
            }
        }
}
