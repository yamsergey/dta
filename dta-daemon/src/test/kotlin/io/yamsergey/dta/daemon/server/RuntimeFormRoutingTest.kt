package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 077 D2 (R11): the `ide` connection gets the detailed ViewModel listing the Runtime tab reads; agents the concise one unless they ask. */
class RuntimeFormRoutingTest {
    private val fake = FakeOperations()
    private val sidekick = FakeSidekick { method, p ->
        when (method) {
            "runtime_viewmodels" -> Json.parseToJsonElement(
                if (p["form"]?.jsonPrimitive?.content == "concise")
                    """{"viewModels":[{"id":"v1","className":"app.A","properties":[{"path":"state","name":"state","kind":"stateflow","type":"S","editable":true,"short":"S{items=2}","hasValues":true,"part":"v1/state"}]}]}"""
                else
                    """{"viewModels":[{"id":"v1","className":"app.A","properties":[{"path":"state","name":"state","kind":"stateflow","type":"S","value":{"items":2},"editable":true}]}]}""",
            )
            else -> error(method)
        }
    }.also { fake.sidekick = it }
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(false))

    private fun listing(kind: ClientKind?, params: JsonObject = JsonObject(emptyMap())): JsonObject = runBlocking {
        dispatcher.dispatch("runtime.viewmodels", params, kind).result.jsonObject
    }

    private fun property(a: JsonObject) = a["viewModels"]!!.let { (it as kotlinx.serialization.json.JsonArray)[0].jsonObject["properties"]!!.let { p -> (p as kotlinx.serialization.json.JsonArray)[0].jsonObject } }

    @Test
    fun `the plugin's connection reads values, never the one-line form`() {
        val p = property(listing(ClientKind.IDE))
        assertEquals("""{"items":2}""", p["value"].toString())
        assertNull(p["short"])
        assertEquals("detailed", sidekick.requests.last().second["form"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the command line's JSON is detailed, MCP is concise, and form overrides either`() {
        assertEquals("detailed", run { listing(ClientKind.CLI); sidekick.requests.last().second["form"]!!.jsonPrimitive.content })
        val mcp = property(listing(ClientKind.MCP))
        assertNull(mcp["value"])
        assertEquals("v1/state", mcp["part"]!!.jsonPrimitive.content)
        assertTrue(property(listing(ClientKind.MCP, buildJsonObject { put("form", "detailed") }))["value"] != null)
        assertEquals("concise", run { listing(ClientKind.CLI, buildJsonObject { put("form", "concise") }); sidekick.requests.last().second["form"]!!.jsonPrimitive.content })
    }
}
