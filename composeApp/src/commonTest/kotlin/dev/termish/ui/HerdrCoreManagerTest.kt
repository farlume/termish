package dev.termish.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HerdrCoreManagerTest {
    @Test
    fun parsesHcLsJsonAndExtractsSpaceAndTab() {
        val raw =
            """
            {"hidden_finished":5,"terminals":[
              {"address":"t6","agent":"zsh","cwd":"/Users/liubing","state":"live","turn":0,"where":"~ / 1"},
              {"address":"t15","agent":"pi","cwd":"/Users/liubing/life","state":"working","turn":2,"where":"life-workspace / tab 2"}
            ]}
            """.trimIndent()

        val list = HerdrCoreManager.parseHcListJson(raw)
        assertEquals(2, list.size)

        assertEquals("t6", list[0].address)
        assertEquals("~", list[0].spaceName)
        assertEquals("1", list[0].tabName)
        assertFalse(list[0].isCodingAgent)

        assertEquals("t15", list[1].address)
        assertEquals("life-workspace", list[1].spaceName)
        assertEquals("tab 2", list[1].tabName)
        assertTrue(list[1].isCodingAgent)
    }

    @Test
    fun attachCommandIncludesHistoryAndSanitizesAddress() {
        val cmd = HerdrCoreManager.attachCommand("t23")
        assertTrue(cmd.contains("hc attach --history 1000 't23'"))
        val obs = HerdrCoreManager.attachCommand("t23;rm -rf /", observe = true)
        assertTrue(obs.contains("hc attach --observe --history 1000 't23rm-rf'"))
    }

    @Test
    fun switcherCommandIsCompactForPtyAndInstallCommandWritesScript() {
        val auto = HerdrCoreManager.switcherCommand("tok_1;bad")
        assertEquals("sh ~/.cache/termish/hc-switch.sh tok_1bad", auto)
        assertTrue(auto.length < 128, "PTY 启动命令必须极短，避免触发 macOS 1024 字节 MAX_CANON 截断")

        val explicit = HerdrCoreManager.switcherCommand("tok_2", initialAddress = "t15;rm")
        assertEquals("sh ~/.cache/termish/hc-switch.sh tok_2 t15rm", explicit)
        assertTrue(explicit.length < 128)

        val install = HerdrCoreManager.installSwitcherScriptCommand()
        assertTrue(install.contains("hc-switch.sh"))
        assertTrue(install.contains("trap ':' QUIT"))
        assertTrue(install.contains("hc attach --history 1000 \"\$ADDR\""))
    }

    @Test
    fun switchPaneCommandAndResultParsingHandleAllStatesAndNoisyStdout() {
        val cmd = HerdrCoreManager.switchPaneCommand("tok_9", "t2s")
        assertTrue(cmd.contains("target-tok_9"))
        assertTrue(cmd.contains("printf '%s' 't2s' > \"\$TARGET\""))

        assertEquals(HerdrSwitchResult.SAME, HerdrCoreManager.parseSwitchResult("motd\nHERDR_SWITCH:SAME\n"))
        assertEquals(HerdrSwitchResult.DETACH, HerdrCoreManager.parseSwitchResult("HERDR_SWITCH:DETACH"))
        assertEquals(HerdrSwitchResult.QUEUED, HerdrCoreManager.parseSwitchResult("HERDR_SWITCH:QUEUED\n"))
        assertEquals(HerdrSwitchResult.RESTART, HerdrCoreManager.parseSwitchResult("HERDR_SWITCH:RESTART"))
        assertEquals(HerdrSwitchResult.RESTART, HerdrCoreManager.parseSwitchResult(""))
    }

    @Test
    fun parsesStatusStringAndObjectAndSummarizesAgents() {
        val raw =
            """
            {"terminals":[
              {"address":"t1","agent":"zsh","cwd":"/tmp","state":"live","where":"~ / 1"},
              {"address":"t2","agent":"antigravity","cwd":"/work","state":"live","status":"working","where":"work / 1"},
              {"address":"t3","agent":"pi","cwd":"/work","state":"live","status":{"state":"blocked"},"where":"work / 2"},
              {"address":"t4","agent":"codex","cwd":"/work","state":"live","status":"done","where":"work / 3"}
            ]}
            """.trimIndent()
        val list = HerdrCoreManager.parseHcListJson(raw)
        assertEquals(4, list.size)
        assertEquals("live", list[0].effectiveStatus)
        assertEquals("working", list[1].effectiveStatus)
        assertEquals("blocked", list[2].effectiveStatus)
        assertEquals("done", list[3].effectiveStatus)

        val summary = summarizeHerdrAgents(list)
        assertEquals(4, summary.total)
        assertEquals(1, summary.working)
        assertEquals(1, summary.blocked)
        assertEquals(0, summary.error)
        assertEquals("1 blocked · 1 working", summary.label)
        assertTrue(summary.hasAlert)
        assertTrue(summary.hasWorking)

        val idleSummary = summarizeHerdrAgents(listOf(list[0], list[3]))
        assertEquals("idle", idleSummary.label)
        assertFalse(idleSummary.hasAlert)
        assertFalse(idleSummary.hasWorking)
    }
}
