package dev.termish.screen

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HevcStreamTest {
    @Test
    fun extractsVpsSpsPpsAndDetectsIdr() {
        // 00 00 00 01 + VPS(32 -> 0x40) + SPS(33 -> 0x42) + PPS(34 -> 0x44) + IDR(19 -> 0x26)
        val frame =
            byteArrayOf(
                0,
                0,
                0,
                1,
                0x40,
                0x01,
                0x0C,
                0,
                0,
                0,
                1,
                0x42,
                0x01,
                0x01,
                0,
                0,
                0,
                1,
                0x44,
                0x01,
                0xC1.toByte(),
                0,
                0,
                0,
                1,
                0x26,
                0x01,
                0xAF.toByte(),
            )
        assertTrue(HevcStream.looksLikeHevc(frame))
        assertTrue(HevcStream.containsIdr(frame))
        val ps = HevcStream.extractParameterSets(frame)
        assertTrue(ps.ready)
        assertEquals(21, ps.toCsd0().size)
    }

    @Test
    fun doesNotMistakeH264ForHevc() {
        // H.264 SPS (0x67) + PPS (0x68) + IDR (0x65)
        val h264 =
            byteArrayOf(
                0,
                0,
                0,
                1,
                0x67,
                0x42,
                0x00,
                0x1E,
                0,
                0,
                0,
                1,
                0x68,
                0xCE.toByte(),
                0x3C,
                0x80.toByte(),
                0,
                0,
                0,
                1,
                0x65,
                0x88.toByte(),
                0x84.toByte(),
            )
        assertFalse(HevcStream.looksLikeHevc(h264))
    }
}
