package io.yamsergey.dta.protocol.network

import io.yamsergey.dta.protocol.rpc.DtaJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.put

/**
 * D-041 (NET-RED-034): a streamed search gathered into one answer (CLI `--json`, MCP `network_search`)
 * says it is redacted, as the stream's final event does (004 FR-032, 071 find contract).
 */
class FindCollectorTest {
    private fun collected(vararg events: FoundEvent): JsonObject = FindCollector().apply { events.forEach { take(it) } }.json()

    @Test
    fun `the gathered answer carries the final event's redaction, applied stated`() {
        val page = collected(
            FoundEvent("f1", FindState.SEARCHING),
            FoundEvent("f1", FindState.DONE, redaction = RedactionInfo(masked = listOf(MaskedLocation("entry r1:1 url.query access_token", "0123456789ab", 6)))),
        )
        val redaction = page["redaction"]!!.jsonObject
        assertEquals("true", redaction["applied"]!!.jsonPrimitive.content)
        assertEquals(listOf("entry r1:1 url.query access_token"), redaction["masked"]!!.jsonArray.map { it.jsonObject["place"]!!.jsonPrimitive.content })
        assertEquals("done", page["state"]!!.jsonPrimitive.content)
    }

    @Test
    fun `twin - without redaction the answer states none`() {
        val page = collected(FoundEvent("f1", FindState.DONE))
        assertNull(page["redaction"])
    }

    @Test
    fun `a redaction with nothing masked still says it was applied`() {
        val json = DtaJson.encodeToJsonElement(RedactionInfo.serializer(), RedactionInfo()).jsonObject
        assertEquals("true", json["applied"]!!.jsonPrimitive.content)
    }

    /** D-285 (072: a redacted value never appears in any output) and D-286 (no answer names an internal parameter). */
    @Test
    fun `the nothing-matched note does not echo the query's words when values are redacted, and never names a parameter that starts with an underscore`() {
        fun note(redaction: RedactionInfo?, vararg extra: Pair<String, String>): String {
            val c = FindCollector()
            c.take(FoundEvent("s1", FindState.DONE, redaction = redaction, scope = HistoryScope(false, 0)))
            val params = kotlinx.serialization.json.buildJsonObject {
                put("q", "SEED-TOKEN-abc other"); put("url", "/status/404"); put("_agentSession", "0f1e2d3c-uuid"); put("device", "emulator-5554"); extra.forEach { (k, v) -> put(k, v) }
            }
            return c.nothingMatched(params)!!
        }
        val redacted = note(RedactionInfo(applied = true, forAgents = true))
        assertTrue("SEED-TOKEN-abc" !in redacted && "other" !in redacted, redacted)
        assertTrue("q: 2 words, not shown" in redacted && "the app's current run" in redacted && "network.list without the query" in redacted, redacted)
        assertTrue("url: given, not shown" in redacted && "/status/404" !in redacted, "free text is named by field only: $redacted")
        assertTrue("status=404" in note(RedactionInfo(applied = true, forAgents = true), "status" to "404"), "a structured value stays named")
        assertTrue("_agentSession" !in redacted && "0f1e2d3c" !in redacted, redacted)
        val plain = note(null)
        assertTrue("q=SEED-TOKEN-abc other" in plain && "_agentSession" !in plain, "the plugin's own connection may read its words: $plain")
    }

    @Test
    fun `a structured filter inside the query line stays named for a redacted connection, the words and free-text filters do not`() {
        val params = kotlinx.serialization.json.buildJsonObject { put("q", "status:404 -method:GET token url:/x?k=SEED") }
        val said = io.yamsergey.dta.protocol.answers.NothingMatched.asked(params, redacted = true).single()
        assertEquals("q: status=404 -method=GET and 2 words, not shown", said)
        assertEquals(listOf("q=status:404 -method:GET token url:/x?k=SEED"), io.yamsergey.dta.protocol.answers.NothingMatched.asked(params, redacted = false))
    }
}
