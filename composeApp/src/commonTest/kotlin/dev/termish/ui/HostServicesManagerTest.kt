package dev.termish.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostServicesManagerTest {
    @Test
    fun parsesProbeOutputForMacHost() {
        val raw =
            """
            OS:Darwin
            SCREEN:1|1|1.8.22|/Users/test/.termish-screen|SCREEN_OK
            HERDR:1|0|herdr 0.4.2|/opt/homebrew/bin/herdr|
            MOSH:0|0|||
            """.trimIndent()

        val snap = HostServicesManager.parseProbeOutput(raw)
        assertEquals("Darwin", snap.osName)
        assertTrue(snap.screen.installed)
        assertTrue(snap.screen.running)
        assertEquals("1.8.22", snap.screen.version)
        assertEquals("SCREEN_OK", snap.screen.permissionNote)

        assertTrue(snap.herdr.installed)
        assertEquals("herdr 0.4.2", snap.herdr.version)
        assertEquals("/opt/homebrew/bin/herdr", snap.herdr.path)

        assertFalse(snap.mosh.installed)
    }
}
