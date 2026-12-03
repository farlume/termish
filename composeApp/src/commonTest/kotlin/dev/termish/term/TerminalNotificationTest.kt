package dev.termish.term

import kotlin.test.Test
import kotlin.test.assertEquals

class TerminalNotificationTest {
    @Test
    fun parsesOsc9AndIgnoresProgressBar() {
        val buf = TerminalBuffer(rows = 4, cols = 20)
        val received = mutableListOf<Pair<String, String>>()
        val emu =
            TerminalEmulator(
                buffer = buf,
                onNotification = { t, b -> received.add(t to b) },
            )

        emu.write("\u001b]9;Build finished\u0007".encodeToByteArray())
        emu.write("\u001b]9;4;1;50\u0007".encodeToByteArray()) // ConEmu progress bar -> ignored

        assertEquals(listOf("" to "Build finished"), received)
    }

    @Test
    fun parsesOsc777Notify() {
        val buf = TerminalBuffer(rows = 4, cols = 20)
        val received = mutableListOf<Pair<String, String>>()
        val emu =
            TerminalEmulator(
                buffer = buf,
                onNotification = { t, b -> received.add(t to b) },
            )

        emu.write("\u001b]777;notify;Codex;Task done\u001b\\".encodeToByteArray())
        assertEquals(listOf("Codex" to "Task done"), received)
    }

    @Test
    fun firesBellCallback() {
        val buf = TerminalBuffer(rows = 4, cols = 20)
        var bells = 0
        val emu = TerminalEmulator(buffer = buf, onBell = { bells++ })

        emu.write("hi\u0007there\u0007".encodeToByteArray())
        assertEquals(2, bells)
    }
}
