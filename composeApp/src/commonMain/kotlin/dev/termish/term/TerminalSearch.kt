package dev.termish.term

/** 终端搜索命中项：绝对行号与闭区间列范围 [startCol, endCol]。 */
data class TerminalSearchMatch(
    val absRow: Int,
    val startCol: Int,
    val endCol: Int,
)

/** 在终端当前屏与滚动历史中搜索文本，支持忽略大小写与宽字符列映射。 */
object TerminalSearch {
    fun search(
        buffer: TerminalBuffer,
        query: String,
        ignoreCase: Boolean = true,
        maxMatches: Int = 500,
    ): List<TerminalSearchMatch> {
        if (query.isEmpty()) return emptyList()
        val total = buffer.totalLines()
        val results = ArrayList<TerminalSearchMatch>()
        val sb = StringBuilder()
        val charToColStart = IntArray(buffer.cols * 2 + 16)
        val charToColEnd = IntArray(buffer.cols * 2 + 16)

        for (absRow in 0 until total) {
            val line = buffer.absLine(absRow)
            val cells = line.cells
            sb.clear()
            var charCount = 0
            for (col in cells.indices) {
                val cell = cells[col]
                if (cell.isWideTail) continue
                val cp = cell.codePoint
                val colEnd =
                    if (col + 1 < cells.size && cells[col + 1].isWideTail) {
                        col + 1
                    } else {
                        col
                    }
                if (cp <= 0xFFFF) {
                    if (charCount < charToColStart.size) {
                        charToColStart[charCount] = col
                        charToColEnd[charCount] = colEnd
                    }
                    sb.append(cp.toChar())
                    charCount++
                } else {
                    val x = cp - 0x10000
                    val hi = (0xD800 + (x shr 10)).toChar()
                    val lo = (0xDC00 + (x and 0x3FF)).toChar()
                    if (charCount + 1 < charToColStart.size) {
                        charToColStart[charCount] = col
                        charToColEnd[charCount] = colEnd
                        charToColStart[charCount + 1] = col
                        charToColEnd[charCount + 1] = colEnd
                    }
                    sb.append(hi).append(lo)
                    charCount += 2
                }
            }
            if (sb.length < query.length) continue
            val rowStr = sb.toString()
            var pos = 0
            while (pos <= rowStr.length - query.length) {
                val found = rowStr.indexOf(query, pos, ignoreCase = ignoreCase)
                if (found < 0) break
                val endIdx = found + query.length - 1
                if (found < charToColStart.size && endIdx < charToColEnd.size) {
                    results.add(
                        TerminalSearchMatch(
                            absRow = absRow,
                            startCol = charToColStart[found],
                            endCol = charToColEnd[endIdx],
                        ),
                    )
                    if (results.size >= maxMatches) return results
                }
                pos = found + 1
            }
        }
        return results
    }

    /** 计算使目标绝对行落在视口中间附近的 scrollOffset（0 = 底部最新）。 */
    fun scrollOffsetForRow(
        buffer: TerminalBuffer,
        absRow: Int,
    ): Int {
        val sb = buffer.scrollbackSize()
        if (sb <= 0) return 0
        val desiredStart = (absRow - buffer.rows / 3).coerceIn(0, sb)
        return (sb - desiredStart).coerceIn(0, sb)
    }
}
