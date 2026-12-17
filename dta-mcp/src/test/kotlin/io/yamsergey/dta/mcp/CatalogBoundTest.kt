package io.yamsergey.dta.mcp

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.daemon.server.FakeOperations
import io.yamsergey.dta.daemon.server.FakeSidekick
import io.yamsergey.dta.daemon.server.OperationDispatcher
import io.yamsergey.dta.daemon.server.Selector
import io.yamsergey.dta.protocol.data.*
import io.yamsergey.dta.protocol.layout.*
import io.yamsergey.dta.protocol.network.*
import io.yamsergey.dta.protocol.ops.Catalog
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.timeline.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.extension.ExtendWith
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 077 G1 (SC-001, R12): every operation an agent is offered, through the dispatcher (FakeOperations, FakeSidekick) and the real
 * MCP tools and [ResultBound], over fixture data ten times the bound. With 077 the bound is a safety net: not one answer may
 * reach it, and an answer that left items out says what and how to get them (`omitted`/`how`, a cursor, or a file).
 */
@ExtendWith(NoBoundHits::class)
class CatalogBoundTest : BoundFixtures() {
    @Test
    fun `every operation an agent is offered is driven here or small by what it is`() {
        val driven = cases.map { it.op }.toSet()
        val named = Catalog.agentTools.map { it.name }.toSet()
        assertEquals(emptyList(), named.filter { it !in driven && it !in smallByNature }, "operations with neither a ten-times case nor a reason")
        assertEquals(emptyList(), (driven + smallByNature.keys).filter { it !in named }, "cases for operations that are not offered to agents")
        assertEquals(emptyList(), driven.filter { it in smallByNature }, "both driven and called small")
    }

    @TestFactory
    fun `no answer reaches the bound and each says what it left out`(): List<DynamicTest> = settings.flatMap { (masking, setting) -> cases.map { case ->
        DynamicTest.dynamicTest("${case.label} ($setting)") {
            val tools = toolsWith(masking)
            val before = BoundHits.shared.records().size
            val spec = Catalog.agentTools.first { it.name == case.op }
            val out = runBlocking { tools.invoke(spec.toolName, case.params) }
            assertFalse(out.isError, "${case.label}: ${out.text}")
            val hits = BoundHits.shared.records().drop(before).filter { it.op == case.op }
            assertEquals(emptyList(), hits, "${case.label}: the bound cut or replaced the answer")
            assertTrue(out.text.toByteArray().size <= bound, "${case.label}: ${out.text.length} bytes")
            val answer = DtaJson.parseToJsonElement(out.text.substringBefore("\n\n"))
            assertEquals(emptyList(), internalNames(answer), "${case.label}: a note or how names an internal parameter")
            assertFalse(out.text.contains("\"tooLarge\""), "${case.label}: tooLarge")
            if (case.leavesOut && !(masking && (case.op in maskedWhole || case.maskedFits))) assertEquals(emptyList(), statementMisses(answer, case.op), "${case.label}: left items out without a concrete statement")
        }
    } }

    /**
     * D-237: the bound is a net, for the detailed form too. Every case whose operation has a `form` is asked detailed as an agent can ask
     * it: the answer is within the bound, never cut or tooLarge, and says what it left out.
     */
    @TestFactory
    fun `a detailed answer to an agent is fitted, never the bound's cut`(): List<DynamicTest> = settings.flatMap { (masking, setting) ->
        cases.filter { c -> Catalog.agentTools.first { it.name == c.op }.param("form") != null }.map { case ->
            DynamicTest.dynamicTest("${case.label} detailed ($setting)") {
                val tools = toolsWith(masking)
                val before = BoundHits.shared.records().size
                val spec = Catalog.agentTools.first { it.name == case.op }
                val out = runBlocking { tools.invoke(spec.toolName, JsonObject(case.params + ("form" to JsonPrimitive("detailed")))) }
                assertFalse(out.isError, "${case.label}: ${out.text}")
                assertEquals(emptyList(), BoundHits.shared.records().drop(before).filter { it.op == case.op }, "${case.label}: the bound cut or replaced the answer")
                assertFalse(out.text.contains("\"tooLarge\""), "${case.label}: tooLarge")
                assertTrue(out.text.toByteArray().size <= bound, "${case.label}: ${out.text.length} bytes")
                val answer = DtaJson.parseToJsonElement(out.text.substringBefore("\n\n"))
                assertEquals(emptyList(), internalNames(answer), "${case.label}: a note or how names an internal parameter")
                if (case.leavesOut && case.op !in whollyFitDetailed && !(masking && (case.op in maskedWhole || case.maskedFits))) assertEquals(emptyList(), statementMisses(answer, case.op), "${case.label}: left items out without a concrete statement")
            }
        }
    }

