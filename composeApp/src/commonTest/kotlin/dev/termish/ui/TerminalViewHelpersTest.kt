package dev.termish.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TerminalViewHelpersTest {
    @Test
    fun wideGlyphCacheKeyDistinguishesCodePointColorAndBold() {
        val white = 0xFFFFFFFF.toInt()
        val cyan = 0xFF00FFFF.toInt()
        val k1 = wideGlyphCacheKey('中'.code, white, bold = false)
        val k2 = wideGlyphCacheKey('中'.code, white, bold = true)
        val k3 = wideGlyphCacheKey('中'.code, cyan, bold = false)
        val k4 = wideGlyphCacheKey('文'.code, white, bold = false)
        // 21 位补充平面 emoji 与普通汉字也必须不碰撞
        val k5 = wideGlyphCacheKey(0x1F600, white, bold = false)

        assertEquals(5, setOf(k1, k2, k3, k4, k5).size)
        assertNotEquals(k1, k2)
    }

    @Test
    fun encodeMouseWheelBatchConcatenatesSgrEvents() {
        val batch =
            encodeMouseWheelBatch(
                btn = 64,
                col = 99,
                row = 59,
                cols = 200,
                rows = 120,
                count = 3,
                mouseSgr = true,
                mouseUrxvt = false,
            )
        assertEquals("\u001b[<64;100;60M\u001b[<64;100;60M\u001b[<64;100;60M", batch.decodeToString())
    }

    @Test
    fun encodeMouseWheelBatchHandlesUrxvtX10AndZeroCount() {
        val urxvt =
            encodeMouseWheelBatch(
                btn = 65,
                col = 10,
                row = 5,
                cols = 80,
                rows = 24,
                count = 2,
                mouseSgr = false,
                mouseUrxvt = true,
            )
        assertEquals("\u001b[65;11;6M\u001b[65;11;6M", urxvt.decodeToString())

        val x10OutOfRange =
            encodeMouseWheelBatch(
                btn = 64,
                col = 250,
                row = 10,
                cols = 300,
                rows = 120,
                count = 2,
                mouseSgr = false,
                mouseUrxvt = false,
            )
        assertTrue(x10OutOfRange.isEmpty())

        val empty =
            encodeMouseWheelBatch(
                btn = 64,
                col = 0,
                row = 0,
                cols = 80,
                rows = 24,
                count = 0,
                mouseSgr = true,
                mouseUrxvt = false,
            )
        assertTrue(empty.isEmpty())
    }
}
