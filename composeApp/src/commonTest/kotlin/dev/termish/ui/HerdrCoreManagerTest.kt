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
    fun switcherCommandIsSingleQuotedShellSafeAndHandlesInitialAddress() {
        val auto = HerdrCoreManager.switcherCommand("tok_1;bad")
        assertTrue(auto.startsWith("sh -c '") && auto.endsWith("'"))
        val body = auto.removePrefix("sh -c '").removeSuffix("'")
        assertFalse(body.contains('\''), "sh -c 单引号体内不应包含单引号，确保 bash/zsh/fish/nu 通用")
        assertTrue(body.contains("target-tok_1bad"))
        assertTrue(body.contains("trap \":\" QUIT"))
        assertTrue(body.contains("hc attach --history 1000 \"\$ADDR\""))

        val explicit = HerdrCoreManager.switcherCommand("tok_2", initialAddress = "t15;rm")
        assertTrue(explicit.contains("printf \"%s\" \"t15rm\" > \"\$TARGET\""))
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
}
