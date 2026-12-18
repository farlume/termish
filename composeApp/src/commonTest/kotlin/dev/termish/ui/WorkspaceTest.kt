package dev.termish.ui

import dev.termish.data.Host
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkspaceTest {
    private val studio = Host("a", "Studio", "dev", username = "me")
    private val nas = studio.copy(id = "b", name = "NAS")
    private val session = HerdrTerminalItem("t2", "codex", "/src", "live", "termish / auth", status = "blocked")
    private val hosts = listOf(studio, nas)
    private val data = hosts.associate { it.id to WorkspaceSnapshot(listOf(session, session)) }

    @Test
    fun sameAddressOnTwoHostsStaysDistinct() {
        assertEquals(hosts, workspaceTargets(hosts, data, null, "").map { it.host })
        assertEquals(nas, workspaceTargets(hosts, data, nas.id, "AuTh").single().host)
        assertTrue(workspaceTargets(hosts, data, studio.id, "NAS").isEmpty())
        assertTrue(workspaceTargets(hosts, data, null, "codeX").all { it.attention })
    }

    @Test
    fun staleItemsAreExcludedAndMovedTargetsAreRejected() {
        val failed = data + (studio.id to WorkspaceSnapshot(listOf(session), failure = "offline"))
        assertEquals(nas, workspaceTargets(hosts, failed, null, "").single().host)
        val before = session.copy(spaceId = "sp1", tabId = "one")
        val selected = WorkspaceTarget(nas, before)
        assertFalse(selected.matches(before.copy(tabId = "two")))
        assertFalse(selected.matches(before.copy(address = "t9")))
        assertTrue(selected.matches(before.copy(status = "working")))
        assertFalse(WorkspaceTarget(nas, session.copy(status = "done")).attention)
    }

    @Test
    fun invalidDestinationIsNotRestored() {
        assertFalse(validHerdrAddress("t2;exit"))
        assertFalse(validHerdrAddress("--help"))
        assertTrue(validHerdrAddress("t3.1"))
    }
}