    /** Operations whose fixture fits the bound whole in the detailed form (the concise one is cut at half of it): nothing to state. */
    private val whollyFitDetailed = setOf("timeline.sequence")

    /** Answers that are one masked value while masking is on (a text file is masked whole): nothing is left out of them. */
    private val maskedWhole = setOf("data.files.read")

    /**
     * CLIENT-060: an answer that left items out states it concretely: an object holding `omitted` (each item with a count above zero, or a
     * cursor) and a `how` that names a parameter of this very operation the caller can pass (`output=`, `since=`, `offset=`, `node=` ...),
     * not any one of omitted/how/file/next anywhere. The misses; empty is a statement that holds.
     */
    private fun statementMisses(e: JsonElement, op: String): List<String> {
        // A page that ended at its own `limit` (not cut for the budget) says where it goes on: its cursor, which the operation takes back (069: no counts).
        val holder = findHolder(e) ?: return if (op in pagedByLimit && hasCursor(e)) emptyList() else listOf("no object holds both `omitted` and `how` (answer keys: ${(e as? JsonObject)?.keys})")
        val misses = mutableListOf<String>()
        val omitted = holder["omitted"] as? JsonArray ?: return listOf("`omitted` is not a list")
        if (omitted.isEmpty()) misses += "`omitted` is empty"
        omitted.forEach { o ->
            val count = ((o as? JsonObject)?.get("count") as? JsonPrimitive)?.content?.toLongOrNull()
            val hasCursor = ((o as? JsonObject)?.get("next") as? JsonPrimitive)?.content?.let { it != "null" } == true
            if ((count == null || count <= 0) && !hasCursor) misses += "omitted item without a count above zero or a cursor: $o"
        }
        val how = (holder["how"] as? JsonPrimitive)?.content.orEmpty()
        val params = Catalog.agentTools.first { it.name == op }.params.map { it.name }.toSet() + setOf("output", "form", "fields")
        val named = Regex("""([A-Za-z]+)=""").findAll(how).map { it.groupValues[1] }.toSet()
        if (named.none { it in params }) misses += "`how` names no parameter of $op ($params) in the form name=: '$how'"
        return misses
    }

    /** D-286: the words of a `note` or a `how` never name a parameter that starts with `_` (the connection's own plumbing, `_agentSession`). */
    private fun internalNames(e: JsonElement): List<String> = when (e) {
        is JsonObject -> e.flatMap { (k, v) ->
            if ((k == "note" || k == "how") && v is JsonPrimitive && v.isString) Regex("""(^|[^A-Za-z0-9_])_[A-Za-z][A-Za-z0-9]*\s*[=:]""").findAll(v.content).map { it.value.trim() }.toList() else internalNames(v)
        }
        is JsonArray -> e.flatMap(::internalNames)
        else -> emptyList()
    }

    private val pagedByLimit = setOf("network.list", "network.search", "links.list", "timeline.events")

    private fun hasCursor(e: JsonElement): Boolean = when (e) {
        is JsonObject -> (e["next"] as? JsonPrimitive)?.let { it.content != "null" && it.content.isNotBlank() } == true || e.values.any(::hasCursor)
        is JsonArray -> e.any(::hasCursor)
        else -> false
    }

    private fun findHolder(e: JsonElement): JsonObject? = when (e) {
        is JsonObject -> if (e["omitted"] is JsonArray && (e["how"] as? JsonPrimitive)?.content?.isNotBlank() == true) e else e.values.firstNotNullOfOrNull(::findHolder)
        is JsonArray -> e.firstNotNullOfOrNull(::findHolder)
        else -> null
    }

