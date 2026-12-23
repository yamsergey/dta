package io.yamsergey.dta.present.timeline

import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.timeline.SequencePage
import io.yamsergey.dta.protocol.timeline.SequenceStep
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Feature 079 (B2): labels of the Sequence's network rows. Inputs: every fixture's recorded timeline sequence, its steps
 * joined with the fixture's Network entries by id the way the daemon joins them, plus hand-built cases.
 */
class SequenceLabelsTest {
    private val fixtures = listOf("weather-hilt", "weather-metro", "broker-koin", "channel-fixture", "plain-app")
    private val utc = ZoneOffset.UTC

    private fun resource(fx: String, name: String) = Json.parseToJsonElement(File(javaClass.getResource("/canned/079/$fx/$name")!!.toURI()).readText()).jsonObject["result"]!!.jsonObject

    private object Json { fun parseToJsonElement(s: String) = kotlinx.serialization.json.Json.parseToJsonElement(s) }

    private fun str(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.contentOrNull
    private fun num(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.longOrNull

    /** The fixture's sequence with each HTTP step joined to its entry. */
    private fun joined(fx: String): List<SequenceStep> {
        val page = DtaJson.decodeFromJsonElement(SequencePage.serializer(), resource(fx, "timeline-sequence.json"))
        val entries = (resource(fx, "network-list.json")["entries"] as JsonArray).map { it.jsonObject }.filter { str(it, "type") == "http" }.associateBy { str(it, "id")!! }
        return page.steps.map { s ->
            val e = s.takeIf { it.eventId != null }?.entryId?.let(entries::get) ?: return@map s
            val rest = str(e, "url")!!.substringAfter("://").let { "/" + it.substringAfter('/', "") }
            s.copy(
                method = str(e, "method"), path = rest.substringBefore('?'), query = rest.substringAfter('?', "").takeIf { it.isNotEmpty() }, url = str(e, "url"),
                status = if (s.back) num(e, "status")?.toInt() else null, durationMs = if (s.back) num(e, "durationMs") else null,
                atMs = if (s.back) num(e, "timeMs") else null,
                script = (e["intervention"] as? JsonObject)?.let { "delayed the response (script ${str(it, "scriptId")?.take(4)}…)" },
            )
        }
    }

    private val all = fixtures.associateWith(::joined)
    private val chars = { s: String -> s.length * 7 }

    private fun step(label: String, back: Boolean = false, path: String? = null, query: String? = null, method: String? = "GET", at: Long? = null, status: Int? = null, ms: Long? = null, script: String? = null, id: String = "e", linked: Boolean = false) =
        SequenceStep(1_000, if (back) "host" else "app", if (back) "app" else "host", label, back = back, eventId = "v$id$label", entryId = id, method = method, path = path, query = query,
            url = path?.let { "https://api.example.test$it" + (query?.let { q -> "?$q" } ?: "") }, status = status, durationMs = ms, script = script, atMs = at, linked = linked)

    @Test
    fun `the fixtures give network rows to label`() {
        val rows = all.values.flatten().filter { it.url != null }
        assertTrue(rows.size >= 10, "joined rows: ${rows.size}")
        assertTrue(rows.any { it.query != null && it.back }, "responses with a query")
        assertTrue(rows.any { it.script != null }, "a scripted one")
    }

    @Test
    fun `a request reads method, path and query, a step with no entry reads as today`() {
        for ((fx, steps) in all) {
            val labels = SequenceLabels(steps, utc)
            for (s in steps) {
                val text = labels.label(s).text
                if (s.url == null) { assertEquals(SequenceText.label(s), text, "$fx ${s.label}"); continue }
                if (!s.back) assertEquals((if (s.linked) "⤷ " else "") + "${s.method} ${s.path}" + (s.query?.let { "?$it" } ?: ""), text, fx)
            }
        }
    }

    @Test
    fun `same path with different queries - each response names its request's query`() {
        for ((fx, steps) in all) {
            val labels = SequenceLabels(steps, utc)
            val responses = steps.filter { it.back && it.url != null }
            for (group in responses.groupBy { it.method to it.path }.values.filter { g -> g.mapNotNull { it.query }.distinct().size > 1 }) {
                for (s in group.filter { it.query != null }) {
                    val l = labels.label(s)
                    assertTrue(l.text.contains(s.query!!), "$fx ${l.text} should hold its query ${s.query}")
                    assertTrue(l.text.contains(s.label), "$fx ${l.text} keeps the row's own words")
                    assertEquals(s.query, l.query, "the query is the coloured part")
                }
            }
        }
    }

    @Test
    fun `same path and the same query - the request's time tells them apart, also with no query on either`() {
        val a = step("200 · 20 ms", back = true, path = "/weather/places", query = "q=o", at = 1_700_000_001_234, status = 200, ms = 20, id = "a")
        val b = step("200 · 9 ms", back = true, path = "/weather/places", query = "q=o", at = 1_700_000_005_678, status = 200, ms = 9, id = "b")
        val labels = SequenceLabels(listOf(a, b), utc)
        assertEquals("200 · 20 ms · 22:13:21.234", labels.label(a).text)
        assertEquals("200 · 9 ms · 22:13:25.678", labels.label(b).text)
        val n1 = step("200 · 20 ms", back = true, path = "/weather/places", at = 1_700_000_001_234, status = 200, ms = 20, id = "c")
        val n2 = step("200 · 9 ms", back = true, path = "/weather/places", at = 1_700_000_005_678, status = 200, ms = 9, id = "d")
        assertEquals("200 · 20 ms · 22:13:21.234", SequenceLabels(listOf(n1, n2), utc).label(n1).text, "no query on either: the time tells them apart")
        assertEquals("200 · 9 ms · 22:13:25.678", SequenceLabels(listOf(n1, n2), utc).label(n2).text)
        val req = step("GET /weather/places", path = "/weather/places", id = "c")
        assertEquals("GET /weather/places", SequenceLabels(listOf(req, n1, n2), utc).label(req).text, "a request with no query reads as today")
        val lone = step("200 · 20 ms", back = true, path = "/weather/forecast", query = "q=1", at = 1_700_000_001_234, status = 200, ms = 20, id = "e")
        assertEquals("200 · 20 ms", SequenceLabels(listOf(lone), utc).label(lone).text, "one request to its path: nothing to tell apart")
    }

    @Test
    fun `only a scripted response carries the pencil (as the mock), a linked request keeps its arrow`() {
        val req = step("GET /p", path = "/p", query = "x=1", script = "delayed (script 3f2a…)", linked = true)
        val res = step("200 · 5 ms", back = true, path = "/p", query = "x=1", status = 200, ms = 5, script = "delayed (script 3f2a…)", at = 1)
        val labels = SequenceLabels(listOf(req, res), utc)
        assertEquals("⤷ GET /p?x=1", labels.label(req).text)
        assertEquals("200 · 5 ms ✎", labels.label(res).text)
        val other = step("200 · 7 ms", back = true, path = "/p", query = "x=2", status = 200, ms = 7, at = 2, id = "z")
        assertEquals("200 · 5 ms · x=1 ✎", SequenceLabels(listOf(res, other), utc).label(res).text, "the query, then the pencil")
    }

    @Test
    fun `a long request is cut from the path's left first, down to an ellipsis alone, then the query's middle, never wider than the room`() {
        val s = step("x", path = "/api/v2/weather/forecast/places", query = "q=oslo&units=metric")
        val l = SequenceLabels(listOf(s), utc).label(s)
        assertEquals("GET /api/v2/weather/forecast/places?q=oslo&units=metric", l.text)
        assertEquals(l.text, l.fit(500, chars).text)
        val mid = l.fit(l.text.length * 7 - 7, chars)
        assertTrue(mid.text.contains("…/") && mid.text.endsWith("?q=oslo&units=metric"), mid.text)
        assertEquals("GET …/places?q=oslo&units=metric", l.fit(chars("GET …/places?q=oslo&units=metric"), chars).text)
        assertEquals("GET …?q=oslo&units=metric", l.fit(chars("GET …?q=oslo&units=metric"), chars).text, "the path goes down to an ellipsis alone")
        val cut = l.fit(chars("GET …?q=oslo&units=metric") - 7, chars)
        assertEquals("…", cut.path)
        assertTrue(cut.query.startsWith("?q=o") && cut.query.endsWith("ric") && cut.query.contains("…"), "the query's head and tail stay: ${cut.text}")
        val long = step("x", path = "/echo", query = "q=" + "0123456789".repeat(18))
        val ll = SequenceLabels(listOf(long), utc).label(long)
        for (room in listOf(420 / 3, 900 / 3, 300)) {
            val f = ll.fit(room, chars)
            assertEquals("…", f.path, f.text)
            assertTrue(f.query.startsWith("?q=0") && f.query.endsWith("9") && f.query.contains("…"), f.text)
            assertTrue(chars(f.text) <= room, f.text)
        }
        for (room in 0..500 step 7) assertTrue(chars(l.fit(room, chars).text) <= room || l.fit(room, chars).text.isEmpty(), "room $room: ${l.fit(room, chars).text}")
    }

    @Test
    fun `a response's time is whole or absent, the status goes before it is cut`() {
        val a = step("200 · 6 ms", back = true, path = "/echo", query = "q=same", status = 200, ms = 6, at = 1_700_000_001_234, id = "a")
        val b = step("200 · 11 ms", back = true, path = "/echo", query = "q=same", status = 200, ms = 11, at = 1_700_000_005_678, id = "b")
        val labels = SequenceLabels(listOf(a, b), utc)
        for (room in 0..chars(labels.label(a).text) step 7) {
            val t = labels.label(a).fit(room, chars).text
            assertTrue("22:13:21.234" in t || ":" !in t, "room $room: '$t' holds a cut time")
            assertTrue(chars(t) <= room, "room $room: $t")
        }
        assertEquals("22:13:21.234", labels.label(a).fit(chars("22:13:21.234"), chars).text)
    }

    @Test
    fun `fitting never cuts the query while the path can still give`() {
        for ((fx, steps) in all) {
            val labels = SequenceLabels(steps, utc)
            for (s in steps.filter { it.url != null && !it.back }) {
                val l = labels.label(s)
                for (room in 40..l.text.length * 7 step 9) {
                    val f = l.fit(room, chars)
                    assertTrue(f.text.isEmpty() || chars(f.text) <= room, "$fx room $room: ${f.text}")
                    if (f.query != l.query) assertTrue(f.path == "…" || f.path.isEmpty(), "$fx query cut before the path was down to an ellipsis: ${f.text}")
                }
            }
        }
    }

    @Test
    fun `hover has the full URL, status, time, size and the script's words`() {
        val res = step("200 · 1507 ms", back = true, path = "/weather/places", query = "q=o", at = 1_700_000_001_234, status = 200, ms = 1507, script = "delayed the response 1500 ms (script 3f2a…)")
            .copy(sizeBytes = 730)
        val lines = SequenceLabels(listOf(res), utc).hover(res)
        assertEquals(
            listOf("https://api.example.test/weather/places?q=o", "200 · 1507 ms", "at 22:13:21.234", "730 B", "delayed the response 1500 ms (script 3f2a…)"),
            lines,
        )
        val req = step("GET /p", path = "/p")
        assertEquals(listOf("https://api.example.test/p", "at 00:00:01.000"), SequenceLabels(listOf(req), utc).hover(req), "a request: its own time")
        val plain = SequenceStep(1, "app", label = "tap Pay")
        assertEquals(emptyList(), SequenceLabels(listOf(plain), utc).hover(plain), "not a network step")
        assertNull(SequenceLabels(listOf(plain), utc).label(plain).query.takeIf { it.isNotEmpty() })
    }

    @Test
    fun `a response that is cut keeps what tells it apart - ms goes first, then the middle of the query`() {
        val a = step("200 · 6 ms", back = true, path = "/echo", query = "q=same", status = 200, ms = 6, at = 1_700_000_001_234, id = "a")
        val b = step("200 · 11 ms", back = true, path = "/echo", query = "q=same", status = 200, ms = 11, at = 1_700_000_005_678, id = "b")
        val c = step("200 · 8 ms", back = true, path = "/echo", query = "q=other-and-longer", status = 200, ms = 8, at = 1_700_000_009_000, id = "c")
        val labels = SequenceLabels(listOf(a, b, c), utc)
        val l = labels.label(a)
        assertEquals("200 · 6 ms · q=same · 22:13:21.234", l.text)
        val noMs = l.fit(chars("200 · q=same · 22:13:21.234"), chars)
        assertEquals("200 · q=same · 22:13:21.234", noMs.text, "ms first")
        val tight = labels.label(c).fit(chars("200 · q=oth…er · ") , chars)
        assertTrue(tight.text.startsWith("q=") && tight.text.contains("…") && tight.text.endsWith("r") && chars(tight.text) <= chars("200 · q=oth…er · "), "the status went before the query was cut: ${tight.text}")
        val t = "22:13:21.234"
        for (room in 150..chars(l.text) step 7) {
            val fa = labels.label(a).fit(room, chars).text
            val fb = labels.label(b).fit(room, chars).text
            // the query does not tell a and b apart: the time does, and it goes last
            if (room >= chars(t)) assertTrue(fa != fb && fa.endsWith(t), "room $room: $fa / $fb")
        }
        assertEquals("200 · $t", l.fit(chars("200 · $t"), chars).text, "the query goes before the status")
        assertEquals("200 · q=same · $t", l.fit(chars("200 · q=same · $t"), chars).text)
        assertEquals(t, l.fit(chars("200 · $t") - 1, chars).text)
    }

    private fun echoes(): List<SequenceStep> = listOf(
        step("200 · 52 ms", back = true, path = "/echo", query = "q=os", status = 200, ms = 52, at = 1_700_000_001_234, id = "a"),
        step("200 · 40 ms", back = true, path = "/echo", query = "q=os", status = 200, ms = 40, at = 1_700_000_005_678, id = "b"),
        step("200 · 9 ms", back = true, path = "/echo", query = "q=o", status = 200, ms = 9, at = 1_700_000_009_000, id = "c"),
    )

    @Test
    fun `a response that does not fit drops duration, time, status, and the query goes last cut in the middle`() {
        val labels = SequenceLabels(echoes(), utc)
        val a = labels.label(echoes()[0])
        val t = "22:13:21.234"
        assertEquals("200 · 52 ms · q=os · $t", a.text)
        assertEquals("200 · q=os · $t", a.fit(chars("200 · q=os · $t"), chars).text, "duration first")
        assertEquals("200 · q=os · $t", a.fit(chars("200 · q=os · $t") + 3, chars).text)
        assertEquals("200 · q=os", a.fit(chars("200 · q=os · $t") - 1, chars).text, "then the time")
        assertEquals("q=os", a.fit(chars("200 · q=os") - 1, chars).text, "then the status")
        assertEquals("q=…", a.fit(chars("q=os") - 1, chars).text, "the query is cut last")
        // the other query stays told apart at the 420 px room
        val c = labels.label(echoes()[2])
        assertEquals("200 · q=o", c.fit(chars("200 · q=o"), chars).text)
        assertEquals("q=o", c.fit(chars("200 · q=o") - 1, chars).text)
        assertTrue(chars(a.fit(0, chars).text) <= 0)
    }

    @Test
    fun `the pencil stays after a shortened reply label`() {
        val steps = echoes().map { if (it.entryId == "a") it.copy(script = "delayed") else it }
        val a = SequenceLabels(steps, utc).label(steps[0])
        assertEquals("200 · q=os ✎", a.fit(chars("200 · q=os ✎"), chars).text)
        assertEquals("q=os ✎", a.fit(chars("200 · q=os ✎") - 1, chars).text)
        assertEquals("q=… ✎", a.fit(chars("q=os ✎") - 1, chars).text)
    }

    @Test
    fun `a reply with no query keeps its time as the distinguisher, the status goes before it`() {
        val a = step("200 · 6 ms", back = true, path = "/echo", status = 200, ms = 6, at = 1_700_000_001_234, id = "a")
        val b = step("200 · 11 ms", back = true, path = "/echo", status = 200, ms = 11, at = 1_700_000_005_678, id = "b")
        val l = SequenceLabels(listOf(a, b), utc).label(a)
        val t = "22:13:21.234"
        assertEquals("200 · 6 ms · $t", l.text)
        assertEquals("200 · $t", l.fit(chars("200 · $t"), chars).text, "duration first")
        assertEquals(t, l.fit(chars("200 · $t") - 1, chars).text, "then the status; the time is last")
        for (room in 0..chars(l.text) step 7) {
            val f = l.fit(room, chars).text
            assertTrue(t in f || ":" !in f, "room $room: '$f' holds a cut time")
            assertTrue(chars(f) <= room, "room $room: $f")
        }
    }

    @Test
    fun `the text of a sequence states queriesNote beside the other notes`() {
        val note = "requests show without their queries, status and script: their Network entries could not be read (history not copied)"
        val page = SequencePage(steps = listOf(step("GET /p", path = "/p")), total = 1, lanes = emptyList(), queriesNote = note, socketsNote = "only the newest 5 socket messages are counted")
        val lines = SequenceText.lines(page)
        assertTrue(lines.first().contains(note) && lines.first().contains("only the newest 5 socket messages are counted"), lines.first())
        assertEquals(1, SequenceText.counts(page).split(note).size - 1)
    }
}
