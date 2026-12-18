package dev.termish.ui

import dev.termish.data.AppSettings
import dev.termish.term.TerminalLine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TerminalScrollTest {
    @Test
    fun remoteRedrawReusesOnlyMatchingGlyphsAndStyles() {
        val cache = RedrawnLineCache<Int>()
        var measured = 0

        fun measure(line: TerminalLine) = cache.getOrMeasure(line) { ++measured }
        val line = TerminalLine(4)
        assertEquals(1, measure(line))
        assertEquals(1, measure(TerminalLine(4)))
        line.cells[0].codePoint = '行'.code
        assertEquals(2, measure(line))
        line.cells[0].fg = 1234
        assertEquals(3, measure(line))
        line.cells[0].bg = 5678
        assertEquals(4, measure(line))
        line.cells[0].attrs = 1
        assertEquals(5, measure(line))
        line.cells[0].width = 2
        line.cells[1].isWideTail = true
        assertEquals(6, measure(line))
        assertEquals(1, measure(TerminalLine(4)))
        assertEquals(7, measure(TerminalLine(8)))
    }

    @Test
    fun collidingVisualHashesNeverShowStaleText() {
        val cache = RedrawnLineCache<Int>()
        val line = TerminalLine(1)
        line.cells[0].codePoint = 65
        line.cells[0].attrs = 31
        assertEquals(65, cache.getOrMeasure(line) { it.cells[0].codePoint })
        line.cells[0].codePoint = 66
        line.cells[0].attrs = 0
        assertEquals(66, cache.getOrMeasure(line) { it.cells[0].codePoint })
    }

    @Test
    fun largeWindowsHaveAnIndependentDefaultAndPreserveExistingSizes() {
        val settings = AppSettings()
        assertEquals(12, settings.fontForTerminal(false))
        assertEquals(15, settings.fontForTerminal(true))
        assertEquals(17, settings.copy(terminalFontSize = 17).fontForTerminal(true))
        val custom = settings.copy(terminalFontSize = 14, terminalLargeFontSize = 12)
        assertEquals(12, custom.fontForTerminal(true))
        assertEquals(14, custom.fontForTerminal(false))
    }

    @Test
    fun scrollAndHitTestingIncludeBothPartialRows() {
        val view = TerminalScroll()
        assertEquals(5f, view.scrollBy(5f, 40f, 90))
        assertEquals(1, view.rowsAboveLive)
        assertEquals(35f, view.clippedPx(40f, 90))
        assertEquals(0, view.rowAt(4f, 40f, 20, 90))
        assertEquals(1, view.rowAt(5f, 40f, 20, 90))
        assertEquals(20, view.rowAt(799f, 40f, 20, 90))
        view.scrollBy(35f, 40f, 90)
        assertEquals(0f, view.clippedPx(40f, 90))
        assertEquals(19, view.rowAt(799f, 40f, 20, 90))
        view.scrollBy(1f, 40f, 90)
        assertEquals(2, view.rowsAboveLive)
        assertEquals(39f, view.clippedPx(40f, 90))
        assertEquals(-41f, view.scrollBy(-80f, 40f, 90), 0.001f)
        assertEquals(0, view.rowsAboveLive)
    }

    @Test
    fun scrollBoundsHistoryResetResizeAndSearchJump() {
        val view = TerminalScroll()
        assertEquals(80f, view.scrollBy(250f, 40f, 2))
        assertEquals(0f, view.scrollBy(20f, 40f, 2))
        assertEquals(-1f, view.scrollBy(-1f, 40f, 2))
        assertEquals(1f, view.clippedPx(40f, 2))
        assertEquals(2f, view.clippedPx(80f, 2))
        assertEquals(0f, view.clippedPx(80f, 0))
        assertEquals(0f, view.position(0))
        view.moveTo(2f, 12)
        assertEquals(0f, view.clippedPx(40f, 12))
        assertEquals(2f, view.position(12))
        assertEquals(0f, view.scrollBy(1f, 40f, 0))
    }

    @Test
    fun wheelCoalescesEventsAndDropsStaleMotion() {
        val wheel = TerminalWheel(20f)
        repeat(3) { wheel.drag(5f) }
        assertFalse(wheel.ready)
        wheel.drag(12f)
        assertEquals(1, wheel.drain())
        wheel.drag(13f)
        assertEquals(1, wheel.drain())
        wheel.drag(19f)
        wheel.drag(-20f)
        assertEquals(-1, wheel.drain())
        wheel.drag(2000f)
        assertEquals(6, wheel.drain())
        assertFalse(wheel.ready)
        wheel.fling(350f)
        assertFalse(wheel.moving)
        wheel.fling(1300f)
        wheel.advance(.2f)
        assertFalse(wheel.moving)
        assertEquals(0, wheel.drain())
    }

    @Test
    fun wheelInertiaIsBoundedAndIndependentOfFrameRate() {
        fun run(
            hz: Int,
            velocity: Float,
        ): Int {
            val wheel = TerminalWheel(20f)
            wheel.fling(velocity)
            var total = 0
            repeat(hz) {
                wheel.advance(1f / hz)
                total += wheel.drain()
            }
            assertFalse(wheel.moving)
            return total
        }
        val total = run(60, 1350f)
        assertTrue(total in 12..19)
        assertEquals(total, run(120, 1350f))
        assertEquals(-total, run(144, -1350f))
        assertTrue(run(120, 18000f) <= 24)
    }
}
