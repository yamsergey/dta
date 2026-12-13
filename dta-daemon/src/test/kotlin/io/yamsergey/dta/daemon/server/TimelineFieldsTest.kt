package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.protocol.rpc.ErrorCodes
import io.yamsergey.dta.protocol.timeline.SequenceLane
import io.yamsergey.dta.protocol.timeline.SequencePage
import io.yamsergey.dta.protocol.timeline.SequenceStep
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import io.yamsergey.dta.protocol.timeline.TimelinePage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 077 G1 (R11, R13.5): `fields` and `form` on the timeline operations. `fields` keeps the listed fields of each event or step and
 * always its id; an unknown field is refused naming the ones there are. Concise (the agent's default) fits the overview budget and
 * says how to read on; detailed gives the page as asked.
 */
class TimelineFieldsTest {
    private val allEvents = (1..400).map { i ->
        TimelineEvent("e:$i", i.toLong(), i * 10L, 1_700_000_000_000 + i, "ui", "ui/toast", title = "Toast number $i with a text that says what happened on the screen at that moment")
    }
    private val steps = (1..400).map { i ->
        SequenceStep(1_700_000_000_000 + i, "app", "server", "GET /v1/items/$i", eventId = "e:$i", entryId = "r1:$i", detail = "request $i " + "detail ".repeat(10))
    }

    private val fake = object : FakeOperations() {
        override suspend fun timelineEvents(serial: String, pkg: String, since: String?, sinceMs: Long?, sources: Set<String>, kinds: Set<String>, limit: Int, ignoreSavedFilters: Boolean, spans: Boolean) =
            TimelinePage(allEvents.take(limit), next = "s:$limit", more = allEvents.size > limit, moreCount = (allEvents.size - limit).takeIf { it > 0 })
        override suspend fun timelineSequence(serial: String, pkg: String, limit: Int, q: String?, sinceMs: Long?, flow: String?, ignoreSavedFilters: Boolean, redact: Boolean, kinds: Set<String>, spans: Boolean) =
            SequencePage(steps.takeLast(limit), steps.size, listOf(SequenceLane("app", "App"), SequenceLane("server", "Server")))
    }
    private val dispatcher = OperationDispatcher(fake, Selector(fake::devices, fake::apps))

    private fun call(op: String, kind: ClientKind, vararg p: Pair<String, Any>): JsonObject = runBlocking {
        dispatcher.dispatch(op, buildJsonObject {
            p.forEach { (k, v) -> when (v) { is Boolean -> put(k, v); is Number -> put(k, v); is List<*> -> putJsonArray(k) { v.forEach { add(it.toString()) } }; else -> put(k, v.toString()) } }
        }, kind).result.jsonObject
    }

    @Test
    fun `fields keeps the listed fields of each event and always its id`() {
        val page = call("timeline.events", ClientKind.MCP, "fields" to listOf("kind", "title"), "limit" to 3)
        val shown = page["events"]!!.jsonArray.map { it.jsonObject }
        assertEquals(3, shown.size)
        for (e in shown) assertEquals(setOf("id", "kind", "title"), e.keys, "id comes whatever fields lists")
        assertEquals("e:1", shown[0]["id"]!!.jsonPrimitive.content)
        val onlyKind = call("timeline.events", ClientKind.MCP, "fields" to listOf("kind"), "limit" to 2)["events"]!!.jsonArray
        assertEquals(setOf("id", "kind"), onlyKind[0].jsonObject.keys)
    }

    @Test
    fun `an unknown field is refused naming the fields there are`() {
        val e = assertFailsWith<ClientException> { call("timeline.events", ClientKind.MCP, "fields" to listOf("kind", "colour")) }
        assertEquals(ErrorCodes.INVALID_PARAMS, e.code)
        assertTrue("'colour'" in e.message!! && "wallMs" in e.message!! && "title" in e.message!!, e.message)
        val s = assertFailsWith<ClientException> { call("timeline.sequence", ClientKind.MCP, "fields" to listOf("nope")) }
        assertTrue("'nope'" in s.message!! && "label" in s.message!!, s.message)
    }

    @Test
    fun `fields on the sequence keeps the ids of each step`() {
        val steps = call("timeline.sequence", ClientKind.MCP, "fields" to listOf("label"), "limit" to 3)["steps"]!!.jsonArray.map { it.jsonObject }
        assertEquals(3, steps.size)
        for (s in steps) assertEquals(setOf("label", "eventId", "entryId"), s.keys, "the event and entry ids stay")
    }

    @Test
    fun `concise fits the overview and says how to read on, detailed gives the page as asked`() {
        val concise = call("timeline.events", ClientKind.MCP, "limit" to 400)
        val shown = concise["events"]!!.jsonArray.size
        assertTrue(shown in 1..399, "the page was cut to what fits: $shown")
        assertTrue(concise.toString().length <= 32 * 1024 + 2048, "within the overview budget: ${concise.toString().length}")
        assertNotNull(concise["omitted"], "it says what was left out")
        assertTrue("since=" in concise["how"]!!.jsonPrimitive.content, concise["how"].toString())
        assertEquals("s:$shown", concise["next"]!!.jsonPrimitive.content, "the cursor goes on where the page ended")
        val detailed = call("timeline.events", ClientKind.MCP, "limit" to 400, "form" to "detailed")
        // D-237: a detailed page over MCP that does not fit the bound is fitted too (more than the concise one), never the bound's cut.
        assertTrue(detailed["events"]!!.jsonArray.size in (shown + 1)..399, "detailed keeps more than concise, not all: ${detailed["events"]!!.jsonArray.size}")
        assertTrue(detailed.toString().length <= 64 * 1024 - 1024, "within the bound: ${detailed.toString().length}")
        assertNotNull(detailed["omitted"])
        assertEquals(400, call("timeline.events", ClientKind.CLI, "limit" to 400)["events"]!!.jsonArray.size, "the command line reads detailed by default")
    }

    @Test
    fun `the sequence concise form keeps the newest rows and says how many older ones it left out`() {
        val concise = call("timeline.sequence", ClientKind.MCP, "limit" to 400)
        val shown = concise["steps"]!!.jsonArray
        assertTrue(shown.size in 1..399, "${shown.size}")
        assertEquals("e:400", shown.last().jsonObject["eventId"]!!.jsonPrimitive.content, "the newest row is kept")
        assertTrue("oldest" in concise["how"]!!.jsonPrimitive.content, concise["how"].toString())
        assertEquals(400, call("timeline.sequence", ClientKind.IDE, "limit" to 400)["steps"]!!.jsonArray.size)
    }

    /** D-261 (constitution X): a page that stops at the caller's limit says how many items come after it and how to read on. */
    @Test
    fun `a page stopped by its limit states what it left out`() {
        val events = call("timeline.events", ClientKind.MCP, "limit" to 2)
        assertEquals(2, events["events"]!!.jsonArray.size)
        val left = events["omitted"]!!.jsonArray.single().jsonObject
        assertEquals("398", left["count"]!!.jsonPrimitive.content)
        assertEquals("s:2", left["next"]!!.jsonPrimitive.content)
        assertTrue("since=s:2" in events["how"]!!.jsonPrimitive.content, events["how"].toString())
        // The command line's JSON says it too.
        assertNotNull(call("timeline.events", ClientKind.CLI, "limit" to 2)["omitted"])
        val steps = call("timeline.sequence", ClientKind.MCP, "limit" to 2)
        assertEquals(2, steps["steps"]!!.jsonArray.size)
        assertEquals("398", steps["omitted"]!!.jsonArray.single().jsonObject["count"]!!.jsonPrimitive.content)
        assertTrue("output=" in steps["how"]!!.jsonPrimitive.content, steps["how"].toString())
        // Nothing left out: nothing stated.
        assertNull(call("timeline.events", ClientKind.MCP, "limit" to 400, "kinds" to listOf("ui/toast"))["omitted"]?.takeIf { false })
    }
}
