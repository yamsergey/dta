package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.network.EntryHits
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.ScriptLogLevel
import io.yamsergey.dta.protocol.network.ScriptLogLine
import io.yamsergey.dta.protocol.network.SearchHit
import io.yamsergey.dta.protocol.network.SearchPlace
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 077 FR-003 (D-234): `fields` keeps the chosen fields of each item and its ids, on every list that offers it. */
class RowFieldsTest {
    private val fake = FakeOperations().also {
        it.archiveHistory = listOf(HttpEntry("r1-1:1", "r1-1", 1_700_000_000_000, "okhttp3", method = "GET", url = "https://api.example.com/a", state = HttpState.COMPLETE, status = 200))
        it.searchEntries = listOf(EntryHits("r1-1:1", 1_700_000_000_000, listOf(SearchHit("r1-1:1", SearchPlace.URL, "a", 0, 1, io.yamsergey.dta.protocol.network.Fuzzy.Excerpt("a", 0, 1)))))
        it.scriptLogLines = listOf(ScriptLogLine(1, 10, ScriptLogLevel.LOG, message = "qa-tick 1"), ScriptLogLine(2, 20, ScriptLogLevel.LOG, message = "qa-tick 2"))
        it.sidekick = FakeSidekick { method, _ ->
            when (method) {
                "data_db_query" -> Json.parseToJsonElement("""{"store":"db:s.db","columns":["id","token"],"rows":[[{"type":"integer","value":"1"},{"type":"text","value":"t"}]],"offset":0,"total":1}""")
                "runtime_di" -> Json.parseToJsonElement("""{"graphs":[{"framework":"hilt","name":"g","bindings":[{"type":"A","name":"nA","kind":"injected","created":true,"id":"g.a"}]}]}""")
                else -> error(method)
            }
        }
    }
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(false))

    private fun call(op: String, vararg p: Pair<String, Any>): JsonObject = runBlocking {
        dispatcher.dispatch(op, buildJsonObject { p.forEach { (k, v) -> when (v) { is Boolean -> put(k, v); is Number -> put(k, v); is JsonArray -> put(k, v); else -> put(k, v.toString()) } } }, ClientKind.MCP).result.jsonObject
    }

    private fun fields(vararg f: String) = JsonArray(f.map { JsonPrimitive(it) })

    private fun keys(a: JsonObject, list: String) = a[list]!!.jsonArray.flatMap { it.jsonObject.keys }.toSet()

    @Test
    fun `network list keeps the chosen field and the id`() {
        val a = call("network.list", "archive" to true, "fields" to fields("type"))
        assertEquals(setOf("id", "type"), keys(a, "entries"))
        assertEquals(setOf("id", "url"), keys(call("network.list", "archive" to true, "fields" to fields("url")), "entries"))
        assertTrue(keys(call("network.list", "archive" to true), "entries").size > 3)
        assertFailsWith<Exception> { call("network.list", "fields" to fields("nope")) }
    }

    @Test
    fun `network search keeps the chosen field and the id, not the hits`() {
        assertEquals(setOf("id", "timeMs"), keys(call("network.search", "q" to "a", "fields" to fields("timeMs")), "entries"))
    }

    @Test
    fun `script log lines keep the chosen field and seq`() {
        assertEquals(setOf("seq", "message"), keys(call("network.script.logs", "fields" to fields("message")), "lines"))
        assertFailsWith<Exception> { call("network.script.logs", "fields" to fields("nope")) }
    }

    @Test
    fun `runtime di bindings keep the chosen field and the id`() {
        assertEquals(setOf("id", "type"), keys(call("runtime.di", "fields" to fields("type")), "bindings"))
        val detailed = call("runtime.di", "form" to "detailed", "fields" to fields("kind"))
        assertEquals(setOf("id", "kind"), detailed["graphs"]!!.jsonArray.flatMap { g -> g.jsonObject["bindings"]!!.jsonArray.flatMap { it.jsonObject.keys } }.toSet())
    }

    @Test
    fun `a db query keeps the chosen columns`() {
        val a = call("data.db.query", "store" to "db:s.db", "sql" to "SELECT * FROM s", "fields" to fields("token"))
        assertEquals(listOf("token"), a["columns"]!!.jsonArray.map { (it as JsonPrimitive).content })
        assertEquals(1, a["rows"]!!.jsonArray.single().jsonArray.size)
        assertFailsWith<Exception> { call("data.db.query", "store" to "db:s.db", "sql" to "SELECT * FROM s", "fields" to fields("nope")) }
    }

    @Test
    fun `a db query file holds one object of column to cell a row line (D-232)`() {
        val f = java.io.File(java.nio.file.Files.createTempDirectory("dbq").toFile(), "q.jsonl")
        call("data.db.query", "store" to "db:s.db", "sql" to "SELECT * FROM s", "output" to f.path)
        val lines = f.readLines().filter { it.isNotBlank() }
        assertEquals(2, lines.size)
        val row = Json.parseToJsonElement(lines[1]).jsonObject
        assertEquals(setOf("id", "token"), row.keys)
        assertEquals("t", (row["token"]!!.jsonObject["value"] as JsonPrimitive).content)
    }

    /** D-248: the search file's header line says it is masked for an agent (072 FR-004), as the list file's does. */
    @Test
    fun `a network search file written for an agent says in its header that it is redacted`() {
        val masked = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(true))
        for (op in listOf("network.search", "network.list")) {
            val f = java.io.File(java.nio.file.Files.createTempDirectory("hdr").toFile(), "o.jsonl")
            runBlocking { masked.dispatch(op, buildJsonObject { put("q", "a"); put("archive", true); put("output", f.path) }, ClientKind.MCP) }
            val header = Json.parseToJsonElement(f.readLines().first()).jsonObject
            assertEquals("true", header["redaction"]!!.jsonObject["applied"]!!.toString(), "$op header $header")
        }
        val ide = java.io.File(java.nio.file.Files.createTempDirectory("hdr").toFile(), "o.jsonl")
        runBlocking { masked.dispatch("network.search", buildJsonObject { put("q", "a"); put("output", ide.path) }, ClientKind.IDE) }
        assertEquals(null, Json.parseToJsonElement(ide.readLines().first()).jsonObject["redaction"], "the plugin's file is not marked")
    }

    /** D-259 (CLIENT-078): the cursor of a cut page of script logs is the next line (`since` reads seq >= since), so pages join once, in order. */
    @Test
    fun `script log pages cut for an agent join without a repeat`() {
        fake.scriptLogLines = (1L..400L).map { ScriptLogLine(it, it, ScriptLogLevel.LOG, message = "qa-big $it " + "0".repeat(300)) }
        val seen = mutableListOf<Long>()
        var since = 0L
        for (page in 0 until 20) {
            val a = call("network.script.logs", "since" to since, "form" to "detailed")
            seen += a["lines"]!!.jsonArray.map { (it.jsonObject["seq"] as JsonPrimitive).content.toLong() }
            if (seen.lastOrNull() == 400L) break
            since = (a["next"] as JsonPrimitive).content.toLong()
        }
        assertEquals((1L..400L).toList(), seen)
    }
}
