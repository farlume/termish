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
}