    /**
     * D-231: an operation that advertises `output` must honour it. Each is driven here, or named with the test that does (an operation
     * that ignored `output` in the client's own path, as the streamed search did, is caught by the test named).
     */
    private val outputElsewhere = mapOf(
        "timeline.events" to "QaAgentPartsTest CLIENT-063 and PartsParityTest", "timeline.sequence" to "QaAgentPartsTest CLIENT-063",
        "runtime.viewmodels" to "PartsParityTest", "runtime.heap.instances" to "QaAgentPartsTest CLIENT-063", "runtime.heap.compare" to "McpHeapCompareBoundTest",
        "data.files.read" to "McpDataFilesTest / QaAgentPartsTest CLIENT-063 (the file's own bytes)", "network.body" to "network body tests (the body's bytes)",
        "network.export" to "its own HAR file (required output)",
    )

    /** D-268: a header value over the budget is a window of characters inside its item; `part` and `offset` read the next windows to the end. */
    @Test
    fun `a 1 MB header is read in windows by part and offset, each within the bound`() {
        val tools = toolsWith(false)
        fun call(vararg p: Pair<String, Any>): JsonObject {
            val out = runBlocking { tools.invoke("network_entry", params(*p)) }
            assertFalse(out.isError, out.text)
            assertTrue(out.text.toByteArray().size <= bound)
            return DtaJson.parseToJsonElement(out.text.substringBefore("\n\n")).jsonObject["result"]!!.jsonObject
        }
        val head = call("id" to "r1-1:2")
        val shown = head["entry"]!!.jsonObject["responseHeaders"]!!.jsonArray.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "x-mega" }
        val part = shown["part"]!!.jsonPrimitive.content
        assertEquals(1_000_000, shown["total"]!!.jsonPrimitive.content.toInt())
        val read = StringBuilder(shown["value"]!!.jsonPrimitive.content)
        assertTrue(read.length in 1 until 1_000_000)
        val item = head["omitted"]!!.jsonArray.map { it.jsonObject }.single { it["kind"]!!.jsonPrimitive.content == "value" }
        assertEquals(1_000_000 - read.length, item["count"]!!.jsonPrimitive.content.toInt())
        assertEquals(read.length.toString(), item["next"]!!.jsonPrimitive.content)
        assertTrue("offset=" in head["how"]!!.jsonPrimitive.content && "part=" in head["how"]!!.jsonPrimitive.content, head["how"].toString())
        var guard = 0
        while (read.length < 1_000_000 && guard++ < 200) {
            val w = call("id" to "r1-1:2", "part" to part, "offset" to read.length, "limit" to 16_000)
            val text = w["value"]!!.jsonPrimitive.content
            assertTrue(text.isNotEmpty())
            read.append(text)
        }
        assertEquals(megaHeader, read.toString(), "the windows read to the end are the header")
    }

    /** D-280: the 200 KB title is a window inside its event; the page keeps its other events; parts read it on to the end. */
    @Test
    fun `a 200 KB event is a window, the page keeps its other events and the title is read on by part and offset`() {
        val tools = toolsWith(false)
        fun call(tool: String, p: JsonObject): JsonObject {
            val out = runBlocking { tools.invoke(tool, p) }
            assertFalse(out.isError, out.text)
            assertTrue(out.text.toByteArray().size <= bound)
            return DtaJson.parseToJsonElement(out.text.substringBefore("\n\n")).jsonObject["result"]!!.jsonObject
        }
        val page = call("timeline_events", bigEventKinds)
        assertEquals(listOf("e:1", "e:big", "e:2"), page["events"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        val item = page["omitted"]!!.jsonArray.map { it.jsonObject }.single { it["kind"]!!.jsonPrimitive.content == "value" }
        val part = item["part"]!!.jsonPrimitive.content
        assertEquals("e:big/title", part)
        assertEquals(200_000, item["total"]!!.jsonPrimitive.content.toInt())
        val causes = call("timeline_causes", params("event" to "e:big", "depth" to 1))
        assertEquals("e:big", causes["root"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        val read = StringBuilder(page["events"]!!.jsonArray[1].jsonObject["title"]!!.jsonPrimitive.content)
        assertEquals(item["next"]!!.jsonPrimitive.content.toInt(), read.length)
        var guard = 0
        while (read.length < 200_000 && guard++ < 50) {
            val w = call("timeline_events", params("part" to part, "offset" to read.length, "limit" to 16_000))
            read.append(w["value"]!!.jsonPrimitive.content)
        }
        assertEquals(bigTitle, read.toString())
    }

    @Test
    fun `every operation that advertises output is driven with it or named with the test that does`() {
        val advertising = Catalog.agentTools.filter { it.param("output") != null }.map { it.name }.toSet()
        val driven = fileTargetCases.map { it.first }.toSet()
        assertEquals(emptyList(), advertising.filter { it !in driven && it !in outputElsewhere }, "operations offering output that nothing drives")
        assertEquals(emptyList(), (driven + outputElsewhere.keys).filter { it !in advertising }, "cases for operations that do not offer output")
    }

    private val fileTargetCases = listOf(
        Triple("data.db.query", params("store" to "db:app.db", "sql" to "SELECT * FROM notes"), queryRows.rows.size),
        Triple("network.script.logs", JsonObject(emptyMap()), scriptLines.lines.size),
        Triple("runtime.di", JsonObject(emptyMap()), di.graphs.sumOf { it.bindings.size }),
        Triple("layout.tree", JsonObject(emptyMap()), 0),
        Triple("layout.tree", params("type" to "TextView"), treeMatches.size),
        Triple("network.entry", params("id" to "r1-1:1"), fatEntry.requestHeaders!!.size + fatEntry.responseHeaders!!.size),
        Triple("runtime.viewmodel", params("part" to "v1"), 0),
        Triple("data.list", JsonObject(emptyMap()), storeList.stores.size),
        Triple("data.db.schema", params("store" to "db:app.db"), schemaDb.objects.size),
        Triple("data.prefs.read", params("store" to "prefs:settings"), prefs.entries.size),
        Triple("data.proto.read", params("store" to "datastore:profile.pb"), 30_000),
        Triple("data.files.list", params("path" to "data:/files"), files.entries.size),
        Triple("runtime.threads", JsonObject(emptyMap()), threads.threads.size),
        Triple("runtime.functions", JsonObject(emptyMap()), functions.functions.size),
        Triple("runtime.activities", JsonObject(emptyMap()), activities.activities.size),
        Triple("runtime.navigation", JsonObject(emptyMap()), navigation.hosts.size),
        Triple("state.graph", JsonObject(emptyMap()), graph.nodes.size + graph.transitions.size),
        Triple("state.path", params("from" to "s1"), path.steps.size),
        Triple("timeline.causes", params("event" to "e:1"), chain.nodes.size + chain.links.size),
        Triple("network.list", JsonObject(emptyMap()), bigEntries.size),
        Triple("network.search", params("q" to "match"), bigEntries.size),
        Triple("links.list", JsonObject(emptyMap()), bigEntries.size),
    )

    @TestFactory
    fun `a file target holds the whole answer`(): List<DynamicTest> = fileTargetCases.map { (op, base, items) ->
        DynamicTest.dynamicTest("$op output") {
            val tools = toolsWith(true)
            val file = File(dir, "$op.jsonl")
            val spec = Catalog.agentTools.first { it.name == op }
            val before = BoundHits.shared.records().size
            val out = runBlocking { tools.invoke(spec.toolName, JsonObject(base + ("output" to JsonPrimitive(file.path)))) }
            assertFalse(out.isError, out.text)
            assertEquals(emptyList(), BoundHits.shared.records().drop(before).filter { it.op == op })
            val answer = DtaJson.parseToJsonElement(out.text.substringBefore("\n\n")).jsonObject
            val target = answer["result"]!!.jsonObject["file"]!!.jsonObject
            assertEquals(file.path, target["path"]!!.jsonPrimitive.content)
            val lines = file.readLines()
            assertEquals(file.length(), target["sizeBytes"]!!.jsonPrimitive.content.toLong())
            assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }, target["sha256"]!!.jsonPrimitive.content)
            assertEquals(lines.size - 1, target["items"]!!.jsonPrimitive.content.toInt(), "the item count is the lines after the header")
            if (items > 0) assertEquals(items, lines.size - 1, "every item is in the file")
        }
    }
}
