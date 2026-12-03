package dev.termish.term

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TerminalImageTest {
    private val sampleBase64 = "iVBORw0KGgo=" // 8 bytes

    @Test
    fun osc1337InlineStoresAndPlacesImage() {
        val buf = TerminalBuffer(rows = 20, cols = 40)
        val emu = TerminalEmulator(buf)

        // inline=0 should be ignored
        emu.write("\u001b]1337;File=inline=0:$sampleBase64\u0007".encodeToByteArray())
        assertEquals(0, buf.images.imageCount())

        // inline=1 should store & place
        emu.write("\u001b]1337;File=inline=1;width=12;height=4:$sampleBase64\u0007".encodeToByteArray())
        assertEquals(1, buf.images.imageCount())
        assertEquals(1, buf.images.placementCount())
        val p = buf.images.placementsInViewport(0, 20).single()
        assertEquals(12, p.cols)
        assertEquals(4, p.rows)
        assertEquals(4, buf.cursorRow)
    }

    @Test
    fun kittyGraphicsChunkedTransmitAndDelete() {
        val responses = mutableListOf<String>()
        val buf = TerminalBuffer(rows = 20, cols = 40)
        val emu = TerminalEmulator(buf, onResponse = { responses.add(it.decodeToString()) })

        // Chunk 1 (m=1) + Chunk 2 (m=0)
        val part1 = sampleBase64.substring(0, 6)
        val part2 = sampleBase64.substring(6)
        emu.write("\u001b_Ga=T,f=100,i=7,c=10,r=3,m=1;$part1\u001b\\".encodeToByteArray())
        assertEquals(0, buf.images.imageCount())
        emu.write("\u001b_Gm=0;$part2\u001b\\".encodeToByteArray())

        assertEquals(1, buf.images.imageCount())
        assertEquals(1, buf.images.placementCount())
        assertTrue(responses.any { it.contains("i=7;OK") })

        // Delete by id
        emu.write("\u001b_Ga=d,d=i,i=7;\u001b\\".encodeToByteArray())
        assertEquals(0, buf.images.imageCount())
        assertEquals(0, buf.images.placementCount())
    }

    @Test
    fun clearScreenClearsImages() {
        val buf = TerminalBuffer(rows = 20, cols = 40)
        val emu = TerminalEmulator(buf)
        emu.write("\u001b]1337;File=inline=1;width=8;height=3:$sampleBase64\u0007".encodeToByteArray())
        assertEquals(1, buf.images.imageCount())

        emu.write("\u001b[2J".encodeToByteArray())
        assertEquals(0, buf.images.imageCount())
    }

    @Test
    fun imageStoreEnforcesSingleAndTotalLimits() {
        val store = TerminalImageStore(maxSingleBytes = 10, maxTotalBytes = 16, maxImages = 3)
        assertNull(store.storeImage(ByteArray(11)))

        val id1 = assertNotNull(store.storeImage(ByteArray(8)))
        val id2 = assertNotNull(store.storeImage(ByteArray(8)))
        assertEquals(2, store.imageCount())
        assertEquals(16, store.totalCachedBytes())

        // Adding 8 more bytes evicts id1
        val id3 = assertNotNull(store.storeImage(ByteArray(8)))
        assertNull(store.getImage(id1))
        assertNotNull(store.getImage(id2))
        assertNotNull(store.getImage(id3))
        assertEquals(16, store.totalCachedBytes())
    }

    @Test
    fun kittyGraphicsSupportsRgbAndRgbaAndHitTesting() {
        val buf = TerminalBuffer(rows = 20, cols = 40)
        val emu = TerminalEmulator(buf)
        // 1x1 RGBA pixel (4 bytes: FF 00 00 FF -> base64 "/wAA/w==")
        emu.write("\u001b_Ga=T,f=32,s=1,v=1,i=9,c=6,r=3;/wAA/w==\u001b\\".encodeToByteArray())
        assertEquals(1, buf.images.imageCount())
        val hit = assertNotNull(buf.images.findPlacementAt(absRow = 1, col = 2))
        val data = assertNotNull(buf.images.getImage(hit.imageId))
        // PNG magic header: 89 50 4E 47
        assertEquals(0x89.toByte(), data.bytes[0])
        assertEquals(0x50.toByte(), data.bytes[1])
        assertEquals(0x4E.toByte(), data.bytes[2])
        assertEquals(0x47.toByte(), data.bytes[3])
        assertNull(buf.images.findPlacementAt(absRow = 5, col = 2))
    }
}
