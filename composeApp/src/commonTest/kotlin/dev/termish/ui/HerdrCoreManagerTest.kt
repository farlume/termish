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
        assertTrue(install.contains("\"\$RC\" -eq 3") && install.contains("\"\$RC\" -eq 11"))
        assertTrue(install.contains("rm -f \"\$TARGET\""))
    }

    @Test
    fun buildSpawnRunCommandUsesHostDefaultShellWhenCommandBlankAndTokenizesArgs() {
        val defaultShellCmd =
            HerdrCoreManager.buildSpawnRunCommand(
                cwd = "/home/icelew/llm_deploy",
                command = "   ",
                newSpaceId = "sp1",
                tabId = "tb1",
                resolvedSpace = "llm-studio",
                resolvedTab = "tab 2",
            )
        assertTrue(defaultShellCmd.contains("hc run --bg --keep --no-parent --json"))
        assertTrue(defaultShellCmd.contains("--cwd '/home/icelew/llm_deploy'"))
        assertFalse(defaultShellCmd.contains("'zsh'"), "留空命令不得硬编码 zsh，应交由远端默认 Shell（如 NAS 的 bash）")
        assertFalse(defaultShellCmd.contains(" -- "), "留空命令不应附加 argv")

        val customCmd =
            HerdrCoreManager.buildSpawnRunCommand(
                cwd = "~/work dir",
                command = "claude --resume 'my task'",
                newSpaceId = "sp1",
                tabId = "tb2",
                resolvedSpace = "work",
                resolvedTab = "2",
            )
        assertTrue(customCmd.contains("--cwd \"\$HOME\"/'work dir'"))
        assertTrue(customCmd.endsWith(" -- 'claude' '--resume' 'my task'"))
    }

    @Test
    fun parseErrorMessageExtractsHcJsonErrorAndPlainStderr() {
        val jsonErr =
            """{"error":{"hint":"check the program name and cwd","kind":"spawn_failed","message":"cannot start \"zsh\": No such file or directory"}}"""
        assertEquals(
            "cannot start \"zsh\": No such file or directory (check the program name and cwd)",
            HerdrAppDocument.parseErrorMessage(jsonErr),
        )
        assertEquals("permission denied", HerdrAppDocument.parseErrorMessage("\n  permission denied\nmore details"))
        assertEquals(null, HerdrAppDocument.parseErrorMessage("   \n  "))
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

    @Test
    fun reconcilesUnplacedMobileTabsIntoExistingDesktopSpaceAndIgnoresChildAgents() {
        val docLine =
            """{"id":1,"jsonrpc":"2.0","result":{"value":{"spaces":[{"folder":"/Users/liubing","id":"sp_desktop","name":"","extra_flag":true,"tabs":[{"id":"tb_1","name":"","root":{"children":[{"content":{"terminal":"t2v"},"id":"p_1","type":"block"}],"id":"tb_1","type":"row"}}]}]},"version":81}}"""
        val listLine =
            """{"id":2,"jsonrpc":"2.0","result":{"terminals":[""" +
                """{"address":"t2v","argv":["zsh"],"cwd":"/Users/liubing/life-workspace","foreground":{"cwd":"/Users/liubing/life-workspace","name":"antigravity"},"labels":{"herdr.space":"sp_desktop","herdr.tab":"tb_1","where":"life-workspace / 1"},"parent":null,"state":"live","status":{"app":"antigravity","state":"done"}},""" +
                """{"address":"t2w","argv":["zsh"],"cwd":"/Users/liubing/life-workspace","foreground":{"cwd":"/Users/liubing/Projects/x","name":"antigravity"},"labels":{"where":"life-workspace / tab 2"},"parent":null,"state":"live","status":{"app":"antigravity","state":"working"}},""" +
                """{"address":"t2sub","argv":["claude"],"cwd":"/Users/liubing/life-workspace","labels":{"where":"life-workspace / child"},"parent":"t2v","state":"live","status":{"app":"claude","state":"working"}}""" +
                """]}}"""
        val rpcRaw = "$docLine\n$listLine"
        val responses = HerdrAppDocument.parseRpcResponses(rpcRaw)
        val docSnap = HerdrAppDocument.parseDocSnapshot(responses[1])!!
        val records = HerdrAppDocument.parseTerminalListResponse(responses[2])!!

        assertEquals(81L, docSnap.version)
        assertEquals(3, records.size)

        var seq = 0
        val reconciled =
            HerdrAppDocument.reconcileUnplacedTerminals(docSnap.value, records) { prefix ->
                "$prefix${++seq}"
            }!!

        // t2w 应被补录进已有桌面空间 sp_desktop；子 agent t2sub 不得被误录
        val placed = HerdrAppDocument.collectAllDocumentAddresses(reconciled.updatedDoc)
        assertEquals(setOf("t2v", "t2w"), placed)
        assertEquals(1, reconciled.labelPatches.size)
        assertEquals("t2w", reconciled.labelPatches[0].address)
        assertEquals("sp_desktop", reconciled.labelPatches[0].labels["herdr.space"])

        // 保留桌面端未知扩展字段 extra_flag
        val docText = reconciled.updatedDoc.toString()
        assertTrue(docText.contains("\"extra_flag\":true"))

        // 合并后的列表按桌面端空间与 Tab 呈现，并带 spaceId/tabId
        val merged = HerdrAppDocument.mergeTerminals(reconciled.updatedDoc, records)
        assertEquals("t2v", merged[0].address)
        assertEquals("sp_desktop", merged[0].spaceId)
        assertEquals("life-workspace", merged[0].spaceName)
        assertEquals("1", merged[0].tabName)

        assertEquals("t2w", merged[1].address)
        assertEquals("sp_desktop", merged[1].spaceId)
        assertEquals("life-workspace", merged[1].spaceName)
        assertEquals("tab 2", merged[1].tabName)
        assertEquals("working", merged[1].effectiveStatus)
    }

    @Test
    fun addTabAndRemoveTerminalUpdateDocumentCleanly() {
        val empty = HerdrAppDocument.emptyDocument()
        val (withSpace, spaceId) =
            HerdrAppDocument.addTabToDocument(
                doc = empty,
                targetSpaceId = null,
                spaceName = "api",
                folder = "/work/api",
                newSpaceId = "sp_api",
                tabId = "tb_1",
                tabName = "1",
                paneId = "p_1",
                address = "t10",
            )
        assertEquals("sp_api", spaceId)
        assertEquals(setOf("t10"), HerdrAppDocument.collectAllDocumentAddresses(withSpace))

        val (withSecondTab, secondSpaceId) =
            HerdrAppDocument.addTabToDocument(
                doc = withSpace,
                targetSpaceId = "sp_api",
                spaceName = "api",
                folder = "/work/api",
                newSpaceId = "sp_unused",
                tabId = "tb_2",
                tabName = "tab 2",
                paneId = "p_2",
                address = "t11",
            )
        assertEquals("sp_api", secondSpaceId)
        assertEquals(setOf("t10", "t11"), HerdrAppDocument.collectAllDocumentAddresses(withSecondTab))

        val afterRemoveOne = HerdrAppDocument.removeTerminalFromDocument(withSecondTab, "t10")!!
        assertEquals(setOf("t11"), HerdrAppDocument.collectAllDocumentAddresses(afterRemoveOne))

        val afterRemoveAll = HerdrAppDocument.removeTerminalFromDocument(afterRemoveOne, "t11")!!
        assertTrue(HerdrAppDocument.collectAllDocumentAddresses(afterRemoveAll).isEmpty())
    }
}
