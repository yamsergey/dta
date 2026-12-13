package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 077 FR-004 / FR-005 for runtime.di (D-216, D-217): a depth for a binding's dependencies, and a filter that matches nothing says so. */
class RuntimeDiAnswerTest {
    private val fake = FakeOperations()
    private val sidekick = FakeSidekick { method, p ->
        when (method) {
            "runtime_di" ->
                if (p["filter"]?.jsonPrimitive?.content == "QaNone") Json.parseToJsonElement("""{"graphs":[]}""")
                else Json.parseToJsonElement(
                    """{"graphs":[{"framework":"hilt","name":"g","bindings":[
                      {"type":"A","name":"nA","kind":"injected","created":true,"id":"g.a","dependsOn":["g.b"]},
                      {"type":"B","name":"nB","kind":"singleton","created":true,"id":"g.b","dependsOn":["g.c"]},
                      {"type":"C","name":"nC","kind":"singleton","created":true,"id":"g.c"}]}]}""",
                )
            else -> error(method)
        }
    }.also { fake.sidekick = it }
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(false))

    private fun di(params: JsonObject): JsonObject = runBlocking { dispatcher.dispatch("runtime.di", params, ClientKind.MCP).result.jsonObject }

    @Test
    fun `a binding opens to the depth asked, one level by default`() {
        val one = di(buildJsonObject { put("binding", "g.a") })["dependsOn"]!!.jsonArray
        assertEquals(listOf("g.b"), one.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertTrue(one.single().jsonObject["dependsOn"] == null)
        val two = di(buildJsonObject { put("binding", "g.a"); put("depth", 2) })["dependsOn"]!!.jsonArray.single().jsonObject
        assertEquals(listOf("g.c"), (two["dependsOn"] as JsonArray).map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertFailsWith<Exception> { di(buildJsonObject { put("binding", "g.a"); put("depth", 0) }) }
    }

    @Test
    fun `a filter that matches nothing says so and names what was searched`() {
        val a = di(buildJsonObject { put("filter", "QaNone") })
        val note = a["note"]!!.jsonPrimitive.content
        assertTrue("nothing matched" in note && "QaNone" in note, note)
    }
}
