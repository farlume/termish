package dev.termish.term

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TerminalSearchTest {
    @Test
    fun searchFindsMatchesAcrossScrollbackAndScreen() {
        val buf = TerminalBuffer(rows = 3, cols = 20)
        val emu = TerminalEmulator(buf)
        emu.write("hello world\r\nfoo bar\r\nHELLO again\r\nlast line\r\nhello end".encodeToByteArray())

        val matches = TerminalSearch.search(buf, "hello")
        assertEquals(3, matches.size)
        assertEquals(TerminalSearchMatch(absRow = 0, startCol = 0, endCol = 4), matches[0])
        assertEquals(TerminalSearchMatch(absRow = 2, startCol = 0, endCol = 4), matches[1])
        assertEquals(TerminalSearchMatch(absRow = 4, startCol = 0, endCol = 4), matches[2])
    }

    @Test
    fun searchHandlesWideCharacters() {
        val buf = TerminalBuffer(rows = 3, cols = 20)
        val emu = TerminalEmulator(buf)
        emu.write("你好world".encodeToByteArray())

        val zh = TerminalSearch.search(buf, "你好")
        assertEquals(listOf(TerminalSearchMatch(absRow = 0, startCol = 0, endCol = 3)), zh)

        val en = TerminalSearch.search(buf, "world")
        assertEquals(listOf(TerminalSearchMatch(absRow = 0, startCol = 4, endCol = 8)), en)
    }

    @Test
    fun emptyQueryReturnsEmptyList() {
        val buf = TerminalBuffer(rows = 3, cols = 20)
        assertTrue(TerminalSearch.search(buf, "").isEmpty())
    }

    @Test
    fun scrollOffsetCentersTargetRowWithinBounds() {
        val buf = TerminalBuffer(rows = 4, cols = 20)
        val emu = TerminalEmulator(buf)
        repeat(12) { i -> emu.write("line $i\r\n".encodeToByteArray()) }
        val sb = buf.scrollbackSize()
        assertTrue(sb > 0)

        assertEquals(sb, TerminalSearch.scrollOffsetForRow(buf, 0))
        assertEquals(0, TerminalSearch.scrollOffsetForRow(buf, buf.totalLines() - 1))
    }
}
