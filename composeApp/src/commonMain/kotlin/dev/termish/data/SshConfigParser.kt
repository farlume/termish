package dev.termish.data

/** 解析 `~/.ssh/config` 得到的单条主机配置。 */
data class ParsedSshConfigHost(
    val alias: String,
    val hostname: String,
    val port: Int = 22,
    val username: String = "root",
    val identityFile: String? = null,
    val proxyJump: String? = null,
)

/**
 * 纯 Kotlin `~/.ssh/config` 解析器：
 * 支持 `Host`、`HostName`、`User`、`Port`、`IdentityFile`、`ProxyJump`；
 * 自动忽略注释、空行与通配符块（如 `Host *`）。
 */
object SshConfigParser {
    fun parse(configText: String): List<ParsedSshConfigHost> {
        val result = mutableListOf<ParsedSshConfigHost>()
        var currentAliases: List<String> = emptyList()
        var hostname: String? = null
        var port: Int? = null
        var user: String? = null
        var identityFile: String? = null
        var proxyJump: String? = null

        fun flush() {
            for (alias in currentAliases) {
                if (alias.contains('*') || alias.contains('?') || alias.startsWith('!')) continue
                val effectiveHost = hostname?.takeIf { it.isNotBlank() } ?: alias
                result.add(
                    ParsedSshConfigHost(
                        alias = alias,
                        hostname = effectiveHost,
                        port = port ?: 22,
                        username = user?.takeIf { it.isNotBlank() } ?: "root",
                        identityFile = identityFile,
                        proxyJump = proxyJump,
                    ),
                )
            }
        }

        for (rawLine in configText.lines()) {
            val line = stripComment(rawLine).trim()
            if (line.isEmpty()) continue
            val (key, value) = splitKeyValue(line) ?: continue
            when (key.lowercase()) {
                "host" -> {
                    flush()
                    currentAliases = value.split(Regex("\\s+")).filter { it.isNotBlank() }
                    hostname = null
                    port = null
                    user = null
                    identityFile = null
                    proxyJump = null
                }
                "hostname" -> if (hostname == null) hostname = value
                "port" -> if (port == null) port = value.toIntOrNull()?.takeIf { it in 1..65535 }
                "user" -> if (user == null) user = value
                "identityfile" -> if (identityFile == null) identityFile = value
                "proxyjump" -> if (proxyJump == null) proxyJump = value
            }
        }
        flush()
        return result
    }

    /** 将解析结果转为可保存的 [Host] 列表，并自动关联同一批导入中的 ProxyJump 跳板机 ID。 */
    fun toHosts(
        parsed: List<ParsedSshConfigHost>,
        existingHosts: List<Host> = emptyList(),
        nowMs: Long = 0L,
    ): List<Host> {
        val idByAlias = HashMap<String, String>()
        for (h in existingHosts) {
            idByAlias[h.name] = h.id
        }
        val assignedIds = parsed.map { it to newId() }
        for ((p, id) in assignedIds) {
            idByAlias[p.alias] = id
        }
        return assignedIds.map { (p, id) ->
            val jumpAlias =
                p.proxyJump
                    ?.substringBefore(',')
                    ?.trim()
                    ?.substringAfter('@')
            val jumpId = jumpAlias?.let { idByAlias[it] }?.takeIf { it != id }
            Host(
                id = id,
                name = p.alias,
                hostname = p.hostname,
                port = p.port,
                username = p.username,
                authMethod =
                    if (p.identityFile != null) {
                        HostAuthMethod.KEY_OR_PASSWORD
                    } else {
                        HostAuthMethod.PASSWORD
                    },
                createdAt = nowMs,
                jumpHostId = jumpId,
            )
        }
    }

    private fun stripComment(line: String): String {
        val idx = line.indexOf('#')
        return if (idx >= 0) line.substring(0, idx) else line
    }

    private fun splitKeyValue(line: String): Pair<String, String>? {
        val eq = line.indexOf('=')
        val ws = line.indexOfFirst { it.isWhitespace() }
        val sep =
            when {
                eq > 0 && (ws < 0 || eq < ws) -> eq
                ws > 0 -> ws
                else -> return null
            }
        val key = line.substring(0, sep).trim()
        val value = line.substring(sep + 1).trim().trim('"', '\'')
        if (key.isEmpty() || value.isEmpty()) return null
        return key to value
    }
}
