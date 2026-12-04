package dev.termish.data

import com.russhwolf.settings.MapSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HostRepositoryBackupTest {
    @Test
    fun exportsAndImportsHostsAndSnippetsAcrossDevices() {
        val src = HostRepository(MapSettings())
        src.upsertHost(Host(id = "h1", name = "Mac", hostname = "192.168.1.10", username = "alice"))
        src.upsertSnippet(Snippet(id = "s1", name = "Git status", content = "git status"))

        val json = src.exportBackupJson()
        val dst = HostRepository(MapSettings())
        val res = dst.importBackupJson(json)

        assertTrue(res.isSuccess)
        assertEquals(1 to 1, res.getOrNull())
        assertEquals("Mac", dst.getHost("h1")?.name)
        assertEquals("git status", dst.listSnippets().first().content)
    }
}
