package dev.termish.term

import kotlin.test.Test
import kotlin.test.assertEquals

/** TerminalSelection 复制语义：折行续行不插入换行、普通行间保留换行。 */
class TerminalSelectionTest {
    @Test
    fun wrappedRowsJoinWithoutNewline() {
        val b = TerminalBuffer(5, 3)
        "abcdefghij".forEach { b.putChar(it.code) }
        // 10 个字符折成两行：line0="abcde"（wrapped），line1="fghij"
        val sel = TerminalSelection(b)
        sel.start(0, 0)
        sel.extend(1, 4)

        assertEquals("abcdefghij", sel.selectedText())
    }

    @Test
    fun unwrappedRowsKeepNewline() {
        val b = TerminalBuffer(5, 3)
        "abc".forEach { b.putChar(it.code) }
        b.newline()
        "def".forEach { b.putChar(it.code) }
        val sel = TerminalSelection(b)
        sel.start(0, 0)
        sel.extend(1, 2)

        assertEquals("abc\ndef", sel.selectedText())
    }

    @Test
    fun selectionStartingInsideWrappedRowStartsNewParagraph() {
        val b = TerminalBuffer(5, 3)
        "abcdefghij".forEach { b.putChar(it.code) }
        val sel = TerminalSelection(b)
        // 从续行（line1）中间开始选，不应把前面没选中的内容接进来
        sel.start(1, 2)
        sel.extend(1, 4)

        assertEquals("hij", sel.selectedText())
    }

    @Test
    fun draggingUpAcrossWideCharactersMatchesHighlightAndCopy() {
        val b = TerminalBuffer(16, 4)
        TerminalEmulator(b).write("012中文abc\r\n下一行".encodeToByteArray())
        val s = TerminalSelection(b)
        s.start(1, 2)
        s.extend(0, 4)
        assertEquals(3..15, s.columnsAt(0))
        assertEquals(0..3, s.columnsAt(1))
        assertEquals("中文abc\n下一", s.selectedText())
        s.start(0, 4)
        s.extend(0, 5)
        assertEquals(3..6, s.columnsAt(0))
        assertEquals("中文", s.selectedText())
    }
}
