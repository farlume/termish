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

        // Uppercase I deletes the upload as well as its placements.
        emu.write("\u001b_Ga=d,d=I,i=7;\u001b\\".encodeToByteArray())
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

    @Test
    fun scrollbackSurvivesScreenRepaintAndAlternateScreen() {
        val b = TerminalBuffer(32, 6)
        val e = TerminalEmulator(b)
        e.write("\u001b]1337;File=inline=1;width=8;height=3:$sampleBase64\u0007".encodeToByteArray())
        repeat(6) { b.newline() }
        val image = assertNotNull(b.images.findPlacementAt(0, 0))
        assertEquals(4, b.scrollbackSize())
        b.enterAltScreen(true)
        assertNull(b.images.findPlacementAt(0, 0))
        e.write("\u001b[2J".encodeToByteArray())
        b.leaveAltScreen()
        e.write("\u001b[2J".encodeToByteArray())
        assertEquals(image, b.images.findPlacementAt(2, 7))
        e.write("\u001b[3J".encodeToByteArray())
        assertEquals(0, b.images.placementCount())
    }

    @Test
    fun limitedHistoryCropsTopRatherThanLosingTheRest() {
        val b = TerminalBuffer(40, 6, maxScrollbackLines = 2)
        val e = TerminalEmulator(b)
        e.write("\u001b]1337;File=inline=1;width=4;height=4:$sampleBase64\u0007".encodeToByteArray())
        b.scrollUp(3)
        val cut = assertNotNull(b.images.findPlacementAt(0, 0))
        assertEquals(1, cut.sourceRow)
        assertEquals(3, cut.rows)
        assertEquals(4, cut.sourceRows)
        b.scrollUp(3)
        assertEquals(0, b.images.imageCount())
        assertEquals(0, b.images.placementCount())
    }

    @Test
    fun kittyRepaintUsesUploadAfterDeleteOrClearAndSupportsPlacementIds() {
        val b = TerminalBuffer(40, 12)
        val e = TerminalEmulator(b)

        fun send(data: String) = e.write("\u001b_G$data\u001b\\".encodeToByteArray())
        send("a=T,i=20,p=1,C=1,c=6,r=3,f=100;$sampleBase64")
        val id = assertNotNull(b.images.findPlacementAt(0, 0)).imageId
        for (erase in listOf("a=d,d=a", "a=d,d=i,i=20", "a=d,d=i,i=20,p=1", "ED2")) {
            if (erase == "ED2") e.write("\u001b[2J".encodeToByteArray()) else send(erase)
            assertEquals(0, b.images.placementCount())
            assertNotNull(b.images.getImage(id))
            b.moveTo(3, 1)
            send("a=p,i=20,p=1,C=1,c=6,r=3;")
            assertEquals(id, b.images.findPlacementAt(3, 2)?.imageId)
        }
        b.moveTo(7, 1)
        send("a=p,i=20,p=1,C=1,c=6,r=3;")
        assertNull(b.images.findPlacementAt(3, 2))
        assertEquals(id, b.images.findPlacementAt(8, 3)?.imageId)
    }

    @Test
    fun imageTracksScrollRegionAndLineEdits() {
        val b = TerminalBuffer(30, 10)
        b.enterAltScreen(true)
        b.setScrollRegion(1, 8)
        b.moveTo(2, 0)
        val e = TerminalEmulator(b)
        e.write("\u001b]1337;File=inline=1;width=6;height=3:$sampleBase64\u0007".encodeToByteArray())
        b.scrollUp(2)
        val image = assertNotNull(b.images.findPlacementAt(1, 1))
        assertEquals(1, image.sourceRow)
        assertNull(b.images.findPlacementAt(0, 1))
        assertNull(b.images.findPlacementAt(3, 1))
        b.scrollDown(2)
        b.moveTo(2, 0)
        b.insertLines(1)
        assertEquals(image.imageId, b.images.findPlacementAt(4, 1)?.imageId)
        b.deleteLines(1)
        assertEquals(image.imageId, b.images.findPlacementAt(3, 1)?.imageId)
    }

    @Test
    fun scrollAtBottomRetainsIncomingImageWhenPreviousIsEvicted() {
        val b = TerminalBuffer(30, 5, maxScrollbackLines = 0)
        val e = TerminalEmulator(b)
        val picture = "\u001b]1337;File=inline=1;width=6;height=3:$sampleBase64\u0007".encodeToByteArray()
        e.write(picture)
        e.write(picture)
        val latest = assertNotNull(b.images.findPlacementAt(2, 1))
        assertEquals(1, latest.absRow)
        assertEquals(3, latest.rows)
        assertEquals(2, b.images.placementCount())
    }

    @Test
    fun moshSnapshotsRetainImagesWithoutSharingMutablePlacements() {
        val b = TerminalBuffer(20, 5)
        val e = TerminalEmulator(b)
        e.write("\u001b]1337;File=inline=1;width=5;height=3:$sampleBase64\u0007".encodeToByteArray())
        val fork = b.shallowFork()
        val copy = b.deepCopy()
        val id = assertNotNull(fork.images.findPlacementAt(1, 1)).imageId
        assertNotNull(copy.images.getImage(id))
        fork.images.clear()
        assertNotNull(b.images.getImage(id))
        val target = TerminalBuffer(20, 5, 1)
        b.scrollUp(2)
        assertTrue(target.copyContentFrom(b))
        assertEquals(1, target.images.findPlacementAt(0, 0)?.sourceRow)
        assertTrue(!target.copyContentFrom(b))
        b.images.clear()
        assertTrue(target.copyContentFrom(b))
        assertEquals(0, target.images.placementCount())
    }

    @Test
    fun paneRepaintWithKittyCropWithoutSemicolonKeepsOriginalUpload() {
        val b = TerminalBuffer(40, 12)
        val e = TerminalEmulator(b)

        fun send(command: String) = e.write("\u001b_G$command\u001b\\".encodeToByteArray())
        send("a=T,f=100,i=18,q=2,C=1,c=28,r=6;$sampleBase64")
        val id = assertNotNull(b.images.findPlacementAt(0, 1)).imageId
        send("a=d,d=a,q=2")
        send("a=p,q=2,i=18,C=1,c=28,y=24,h=48,r=4")
        val part = assertNotNull(b.images.findPlacementAt(0, 1))
        assertEquals(ImageSourceRect(y = 24, height = 48), part.source)
        assertEquals(id, part.imageId)
        assertNull(b.images.findPlacementAt(4, 1))
        send("a=d,d=a,q=2")
        send("a=p,q=2,i=18,C=1,c=28,r=6")
        assertEquals(ImageSourceRect(), b.images.findPlacementAt(5, 1)?.source)
    }
}
