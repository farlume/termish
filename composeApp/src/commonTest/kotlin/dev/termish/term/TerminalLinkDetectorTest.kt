package dev.termish.term

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TerminalLinkDetectorTest {
    @Test
    fun detectsPlainUrlAndTrimsTrailingPunctuation() {
        val buf = TerminalBuffer(rows = 2, cols = 60)
        val emu = TerminalEmulator(buf)
        emu.write("See https://termish.dev/docs, thanks!".encodeToByteArray())

        val line = buf.absLine(0)
        assertEquals(
            TerminalTapTarget.Url("https://termish.dev/docs"),
            TerminalLinkDetector.detectAt(line, 10),
        )
        assertNull(TerminalLinkDetector.detectAt(line, 0))
    }

    @Test
    fun detectsOsc8FileAndHttpLinks() {
        val buf = TerminalBuffer(rows = 2, cols = 60)
        val emu = TerminalEmulator(buf)
        emu.write("\u001b]8;;https://example.com\u001b\\click\u001b]8;;\u001b\\ \u001b]8;;file:///tmp/a.png\u001b\\img\u001b]8;;\u001b\\".encodeToByteArray())

        val line = buf.absLine(0)
        assertEquals(
            TerminalTapTarget.Url("https://example.com"),
            TerminalLinkDetector.detectAt(line, 2),
        )
        assertEquals(
            TerminalTapTarget.FilePath("/tmp/a.png"),
            TerminalLinkDetector.detectAt(line, 7),
        )
    }

    @Test
    fun detectsAbsoluteAndRelativePathsWithLineSuffix() {
        val buf = TerminalBuffer(rows = 2, cols = 80)
        val emu = TerminalEmulator(buf)
        emu.write("error at src/main/App.kt:42:10 and /var/log/app.log".encodeToByteArray())

        val line = buf.absLine(0)
        assertEquals(
            TerminalTapTarget.FilePath("src/main/App.kt"),
            TerminalLinkDetector.detectAt(line, 12),
        )
        assertEquals(
            TerminalTapTarget.FilePath("/var/log/app.log"),
            TerminalLinkDetector.detectAt(line, 40),
        )
        assertNull(TerminalLinkDetector.detectAt(line, 2)) // "error"
    }

    @Test
    fun resolvesRemotePathAgainstWorkdir() {
        assertEquals(
            "/home/dev/proj/src/App.kt",
            TerminalLinkDetector.resolveRemotePath("./src/App.kt", "/home/dev/proj"),
        )
        assertEquals(
            "/home/dev/other.txt",
            TerminalLinkDetector.resolveRemotePath("../other.txt", "/home/dev/proj"),
        )
        assertEquals(
            "/etc/hosts",
            TerminalLinkDetector.resolveRemotePath("/etc/hosts", "/home/dev/proj"),
        )
        assertEquals(
            "~/notes.md",
            TerminalLinkDetector.resolveRemotePath("~/notes.md", null),
        )
        assertNull(TerminalLinkDetector.resolveRemotePath("src/App.kt", null))
    }
}
