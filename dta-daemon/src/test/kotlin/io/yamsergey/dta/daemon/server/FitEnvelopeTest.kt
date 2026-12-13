package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 077 FR-004 (D-244): a concise answer fits half the bound with the call's own envelope; a detailed one to an agent fits the bound; the plugin's is whole. */
class FitEnvelopeTest {
    private val fake = FakeOperations().also {
        it.sidekick = FakeSidekick { method, p ->
            when (method) {
                "runtime_heap_instances" -> {
                    val n = (p["limit"] as kotlinx.serialization.json.JsonPrimitive).content.toInt()
                    Json.parseToJsonElement("""{"className":"java.lang.String","total":5000,"offset":0,"instances":[${(1..n).joinToString(",") { """{"id":${4294967296L + it},"className":"java.lang.String","bytes":${40 + it},"state":"live"}""" }}]}""")
                }
                "data_db_query" -> {
                    val rows = (1..1000).joinToString(",") { """[{"type":"integer","value":"$it"},{"type":"text","value":"${"x".repeat(250)}$it"}]""" }
                    Json.parseToJsonElement("""{"store":"db:s.db","columns":["id","t"],"rows":[$rows],"offset":0,"total":1000}""")
                }
                else -> error(method)
            }
        }
    }
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(false))

    private fun bytes(op: String, kind: ClientKind, vararg p: Pair<String, Any>): Pair<Int, JsonObject> = runBlocking {
        val selected = dispatcher.dispatch(op, buildJsonObject { p.forEach { (k, v) -> if (v is Number) put(k, v) else put(k, v.toString()) } }, kind)
        DtaJson.encodeToString(io.yamsergey.dta.protocol.ops.Selected.serializer(), selected).toByteArray().size to selected.result.jsonObject
    }

    @Test
    fun `heap instances over MCP are fitted, concise to half the bound and detailed to the bound, and read on at an offset`() {
        val (concise, c) = bytes("runtime.heap.instances", ClientKind.MCP, "class" to "java.lang.String", "limit" to 1000)
        assertTrue(concise <= 32_768, "concise $concise")
        val kept = c["instances"]!!.jsonArray.size
        assertTrue(kept in 1..999 && "offset=$kept" in c["how"].toString(), c["how"].toString())
        val (detailed, _) = bytes("runtime.heap.instances", ClientKind.MCP, "class" to "java.lang.String", "limit" to 1000, "form" to "detailed")
        assertTrue(detailed <= 65_536, "detailed $detailed")
        assertEquals(1000, bytes("runtime.heap.instances", ClientKind.IDE, "class" to "java.lang.String", "limit" to 1000).second["instances"]!!.jsonArray.size, "the plugin gets the page whole")
    }

    @Test
    fun `a db page with the envelope fits half the bound`() {
        val (concise, c) = bytes("data.db.query", ClientKind.MCP, "store" to "db:s.db", "sql" to "SELECT * FROM s", "limit" to 1000)
        assertTrue(concise <= 32_768, "concise $concise")
        assertTrue(c["rows"]!!.jsonArray.size < 1000)
        val (detailed, _) = bytes("data.db.query", ClientKind.MCP, "store" to "db:s.db", "sql" to "SELECT * FROM s", "limit" to 1000, "form" to "detailed")
        assertTrue(detailed <= 65_536, "detailed $detailed")
    }
}
