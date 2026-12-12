package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.protocol.ops.ClientKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** 077 A4 (research R1, data-model "Client key"): whose capture a request opens. */
class ClientKeyTest {
    @Test
    fun `the plugin and an MCP connection are keyed by their connection`() {
        assertEquals(ClientKey(ClientKind.IDE, "k1", null), ClientKey.of(ClientKind.IDE, "k1", null))
        assertEquals(ClientKey(ClientKind.MCP, "k2", null), ClientKey.of(ClientKind.MCP, "k2", "ignored: stdio has no sessions"))
        assertNotEquals(ClientKey.of(ClientKind.IDE, "k1", null), ClientKey.of(ClientKind.IDE, "k3", null))
    }

    @Test
    fun `an MCP-HTTP request is keyed by connection and agent session, so two sessions on one connection are separate`() {
        val a = ClientKey.of(ClientKind.MCP_HTTP, "k1", "session-a")
        val b = ClientKey.of(ClientKind.MCP_HTTP, "k1", "session-b")
        assertNotEquals(a, b)
        assertEquals(ClientKey(ClientKind.MCP_HTTP, "k1", "session-a"), a)
        assertEquals(ClientKey(ClientKind.MCP_HTTP, "k1", null), ClientKey.of(ClientKind.MCP_HTTP, "k1", null))
    }

    @Test
    fun `every CLI command shares one key whatever its connection`() {
        assertEquals(ClientKey.of(ClientKind.CLI, "k1", null), ClientKey.of(ClientKind.CLI, "k9", "x"))
        assertEquals(ClientKey(ClientKind.CLI, null, null), ClientKey.of(ClientKind.CLI, "k1", null))
    }

    @Test
    fun `an unknown connection is keyed as an agent over MCP would be`() {
        assertEquals(ClientKey(ClientKind.MCP, "k1", null), ClientKey.of(null, "k1", null))
    }
}
