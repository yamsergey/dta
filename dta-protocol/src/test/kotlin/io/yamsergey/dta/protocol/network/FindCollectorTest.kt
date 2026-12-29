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

    /** D-451: behind the device nothing is known to be absent: no "nothing matched". */
    @Test
    fun `a search behind the device does not say nothing matched`() {
        val c = FindCollector()
        c.take(FoundEvent("s1", FindState.DONE, scope = HistoryScope(false, 0, hostLagRecords = 5)))
        assertNull(c.nothingMatched(kotlinx.serialization.json.JsonObject(mapOf("q" to kotlinx.serialization.json.JsonPrimitive("x")))))
    }

    /** D-430: the list the note points to keeps the archive options; without them a stopped app refuses it. */
    @Test
    fun `the nothing-matched note of an archive search points to a list of the archive`() {
        val c = FindCollector()
        c.take(FoundEvent("s1", FindState.DONE, scope = HistoryScope(true, 0)))
        fun note(vararg params: Pair<String, kotlinx.serialization.json.JsonPrimitive>) =
            c.nothingMatched(kotlinx.serialization.json.JsonObject(mapOf("q" to kotlinx.serialization.json.JsonPrimitive("x")) + params), io.yamsergey.dta.protocol.answers.Syntax.CLI)!!
        val archive = note("archive" to kotlinx.serialization.json.JsonPrimitive(true))
        assertTrue("`dta network list --archive` without the query" in archive, archive)
        val part = note("archiveScope" to kotlinx.serialization.json.JsonPrimitive("all"))
        assertTrue("`dta network list --archive-scope all` without the query" in part, part)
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
        assertEquals("q: 2 words, not shown, status=404 -method=GET", said)
        assertEquals(listOf("q=status:404 -method:GET token url:/x?k=SEED"), io.yamsergey.dta.protocol.answers.NothingMatched.asked(params, redacted = false))
    }

    /** D-296 (constitution X): a search that stopped at the call's limit says what is left and how to read on, not only `state` and `next`. */
    @Test
    fun `a search stopped at its limit states the rest with the cursor, in omitted and how`() {
        val hit = { n: Int -> FoundItem(HttpEntry("r1:$n", "r1", n.toLong(), "okhttp3", method = "GET", url = "https://x/$n", state = HttpState.COMPLETE, status = 200)) }
        val page = collected(FoundEvent("f1", FindState.SEARCHING, items = listOf(hit(1), hit(2))), FoundEvent("f1", FindState.LIMIT, next = "r1:2"))
        val more = page["omitted"]!!.jsonArray.single().jsonObject
        assertEquals("more", more["kind"]!!.jsonPrimitive.content)
        assertEquals("r1:2", more["next"]!!.jsonPrimitive.content)
        assertEquals("entries", more["list"]!!.jsonPrimitive.content)
        assertTrue("cursor before=r1:2" in page["how"]!!.jsonPrimitive.content && "limit" in page["how"]!!.jsonPrimitive.content, page["how"].toString())
        // A search that ended done says nothing is left.
        val done = collected(FoundEvent("f1", FindState.DONE, items = listOf(hit(1))))
        assertNull(done["omitted"])
        assertNull(done["how"])
    }

    /** D-301: the note names the scope the search read: an explicit archived scope is the archive (or the part), never "the app's current run". */
    @Test
    fun `the nothing-matched note of a search over an explicit archive scope names the archive, not the current run`() {
        fun note(scope: HistoryScope, vararg p: Pair<String, String>): String {
            val c = FindCollector()
            c.take(FoundEvent("s1", FindState.DONE, scope = scope))
            return c.nothingMatched(kotlinx.serialization.json.buildJsonObject { put("q", "zzz"); p.forEach { (k, v) -> put(k, v) } })!!
        }
        val all = note(HistoryScope(archive = false, entries = 0, explicit = "all"), "archiveScope" to "all")
        assertTrue("in the whole archive" in all && "current run" !in all, all)
        val part = note(HistoryScope(archive = false, entries = 0, explicit = "version:1.2"), "archiveScope" to "version:1.2")
        assertTrue("archive part version:1.2" in part && "current run" !in part, part)
        assertTrue("in the whole archive" in note(HistoryScope(archive = true, entries = 0)), "the switch on")
        assertTrue("the app's current run" in note(HistoryScope(archive = false, entries = 0)), "the default scope")
    }
}
