package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 077 FR-002 (D-233, sibling of D-216): a network list or a timeline sequence whose filters match nothing says so and what was searched. */
class NothingMatchedTest {
    private val fake = FakeOperations()
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(false))

    private fun call(op: String, params: JsonObject): JsonObject = runBlocking { dispatcher.dispatch(op, params, ClientKind.MCP).result.jsonObject }

    @Test
    fun `network list with a url that matches nothing says so and names it`() {
        val a = call("network.list", buildJsonObject { put("url", "qa-no-such-url") })
        assertEquals(0, (a["entries"] as JsonArray).size)
        val note = a["note"]!!.jsonPrimitive.content
        assertTrue("nothing matched" in note && "qa-no-such-url" in note, note)
    }

    /** D-451: behind the device nothing is known to be absent: no "nothing matched". */
    @Test
    fun `an empty list behind the device does not say nothing matched`() {
        val behind = object : FakeOperations() {
            override suspend fun network(serial: String, pkg: String, query: io.yamsergey.dta.protocol.network.NetworkQuery) = super.network(serial, pkg, query).let { it.copy(coverage = it.coverage.copy(hostLagRecords = 5)) }
        }
        val a = runBlocking { OperationDispatcher(behind, Selector(behind::devices, behind::apps), agents = AgentSettings.inMemory(false)).dispatch("network.list", buildJsonObject { put("url", "x") }, ClientKind.MCP).result.jsonObject }
        assertEquals(null, a["note"])
    }

    @Test
    fun `a list without filters has no such statement`() {
        assertEquals(null, call("network.list", JsonObject(emptyMap()))["note"])
    }

    @Test
    fun `timeline sequence with kinds that match nothing says so and names them`() {
        val a = call("timeline.sequence", buildJsonObject { put("kinds", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("app/qa.none")))) })
        val note = a["note"]!!.jsonPrimitive.content
        assertTrue("nothing matched" in note && "app/qa.none" in note, note)
        assertEquals(null, call("timeline.sequence", JsonObject(emptyMap()))["note"])
    }

    /** D-233 again: process boundaries come whatever the filter (as loss gaps do for events); they are not a match. */
    @Test
    fun `a sequence holding only a process boundary still says nothing matched`() {
        fake.sequence = io.yamsergey.dta.protocol.timeline.SequencePage(
            listOf(io.yamsergey.dta.protocol.timeline.SequenceStep(wallMs = 1, from = "app", label = "process started", boundary = true)), 1, emptyList(),
        )
        val kinds = JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("app/qa.none")))
        val note = call("timeline.sequence", buildJsonObject { put("kinds", kinds) })["note"]!!.jsonPrimitive.content
        assertTrue("nothing matched" in note && "app/qa.none" in note, note)
        assertEquals(null, call("timeline.sequence", JsonObject(emptyMap()))["note"], "no filter, no statement")
    }

    /** D-285 (072): to an agent whose values are redacted the note does not echo the query's words; the plugin's connection may read them. */
    @Test
    fun `the note does not echo the query's words to a redacted connection`() {
        val masked = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(true))
        fun note(kind: io.yamsergey.dta.protocol.ops.ClientKind, op: String, vararg p: Pair<String, String>) = runBlocking {
            masked.dispatch(op, buildJsonObject { p.forEach { (k, v) -> put(k, v) } }, kind).result.jsonObject["note"]!!.jsonPrimitive.content
        }
        for (kind in listOf(io.yamsergey.dta.protocol.ops.ClientKind.MCP, io.yamsergey.dta.protocol.ops.ClientKind.CLI, io.yamsergey.dta.protocol.ops.ClientKind.MCP_HTTP)) {
            val listed = note(kind, "network.list", "q" to "SEED-TOKEN-abc", "url" to "/x")
            assertTrue("SEED-TOKEN-abc" !in listed && "q: 1 word, not shown" in listed && "url: given, not shown" in listed && "/x" !in listed, "$kind: $listed")
            val sequence = note(kind, "timeline.sequence", "q" to "SEED-TOKEN-abc")
            assertTrue("SEED-TOKEN-abc" !in sequence && "q: 1 word, not shown" in sequence, "$kind: $sequence")
        }
        assertTrue("SEED-TOKEN-abc" in note(io.yamsergey.dta.protocol.ops.ClientKind.IDE, "network.list", "q" to "SEED-TOKEN-abc"))
    }

    /** D-291 (D-285): the command line's note names the scope and the way out like the agent's, and keeps a structured filter of the query line named: only free text is hidden. */
    /** D-305 (the sweep): a list of values asked for is said as `name=a,b`, not as the JSON the call carried it in. */
    @Test
    fun `a list filter is named by its values`() {
        val said = io.yamsergey.dta.protocol.answers.NothingMatched.asked(buildJsonObject { put("kinds", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("app/qa.none")); add(JsonPrimitive("ui/toast")) }) }, false)
        assertEquals(listOf("kinds=app/qa.none,ui/toast"), said)
    }

    @Test
    fun `the note to the command line names the scope and the way out, and keeps status named inside the query line`() {
        val masked = OperationDispatcher(fake, Selector(fake::devices, fake::apps), agents = AgentSettings.inMemory(true))
        fun note(vararg p: Pair<String, String>) = runBlocking {
            masked.dispatch("network.search", buildJsonObject { p.forEach { (k, v) -> put(k, v) } }, io.yamsergey.dta.protocol.ops.ClientKind.CLI).result.jsonObject["note"]!!.jsonPrimitive.content
        }
        val mixed = note("q" to "status:404 token", "archiveScope" to "all")
        assertTrue("status=404" in mixed && "status:404" !in mixed && "1 word" in mixed && "token" !in mixed, mixed)
        assertTrue("in the whole archive" in mixed && "`dta network list --archive-scope all` without the query lists every entry" in mixed, mixed)
        // The way out keeps the archive options: without them the list is the current run's, and refuses for a stopped app.
        val switched = runBlocking {
            masked.dispatch("network.search", buildJsonObject { put("q", "qa-no-such-word-162"); put("archive", JsonPrimitive(true)) }, io.yamsergey.dta.protocol.ops.ClientKind.CLI).result.jsonObject["note"]!!.jsonPrimitive.content
        }
        assertTrue("`dta network list --archive` without the query" in switched, switched)
        val part = note("q" to "qa-no-such-word-162", "archiveScope" to "version:1.2")
        assertTrue("in the archive part version:1.2" in part && "current run" !in part, part)
        val words = note("q" to "qa-no-such-word-162")
        assertTrue("q: 1 word, not shown" in words && "qa-no-such-word-162" !in words && "in the app's current run" in words, words)
        val pattern = note("q" to "body:/qa-none-[0-9]{9}/")
        assertTrue("qa-none" !in pattern && "1 word" in pattern, pattern)
    }
}
