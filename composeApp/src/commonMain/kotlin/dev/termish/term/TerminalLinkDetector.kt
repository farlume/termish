package dev.termish.term

/** 终端点击命中的可交互目标。 */
sealed interface TerminalTapTarget {
    data class Url(
        val url: String,
    ) : TerminalTapTarget

    data class FilePath(
        val path: String,
    ) : TerminalTapTarget
}

/** 从终端单行文本与点击列号识别 OSC 8 链接、普通 HTTP(S) URL 或远端文件路径。 */
object TerminalLinkDetector {
    private val URL_REGEX = Regex("""https?://[^\s<>"'`\])},;]+""", RegexOption.IGNORE_CASE)
    private val LINE_COL_SUFFIX = Regex(""":\d+(?::\d+)?$""")

    fun detectAt(
        line: TerminalLine,
        col: Int,
    ): TerminalTapTarget? {
        if (col !in line.cells.indices) return null
        val cell = line.cells[col]

        // 1. OSC 8 显式超链接优先
        val oscLink = cell.link
        if (!oscLink.isNullOrBlank()) {
            val lower = oscLink.lowercase()
            if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")) {
                return TerminalTapTarget.Url(oscLink)
            }
            if (lower.startsWith("file://")) {
                val path = parseFileUri(oscLink)
                if (path != null) return TerminalTapTarget.FilePath(path)
            }
        }

        // 构建行文本与字符 -> 列映射
        val sb = StringBuilder()
        val charCols = IntArray(line.cells.size * 2 + 16)
        var targetCharIdx = -1
        var charCount = 0
        for (c in line.cells.indices) {
            val cl = line.cells[c]
            if (cl.isWideTail) continue
            val cp = cl.codePoint
            val colEnd = if (c + 1 < line.cells.size && line.cells[c + 1].isWideTail) c + 1 else c
            if (cp <= 0xFFFF) {
                if (charCount < charCols.size) {
                    charCols[charCount] = c
                }
                if (targetCharIdx < 0 && col in c..colEnd) {
                    targetCharIdx = charCount
                }
                sb.append(cp.toChar())
                charCount++
            } else {
                val x = cp - 0x10000
                val hi = (0xD800 + (x shr 10)).toChar()
                val lo = (0xDC00 + (x and 0x3FF)).toChar()
                if (charCount + 1 < charCols.size) {
                    charCols[charCount] = c
                    charCols[charCount + 1] = c
                }
                if (targetCharIdx < 0 && col in c..colEnd) {
                    targetCharIdx = charCount
                }
                sb.append(hi).append(lo)
                charCount += 2
            }
        }
        if (targetCharIdx < 0 || sb.isEmpty()) return null
        val rowText = sb.toString()

        // 2. 普通 HTTP(S) URL
        for (match in URL_REGEX.findAll(rowText)) {
            if (targetCharIdx in match.range) {
                val cleaned = match.value.trimEnd('.', ',', ';', ':', '!', '?', ')')
                if (cleaned.length > "https://".length) {
                    return TerminalTapTarget.Url(cleaned)
                }
            }
        }

        // 3. 文件路径 token
        if (rowText[targetCharIdx].isWhitespace()) return null
        var start = targetCharIdx
        while (start > 0 && !isPathDelimiter(rowText[start - 1])) start--
        var end = targetCharIdx
        while (end < rowText.length - 1 && !isPathDelimiter(rowText[end + 1])) end++
        val rawToken =
            rowText
                .substring(start, end + 1)
                .trim('"', '\'', '`', '(', ')', '[', ']', '{', '}', '<', '>', ',', ';')
        if (rawToken.isEmpty()) return null

        val withoutLineCol = LINE_COL_SUFFIX.replace(rawToken, "")
        if (looksLikeFilePath(withoutLineCol)) {
            return TerminalTapTarget.FilePath(withoutLineCol)
        }
        return null
    }

    /** 将识别到的路径与当前工作目录解析为规范化的远端路径。 */
    fun resolveRemotePath(
        rawPath: String,
        workdir: String?,
    ): String? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("~/") || trimmed == "~") return trimmed
        val combined =
            when {
                trimmed.startsWith("/") -> trimmed
                !workdir.isNullOrBlank() -> "${workdir.trimEnd('/')}/$trimmed"
                else -> return null
            }
        return normalizePosixPath(combined)
    }

    private fun parseFileUri(uri: String): String? {
        val rest = uri.substringAfter("file://", "")
        if (rest.isEmpty()) return null
        // file:///path/to/file 或 file://hostname/path/to/file
        val slash = rest.indexOf('/')
        if (slash < 0) return null
        return rest.substring(slash).takeIf { it.isNotEmpty() }
    }

    private fun isPathDelimiter(ch: Char): Boolean = ch.isWhitespace() || ch in "\"'`()[]{}<>|;,"

    private fun looksLikeFilePath(token: String): Boolean {
        if (token.length < 2) return false
        if (token.contains("://")) return false
        // 绝对路径 /a/b 或 ~/a/b 或 ./a 或 ../a
        if (token.startsWith("/") && token.length > 1 && !token.startsWith("//")) return true
        if (token.startsWith("~/") || token.startsWith("./") || token.startsWith("../")) return true
        // 相对路径：必须含 '/' 且不含非法字符，如 src/main/App.kt
        if ('/' in token && !token.startsWith("-") && !token.endsWith(":")) {
            val segments = token.split('/').filter { it.isNotEmpty() }
            if (segments.size >= 2 && segments.all { seg -> seg.all { it.isLetterOrDigit() || it in "._-+@" } }) {
                return true
            }
        }
        return false
    }

    private fun normalizePosixPath(path: String): String {
        val parts = ArrayDeque<String>()
        for (seg in path.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeLast()
                else -> parts.addLast(seg)
            }
        }
        return "/" + parts.joinToString("/")
    }
}
