package dev.termish.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.termish.data.Host
import dev.termish.data.HostRepository
import dev.termish.ssh.AuthPrompt
import dev.termish.ssh.HostKeyInfo
import dev.termish.ssh.SshSession
import dev.termish.util.ioDispatcher
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val WORKSPACE_REFRESH_MS = 5_000L

internal fun validHerdrAddress(value: String): Boolean = value.isNotEmpty() && value == HerdrCoreManager.sanitizeAddress(value) && !value.startsWith('-')

internal val Host.displayName: String get() = name.ifBlank { hostname }

internal data class WorkspaceTarget(
    val host: Host,
    val item: HerdrTerminalItem,
) {
    val title get() = "${item.spaceName} / ${item.tabName}"
    val attention get() = item.effectiveStatus.lowercase() in setOf("blocked", "error")

    fun matches(candidate: HerdrTerminalItem): Boolean =
        item.address == candidate.address &&
            (item.spaceId.isEmpty() || item.spaceId == candidate.spaceId) &&
            (item.tabId.isEmpty() || item.tabId == candidate.tabId)
}

internal data class WorkspaceSnapshot(
    val items: List<HerdrTerminalItem> = emptyList(),
    val failure: String? = null,
    val loading: Boolean = false,
)

internal fun workspaceTargets(
    hosts: List<Host>,
    snapshots: Map<String, WorkspaceSnapshot>,
    hostId: String?,
    query: String,
): List<WorkspaceTarget> =
    hosts.filter { hostId == null || it.id == hostId }.flatMap { host ->
        snapshots[host.id]
            ?.takeIf { it.failure == null }
            ?.items
            .orEmpty()
            .distinctBy { it.address }
            .filter {
                query.isBlank() ||
                    listOf(host.displayName, host.hostname, it.agent, it.where, it.cwd, it.tabName)
                        .any { name -> name.contains(query.trim(), ignoreCase = true) }
            }.map { WorkspaceTarget(host, it) }
    }

private fun Host.sameEndpoint(other: Host): Boolean =
    id == other.id &&
        hostname == other.hostname &&
        port == other.port &&
        username == other.username &&
        jumpHostId == other.jumpHostId &&
        authMethod == other.authMethod

