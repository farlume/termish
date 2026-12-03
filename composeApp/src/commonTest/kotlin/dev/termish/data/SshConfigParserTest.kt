package dev.termish.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class SshConfigParserTest {
    @Test
    fun parsesStandardHostsAndResolvesProxyJump() {
        val config =
            """
            # Global defaults
            Host *
                ServerAliveInterval 60

            Host bastion
                HostName 10.0.0.1
                User ops
                Port 2222
                IdentityFile ~/.ssh/id_ed25519

            Host app-prod
                HostName 10.0.1.50
                User deploy
                ProxyJump bastion
            """.trimIndent()

        val parsed = SshConfigParser.parse(config)
        assertEquals(2, parsed.size)
        assertEquals("bastion", parsed[0].alias)
        assertEquals("10.0.0.1", parsed[0].hostname)
        assertEquals(2222, parsed[0].port)
        assertEquals("ops", parsed[0].username)
        assertEquals("~/.ssh/id_ed25519", parsed[0].identityFile)

        assertEquals("app-prod", parsed[1].alias)
        assertEquals("bastion", parsed[1].proxyJump)

        val hosts = SshConfigParser.toHosts(parsed)
        assertEquals(2, hosts.size)
        assertEquals(HostAuthMethod.KEY_OR_PASSWORD, hosts[0].authMethod)
        assertNotNull(hosts[1].jumpHostId)
        assertEquals(hosts[0].id, hosts[1].jumpHostId)
    }
}
