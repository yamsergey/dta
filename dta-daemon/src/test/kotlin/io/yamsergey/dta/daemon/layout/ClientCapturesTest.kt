package io.yamsergey.dta.daemon.layout

import io.yamsergey.dta.daemon.server.ClientKey
import io.yamsergey.dta.protocol.layout.CaptureSource
import io.yamsergey.dta.protocol.layout.LayoutCapture
import io.yamsergey.dta.protocol.layout.Screen
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 077 A4 (research R1): a client's last capture per app, dropped with the client and with the app run. */
class ClientCapturesTest {
    private val screen = Screen(1080, 2400, 2.6f)
    private fun capture(tag: Int) = LayoutCapture(screen, CaptureSource.SIDEKICK, emptyList(), mainThreadMs = tag.toLong())

    private val plugin = ClientKey.of(ClientKind.IDE, "k1", null)
    private val agentA = ClientKey.of(ClientKind.MCP_HTTP, "k2", "a")
    private val agentB = ClientKey.of(ClientKind.MCP_HTTP, "k2", "b")
    private val cli = ClientKey.of(ClientKind.CLI, "k3", null)

    @Test
    fun `each client has its own capture of an app, another client's refresh does not replace it`() {
        val c = ClientCaptures()
        c.put(agentA, "emu", "com.shop", capture(1), at = 10)
        c.put(plugin, "emu", "com.shop", capture(2), at = 11)
        c.put(plugin, "emu", "com.shop", capture(3), at = 12)
        assertEquals(1L, c.get(agentA, "emu", "com.shop")!!.capture.mainThreadMs)
        assertEquals(3L, c.get(plugin, "emu", "com.shop")!!.capture.mainThreadMs)
        assertEquals(10L, c.get(agentA, "emu", "com.shop")!!.takenAt)
        assertNull(c.get(agentB, "emu", "com.shop"))
        assertNull(c.get(agentA, "emu", "com.other"))
    }

    @Test
    fun `dropping a connection drops its keys and never the shared CLI key`() {
        val c = ClientCaptures()
        listOf(plugin, agentA, agentB, cli).forEach { c.put(it, "emu", "com.shop", capture(1), at = 1) }
        c.dropConnection("k2")
        assertEquals(setOf(plugin, cli), c.keys())
        c.dropConnection("k3")
        c.dropConnection("k1")
        assertEquals(setOf(cli), c.keys(), "CLI commands are separate connections: the CLI's capture outlives each")
    }

    @Test
    fun `an ended agent session drops only that session`() {
        val c = ClientCaptures()
        listOf(agentA, agentB).forEach { c.put(it, "emu", "com.shop", capture(1), at = 1) }
        c.dropAgentSession("k2", "a")
        assertEquals(setOf(agentB), c.keys())
    }

    @Test
    fun `an app process that ended drops every client's capture of it`() {
        val c = ClientCaptures()
        c.put(agentA, "emu", "com.shop", capture(1), at = 1)
        c.put(agentA, "emu", "com.other", capture(1), at = 1)
        c.put(cli, "emu", "com.shop", capture(1), at = 1)
        c.ended("emu", "com.shop")
        assertNull(c.get(agentA, "emu", "com.shop"))
        assertNull(c.get(cli, "emu", "com.shop"))
        assertTrue(c.get(agentA, "emu", "com.other") != null)
    }

    @Test
    fun `a key noted without a capture is known until dropped`() {
        val c = ClientCaptures()
        c.note(agentA)
        assertEquals(setOf(agentA), c.keys())
        c.dropAgentSession("k2", "a")
        assertEquals(emptySet(), c.keys())
    }
}