/** 用户打开的只读 SSH 由根页面持有，切页只暂停刷新。终端连接归 SessionManager 管理。 */
internal class WorkspaceState(
    private val scope: CoroutineScope,
    private val clock: TimeSource = TimeSource.Monotonic,
) {
    private class Attempt(
        val host: Host,
    ) {
        var closed = false
    }

    private class Control(
        val host: Host,
        val session: SshSession,
    )

    var selectedHost by mutableStateOf<String?>(null)
    var connections by mutableStateOf(false)
    var query by mutableStateOf("")
    var busy by mutableStateOf(false)
    private var pending by mutableStateOf<Attempt?>(null)
    val connecting get() = pending?.host?.id
    val snapshots = mutableStateMapOf<String, WorkspaceSnapshot>()
    private val controls = mutableStateMapOf<String, Control>()

    private class Sample(
        val host: Host,
        var source: SshSession?,
        val readAt: TimeMark,
    )

    // 时间戳不参与界面状态。同一份列表更新时无需重绘所有项目。
    private val samples = mutableMapOf<String, Sample>()
    private val inspections = mutableMapOf<SshSession, Deferred<Result<List<HerdrTerminalItem>>>>()

    // 轮询和点击可能同时需要刷新。一次读请求归工作区持有，切页只取消等待者。
    suspend fun inspect(source: SshSession): List<HerdrTerminalItem> {
        val request =
            inspections.getOrPut(source) {
                scope.async(start = CoroutineStart.LAZY) {
                    try {
                        runCatching { HerdrCoreManager.inspectTerminals(source) }
                    } finally {
                        inspections.remove(source)
                    }
                }
            }
        return request.await().getOrThrow()
    }

    // 仅保留当前连接最后预览的一屏文本，不写入设备存储。
    private class Preview(
        val target: WorkspaceTarget,
        val source: SshSession,
        val text: String,
        val at: TimeMark,
    )

    private var preview: Preview? = null

    fun rememberPreview(
        target: WorkspaceTarget,
        source: SshSession,
        text: String,
    ) {
        preview = Preview(target, source, text.takeLast(32_768), clock.markNow())
    }

    fun previewText(
        target: WorkspaceTarget,
        source: SshSession?,
    ): String? =
        preview
            ?.takeIf {
                it.source === source &&
                    it.target.host.sameEndpoint(target.host) &&
                    it.target.matches(target.item) &&
                    it.at.elapsedNow().inWholeMilliseconds < WORKSPACE_REFRESH_MS
            }?.text

    fun update(
        host: Host,
        source: SshSession,
        rows: List<HerdrTerminalItem>,
    ) {
        preview?.let {
            if (it.target.host.id == host.id && (it.source !== source || rows.none(it.target::matches))) preview = null
        }
        // 终端和切换菜单也会提供列表，沿用只读查询对目标地址的校验。
        snapshots[host.id] = WorkspaceSnapshot(rows.filter { validHerdrAddress(it.address) }.distinctBy { it.address })
        samples[host.id] = Sample(host, source, clock.markNow())
    }

    fun refreshIn(
        host: Host,
        source: SshSession,
    ): Long {
        val sample = samples[host.id] ?: return 0
        if (sample.source !== source || !sample.host.sameEndpoint(host) || snapshots[host.id]?.failure != null) return 0
        return (WORKSPACE_REFRESH_MS - sample.readAt.elapsedNow().inWholeMilliseconds).coerceAtLeast(0)
    }

    /** 直接回到已附着的 pane，或复用最近一次轮询。预览接管始终重新核对。 */
    fun canReuse(
        target: WorkspaceTarget,
        source: SshSession,
        fromPreview: Boolean,
        alreadyAttached: Boolean = false,
    ): Boolean {
        if (fromPreview) return false
        if (alreadyAttached) return true
        return refreshIn(target.host, source) > 0 &&
            snapshots[target.host.id]?.items?.any(target::matches) == true
    }

    fun source(
        host: Host,
        controllers: List<TerminalController>,
    ): SshSession? =
        control(host) ?: controllers
            .lastOrNull {
                it.launchHerdrApp &&
                    it.host.sameEndpoint(host) &&
                    it.status == ConnStatus.CONNECTED &&
                    it.session?.isActive() == true
            }?.session

    fun control(host: Host): SshSession? = controls[host.id]?.takeIf { it.host.sameEndpoint(host) }?.session

    /** 仅清理配置失效、已删除或已由同一台主机的 Herdr 终端接管的连接。 */
    fun reconcile(
        hosts: List<Host>,
        attached: List<Host>,
    ) {
        val current = hosts.associateBy { it.id }
        val owned = controls.values.map { it.host } + listOfNotNull(pending?.host)
        for (host in owned) {
            if (current[host.id]?.sameEndpoint(host) != true) {
                release(host.id)
            } else if (attached.any(host::sameEndpoint)) {
                // 接管只替换 SSH。终端首次同步前，保留原列表用于返回时立即显示。
                if (connecting == host.id) pending = null
                controls.remove(host.id)?.let { control ->
                    if (preview?.source === control.session) preview = null
                    val sample = samples[host.id]
                    if (sample != null && sample.source === control.session) sample.source = null
                    HerdrCoreManager.closeAuthOnlySession(control.session)
                }
            }
        }
        for (sample in samples.values.toList()) {
            val host = sample.host
            if (current[host.id]?.sameEndpoint(host) != true || (control(host) == null && attached.none(host::sameEndpoint))) {
                samples.remove(host.id)
                snapshots.remove(host.id)
                if (preview?.target?.host?.id == host.id) preview = null
            }
        }
        if (selectedHost != null && selectedHost !in current) selectedHost = null
    }

    fun release(id: String) {
        if (preview?.target?.host?.id == id) preview = null
        if (connecting == id) pending = null
        samples.remove(id)
        snapshots.remove(id)
        controls.remove(id)?.let { HerdrCoreManager.closeAuthOnlySession(it.session) }
    }

    fun dispose() {
        pending = null
        preview = null
        inspections.values.toList().forEach { it.cancel() }
        inspections.clear()
        controls.keys.toList().forEach(::release)
        samples.clear()
        snapshots.clear()
    }

    suspend fun connect(
        host: Host,
        repository: HostRepository,
        onAuth: suspend (AuthPrompt) -> List<String>?,
        confirmHost: (HostKeyInfo) -> Boolean,
    ) {
        if (pending != null || host.id in controls) return
        val attempt = Attempt(host)
        pending = attempt
        snapshots[host.id] = WorkspaceSnapshot(loading = true)
        var opened: SshSession? = null
        try {
            withContext(ioDispatcher()) {
                opened =
                    HerdrCoreManager.openAuthOnlySession(host, repository, onAuth, confirmHost) { closed ->
                        // Android 的只读连接没有 shell，不能用终端的 isActive 判断断线。
                        scope.launch {
                            attempt.closed = true
                            if (controls[host.id]?.session === closed) {
                                controls.remove(host.id)
                                if (preview?.source === closed) preview = null
                                samples.remove(host.id)
                                snapshots[host.id] = WorkspaceSnapshot(failure = "SSH")
                            }
                        }
                    }
            }
            if (pending !== attempt) return
            check(!attempt.closed) { "SSH" }
            controls[host.id] = Control(host, checkNotNull(opened))
            opened = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (pending === attempt) snapshots[host.id] = WorkspaceSnapshot(failure = e.message.orEmpty())
        } finally {
            if (pending === attempt) pending = null
            val unused = opened
            if (unused != null) withContext(NonCancellable + ioDispatcher()) { unused.close() }
        }
    }
}
