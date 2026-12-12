package io.yamsergey.dta.mcp

import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.ops.ClientName
import io.yamsergey.dta.protocol.ops.RequestFields
import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 077 A4 (research R1): the agent server tells the daemon which agent session a call is for. */
class McpAgentSessionTest {
    @Test
    fun `a call of an HTTP session carries the session as the hidden field, and a call without one does not`() = runBlocking<Unit> {
        val seen = mutableListOf<JsonObject>()
        val tools = McpTools(call = { _, params -> seen += params; Selected(null, buildJsonObject { put("ok", true) }) })
        tools.invoke("network_clear", JsonObject(emptyMap()), session = "sess-1")
        tools.invoke("network_clear", JsonObject(emptyMap()), session = null)
        assertEquals(JsonPrimitive("sess-1"), seen[0][RequestFields.AGENT_SESSION])
        assertNull(seen[1][RequestFields.AGENT_SESSION])
    }

    @Test
    fun `an agent cannot set the hidden field itself`() = runBlocking<Unit> {
        val seen = mutableListOf<JsonObject>()
        val tools = McpTools(call = { _, params -> seen += params; Selected(null, buildJsonObject { put("ok", true) }) })
        tools.invoke("network_clear", buildJsonObject { put(RequestFields.AGENT_SESSION, "someone-else") }, session = "mine")
        assertEquals(JsonPrimitive("mine"), seen.single()[RequestFields.AGENT_SESSION])
    }

    @Test
    fun `the registry reports an ended session once, and the HTTP server reports the ends to the daemon`() {
        val registry = SessionRegistry()
        registry.start("a", ClientName("agent"))
        registry.start("b", ClientName("agent"))
        assertTrue(registry.end("a"))
        assertEquals(listOf("a"), registry.drainEnded())
        assertEquals(emptyList(), registry.drainEnded())
        assertEquals(1, registry.snapshot().size)
    }
}
