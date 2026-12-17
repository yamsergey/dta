package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 077 FR-002, constitution X (D-261, D-262): what a heap page's limit or an array's cap leaves out is stated with its count and the offset that reads on. */
class HeapLimitStatementTest {
    private val fake = FakeOperations().also {
        it.sidekick = FakeSidekick { method, p ->
            when (method) {
                "runtime_heap_instances" -> {
                    val offset = (p["offset"] as JsonPrimitive).content.toInt()
                    val limit = (p["limit"] as JsonPrimitive).content.toInt()
                    val rows = (offset until minOf(offset + limit, 40)).joinToString(",") { """{"id":${4294967296L + it},"className":"app.A","bytes":24}""" }
                    Json.parseToJsonElement("""{"className":"app.A","total":40,"offset":$offset,"instances":[$rows]}""")
                }
                "runtime_heap_fields" -> {
                    val offset = (p["offset"] as? JsonPrimitive)?.content?.toInt() ?: 0
                    val limit = (p["limit"] as? JsonPrimitive)?.content?.toInt() ?: 1000
                    val rows = (offset until minOf(offset + limit, 5000, offset + 1000)).joinToString(",") { """{"name":"[$it]","declaredIn":"int[]","type":"int","value":$it}""" }
                    Json.parseToJsonElement("""{"fields":{"instance":1,"className":"int[]","fields":[$rows],"elements":5000,"offset":$offset}}""")
                }
                else -> error(method)
            }
        }
    }
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(false))

    private fun call(op: String, kind: ClientKind, vararg p: Pair<String, Any>): JsonObject = runBlocking {
        dispatcher.dispatch(op, buildJsonObject { p.forEach { (k, v) -> if (v is Number) put(k, v) else if (v is Boolean) put(k, v) else put(k, v.toString()) } }, kind).result.jsonObject
    }

    @Test
    fun `a page of instances that stops at its limit says how many are after it and the offset`() {
        for (kind in listOf(ClientKind.MCP, ClientKind.CLI)) {
            val a = call("runtime.heap.instances", kind, "class" to "app.A", "limit" to 2)
            assertEquals(2, a["instances"]!!.jsonArray.size)
            val left = a["omitted"]!!.jsonArray.single().jsonObject
            assertEquals("more", left["kind"]!!.jsonPrimitive.content)
            assertEquals("38", left["count"]!!.jsonPrimitive.content, "$kind")
            assertEquals("2", left["next"]!!.jsonPrimitive.content)
            assertTrue((if (kind == ClientKind.CLI) "--offset 2" else "offset=2") in a["how"]!!.jsonPrimitive.content, a["how"].toString())
        }
        val whole = call("runtime.heap.instances", ClientKind.MCP, "class" to "app.A", "limit" to 1000)
        assertEquals(40, whole["instances"]!!.jsonArray.size)
        assertEquals(null, whole["omitted"], "a page that holds all of them states nothing")
    }

    @Test
    fun `an array past its cap says how many elements are beyond, together with what the budget cut`() {
        for ((kind, form) in listOf(ClientKind.MCP to "concise", ClientKind.MCP to "detailed", ClientKind.CLI to "detailed")) {
            val a = call("runtime.heap.fields", kind, "instance" to 1, "values" to true, "form" to form)
            val shown = a["fields"]!!.jsonObject["fields"]?.jsonArray?.size ?: 0
            val left = a["omitted"]!!.jsonArray.sumOf { (it.jsonObject["count"]!!.jsonPrimitive.content).toInt() }
            assertEquals(5000, shown + left, "$kind $form: shown $shown + left out $left")
            assertTrue((if (kind == ClientKind.CLI) "--offset $shown" else "offset=$shown") in a["how"]!!.jsonPrimitive.content, "$kind $form: ${a["how"]}")
        }
        val next = call("runtime.heap.fields", ClientKind.CLI, "instance" to 1, "values" to true, "offset" to 4500, "limit" to 500)
        assertEquals(500, next["fields"]!!.jsonObject["fields"]!!.jsonArray.size)
        assertEquals(null, next["omitted"], "the last page states nothing")
    }

    /** D-264: a page of 1000 cut for the budget and followed by more: the page's cut and the rest after it are two entries, and the counts add up. */
    @Test
    fun `a page cut for the budget and followed by more states each reason once`() {
        val big = FakeOperations().also { f ->
            f.sidekick = FakeSidekick { _, p ->
                val offset = (p["offset"] as JsonPrimitive).content.toInt()
                val limit = (p["limit"] as JsonPrimitive).content.toInt()
                val rows = (offset until offset + limit).joinToString(",") { """{"id":${4294967296L + it},"className":"java.lang.String","bytes":24,"state":"${"s".repeat(60)}"}""" }
                Json.parseToJsonElement("""{"className":"java.lang.String","total":5000,"offset":$offset,"instances":[$rows]}""")
            }
        }
        val d = OperationDispatcher(big, Selector(big::devices, big::apps), agents = AgentSettings.inMemory(false))
        val a = runBlocking { d.dispatch("runtime.heap.instances", buildJsonObject { put("class", "java.lang.String"); put("limit", 1000) }, ClientKind.MCP).result.jsonObject }
        val shown = a["instances"]!!.jsonArray.size
        val omitted = a["omitted"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("items", "more"), omitted.map { it["kind"]!!.jsonPrimitive.content })
        assertEquals(1000, shown + omitted[0]["count"]!!.jsonPrimitive.content.toInt(), "shown plus cut for the budget is the page of 1000")
        assertEquals(4000, omitted[1]["count"]!!.jsonPrimitive.content.toInt(), "the rest after the page")
        assertEquals(5000, shown + omitted.sumOf { it["count"]!!.jsonPrimitive.content.toInt() })
        assertEquals(shown.toString(), omitted[0]["next"]!!.jsonPrimitive.content)
        assertEquals(shown.toString(), omitted[1]["next"]!!.jsonPrimitive.content, "both read on where the shown ones end")
    }

    /** 078 FR-001, FR-004: `internals` is a parameter of the operation, passed on to the app; without it the app is not asked for it. */
    @Test
    fun `internals goes to the app`() {
        val asked = mutableListOf<String?>()
        val f = FakeOperations().also { it.sidekick = FakeSidekick { _, p ->
            asked += (p["internals"] as? JsonPrimitive)?.content
            Json.parseToJsonElement("""{"fields":{"instance":1,"className":"java.util.ArrayList","fields":[]}}""")
        } }
        val d = OperationDispatcher(f, Selector(f::devices, f::apps), agents = AgentSettings.inMemory(false))
        runBlocking {
            d.dispatch("runtime.heap.fields", buildJsonObject { put("instance", 1); put("internals", true) }, ClientKind.MCP)
            d.dispatch("runtime.heap.fields", buildJsonObject { put("instance", 1) }, ClientKind.MCP)
        }
        assertEquals(listOf("true", null), asked)
        assertTrue(io.yamsergey.dta.protocol.ops.OperationCatalog.all.single { it.name == "runtime.heap.fields" }.param("internals") != null)
    }
}
