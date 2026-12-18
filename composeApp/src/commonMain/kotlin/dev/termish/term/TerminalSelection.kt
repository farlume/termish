package dev.termish.term

/**
 * 文本选择：基于缓冲的绝对行坐标。用于终端内的长按/拖动选择与复制。
 */
class TerminalSelection(
    private val buffer: TerminalBuffer,
) {
    var startRow = 0
        private set
    var startCol = 0
        private set
    var endRow = 0
        private set
    var endCol = 0
        private set

    var isActive: Boolean = false
        private set

    fun start(
        row: Int,
        col: Int,
    ) {
        startRow = row
        startCol = col
        endRow = row
        endCol = col
        isActive = true
    }

    fun extend(
        row: Int,
        col: Int,
    ) {
        endRow = row
        endCol = col
    }

    fun clear() {
        isActive = false
    }

    fun contains(
        row: Int,
        col: Int,
    ): Boolean = columnsAt(row)?.contains(col) == true

    /** Highlight and clipboard must agree, including reverse drags and both halves of a CJK glyph. */
    fun columnsAt(row: Int): IntRange? {
        if (!isActive || row !in 0 until buffer.totalLines() || buffer.cols < 1) return null
        val (first, left, last, right) = normalized()
        if (row !in first..last) return null
        val cells = buffer.absLine(row).cells
        var start = if (row == first) left.coerceIn(0, cells.lastIndex) else 0
        var end = if (row == last) right.coerceIn(0, cells.lastIndex) else cells.lastIndex
        if (start > 0 && cells[start].isWideTail) start--
        if (end < cells.lastIndex && cells[end + 1].isWideTail) end++
        return start..end
    }

    private fun normalized(): SelectionBounds =
        if (startRow < endRow || (startRow == endRow && startCol <= endCol)) {
            SelectionBounds(startRow, startCol, endRow, endCol)
        } else {
            SelectionBounds(endRow, endCol, startRow, startCol)
        }

    fun selectedText(): String {
        if (!isActive) return ""
        val (r1, _, r2, _) = normalized()
        val sb = StringBuilder()
        var paragraphStart = true
        for (r in r1..minOf(r2, buffer.totalLines() - 1)) {
            if (r < 0) continue
            val line = buffer.absLine(r)
            val selected = columnsAt(r) ?: continue
            val sbRow = StringBuilder()
            for (c in selected) {
                val cell = line.cells[c]
                if (!cell.isWideTail) sbRow.appendCodePointSafely(cell.codePoint)
            }
            val rowText = sbRow.toString().trimEnd()
            // wrapped 是行尾标记：上一行自动折行时置位。
            // 续行直接接续上一段，不插入换行；但选区若从续行中间开始，
            // 则以该行为新段落起始（前面未选中的内容不接进来）。
            if (r > r1 && buffer.absLine(r - 1).wrapped) {
                sb.append(rowText)
            } else {
                if (!paragraphStart) sb.append('\n')
                sb.append(rowText)
                paragraphStart = false
            }
        }
        return sb.toString().trimEnd()
    }

    private data class SelectionBounds(
        val r1: Int,
        val c1: Int,
        val r2: Int,
        val c2: Int,
    )
}

private fun StringBuilder.appendCodePointSafely(cp: Int) {
    if (cp <= 0xFFFF) {
        append(cp.toChar())
    } else {
        val x = cp - 0x10000
        append((0xD800 + (x shr 10)).toChar())
        append((0xDC00 + (x and 0x3FF)).toChar())
    }
}
