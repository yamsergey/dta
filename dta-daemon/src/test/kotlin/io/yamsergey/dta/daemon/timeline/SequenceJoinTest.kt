package io.yamsergey.dta.daemon.timeline

import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.ChangedField
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.timeline.Kinds
import io.yamsergey.dta.protocol.timeline.NetworkPayload
import io.yamsergey.dta.protocol.timeline.NetworkPhase
import io.yamsergey.dta.protocol.timeline.Sources
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 079 B1: a sequence's network steps get their pieces (method, path, query, url, status, time, script) from
 * their Network entries, read once per sequence; agents read the query values masked as Network masks them.
 * Inputs: three searches to one path (different queries), a scripted one, a failed one, a plain path with no query, an entry gone.
 */
class SequenceJoinTest {
    private var seq = 0L
    private fun ev(ms: Long, kind: String, payload: NetworkPayload) = TimelineEvent("7:${seq++}", seq, ms, ms, Sources.NETWORK, kind, network = payload)
    private fun request(ms: Long, id: String, path: String) = ev(ms, Kinds.NETWORK_REQUEST, NetworkPayload(id, NetworkPhase.REQUEST, "GET", "api.example.test", path))
    private fun response(ms: Long, id: String, path: String, status: Int, took: Long) = ev(ms, Kinds.NETWORK_RESPONSE, NetworkPayload(id, NetworkPhase.RESPONSE, "GET", "api.example.test", path, status = status, durationMs = took))
    private fun failure(ms: Long, id: String, path: String) = ev(ms, Kinds.NETWORK_FAILED, NetworkPayload(id, NetworkPhase.FAILED, "GET", "api.example.test", path, error = "timeout"))

    private fun entry(id: String, at: Long, url: String, status: Int? = 200, took: Long? = 20, script: InterventionRecord? = null, bytes: Long? = null) =
        HttpEntry(id, "r1-1", at, "okhttp3", method = "GET", url = url, state = if (status == null) HttpState.FAILED else HttpState.COMPLETE, status = status, durationMs = took, interventions = listOfNotNull(script),
            responseBody = bytes?.let { BodyInfo(BodyPart.RESPONSE, it, completeness = Completeness.COMPLETE) })

    private val entries: Map<String, NetworkEntry> = listOf(
        entry("a", 1_000, "https://api.example.test/weather/places?q=o", took = 1507, bytes = 730, script = InterventionRecord("3f2a9c01d4be", changed = listOf(ChangedField.URL), delayMs = 1500, description = "delayed the response 1500 ms")),
        entry("b", 2_000, "https://api.example.test/weather/places?q=os", took = 9, bytes = 232),
        entry("c", 3_000, "https://api.example.test/weather/places?q=osl", took = 22),
        entry("d", 4_000, "https://api.example.test/weather/forecast/oslo"),
        entry("f", 5_000, "https://api.example.test/auth?access_token=SECRET&page=2", status = null, took = null),
        entry("g", 6_000, "https://api.example.test/changed", script = InterventionRecord("3f2a9c01d4be", changed = listOf(ChangedField.URL, ChangedField.HEADERS), delayMs = 20)),
    ).associateBy { it.id }

    private val events = listOf(
        request(1_000, "a", "/weather/places"), response(2_507, "a", "/weather/places", 200, 1507),
        request(2_000, "b", "/weather/places"), response(2_009, "b", "/weather/places", 200, 9),
        request(3_000, "c", "/weather/places"), response(3_022, "c", "/weather/places", 200, 22),
        request(4_000, "d", "/weather/forecast/oslo"), response(4_020, "d", "/weather/forecast/oslo", 200, 20),
        request(5_000, "f", "/auth"), failure(5_100, "f", "/auth"),
        request(6_000, "g", "/changed"), response(6_020, "g", "/changed", 200, 20),
        request(7_000, "gone", "/gone"), response(7_010, "gone", "/gone", 200, 10),
    )

    private fun page() = SequenceBuilder().build(events, emptyList())

    private class Reads {
        val calls = ArrayList<Set<String>>()
    }

    private fun join(redact: Boolean = false, reads: Reads = Reads()) = runBlocking {
        SequenceJoin.join(page(), redact) { ids -> reads.calls += ids; ids.mapNotNull { entries[it] }.associateBy { it.id } }
    }

    @Test
    fun `a request step gets method, path, query and url from its entry`() {
        val steps = join().page.steps.filter { !it.back && it.entryId != null }
        val places = steps.filter { it.entryId in setOf("a", "b", "c") }
        assertEquals(listOf("q=o", "q=os", "q=osl"), places.map { it.query })
        assertEquals(listOf("/weather/places"), places.map { it.path }.distinct())
        assertEquals(listOf("GET"), places.map { it.method }.distinct())
        assertEquals("https://api.example.test/weather/places?q=o", places.first().url)
        assertNull(steps.single { it.entryId == "d" }.query, "no query in the URL: none")
        assertEquals("/weather/forecast/oslo", steps.single { it.entryId == "d" }.path)
        assertNull(places.first().status)
    }

