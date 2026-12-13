package io.yamsergey.dta.daemon.server

import io.yamsergey.dta.daemon.AgentSettings
import io.yamsergey.dta.protocol.ops.ClientKind
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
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
}