    @Test
    fun `a response step gets status, time, its request's query and time, and the size`() {
        val responses = join().page.steps.filter { it.back && it.entryId in setOf("a", "b", "c") }.sortedBy { it.atMs }
        assertEquals(listOf("q=o", "q=os", "q=osl"), responses.map { it.query })
        assertEquals(listOf(200, 200, 200), responses.map { it.status })
        assertEquals(listOf(1507L, 9L, 22L), responses.map { it.durationMs })
        assertEquals(listOf(1_000L, 2_000L, 3_000L), responses.map { it.atMs }, "the time of the request")
        assertEquals(listOf(730L, 232L, null), responses.map { it.sizeBytes })
        assertEquals("https://api.example.test/weather/places?q=o", responses.first().url)
    }

    @Test
    fun `a scripted entry says what its script did on both steps, an untouched one says nothing`() {
        val steps = join().page.steps
        val sentence = "delayed the response 1500 ms (script 3f2a…)"
        assertEquals(listOf(sentence, sentence), steps.filter { it.entryId == "a" }.map { it.script })
        assertEquals(listOf("changed url, headers · delayed 20 ms (script 3f2a…)"), steps.filter { it.entryId == "g" && !it.back }.map { it.script })
        assertTrue(steps.filter { it.entryId in setOf("b", "c", "d") }.all { it.script == null })
    }

    @Test
    fun `a failed exchange keeps its request's pieces`() {
        val failed = join().page.steps.single { it.entryId == "f" && it.back }
        assertEquals("access_token=SECRET&page=2", failed.query)
        assertEquals(5_000L, failed.atMs)
        assertNull(failed.status)
    }

    @Test
    fun `an entry no longer kept leaves its steps as today`() {
        val before = page().steps.filter { it.entryId == "gone" }
        val after = join().page.steps.filter { it.entryId == "gone" }
        assertEquals(before, after)
        assertEquals(listOf("GET /gone", "200 · 10 ms"), after.map { it.label })
    }

    @Test
    fun `labels stay the plain fallback and steps without an entry are untouched`() {
        val before = page().steps
        val after = join().page.steps
        assertEquals(before.map { it.label }, after.map { it.label })
        assertEquals(before.map { it.wallMs }, after.map { it.wallMs })
    }

    @Test
    fun `the entries are read once for the sequence, for the ids of its network steps`() {
        val reads = Reads()
        join(reads = reads)
        assertEquals(1, reads.calls.size)
        assertEquals(setOf("a", "b", "c", "d", "f", "g", "gone"), reads.calls.single())
        val none = Reads()
        runBlocking { SequenceJoin.join(SequenceBuilder().build(emptyList(), emptyList()), false) { ids -> none.calls += ids; emptyMap() } }
        assertEquals(0, none.calls.size, "no network step: no read")
    }

    @Test
    fun `for agents the query values are masked as Network masks them, and the page says so`() {
        val joined = join(redact = true)
        val failed = joined.page.steps.single { it.entryId == "f" && it.back }
        assertTrue("SECRET" !in failed.query!!, failed.query)
        assertTrue("page=2" in failed.query!!, "other values stay: ${failed.query}")
        assertTrue(joined.page.steps.none { s -> listOfNotNull(s.url, s.query, s.script).any { "SECRET" in it } })
        assertTrue(joined.masked.any { "access_token" in it.place }, joined.masked.toString())
        val plain = join(redact = false).page.steps.single { it.entryId == "f" && it.back }
        assertTrue("SECRET" in plain.query!!, "the plugin reads it as it is")
    }

    @Test
    fun `a read that fails leaves the sequence as it was`() {
        val joined = runBlocking { SequenceJoin.join(page(), false) { error("history not copied") } }
        assertEquals(page().steps, joined.page.steps)
        assertEquals("requests show without their queries, status and script: their Network entries could not be read (history not copied)", joined.page.queriesNote)
    }

    @Test
    fun `steps whose entry is no longer kept are counted in the note, none missing means no note`() {
        val joined = join().page
        assertEquals("requests show without their queries, status and script: their Network entries could not be read (no longer kept)", joined.queriesNote)
        val all = runBlocking { SequenceJoin.join(page(), false) { ids -> ids.mapNotNull { entries[it] ?: entry(it, 7_000, "https://api.example.test/gone") }.associateBy { it.id } } }
        assertNull(all.page.queriesNote)
    }
}
