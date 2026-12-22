package io.yamsergey.dta.present.script

import io.yamsergey.dta.present.StatementKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T053: the Script view from canned `network.script.status` / `logs` results. */
class ScriptViewTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `an active script shows its id, handlers and counters`() {
        val view = ScriptView.from(
            json("""{"active":true,"id":"ab12cd34ef56","installedAtMs":1700000000000,"persisted":true,"handlers":["onRequest","onResponse"],"invocations":12,"changes":3,"errors":1}"""),
            ZoneOffset.UTC,
        )
        assertEquals("Script ab12cd34ef56 active since 22:13:20", view.headline)
        assertEquals("onRequest, onResponse", view.handlers)
        assertEquals("12 calls · 3 changed · 1 error", view.counters)
        assertTrue(view.statements.isEmpty())
        assertTrue(view.canClear)
    }

    @Test
    fun `no script says how to add one`() {
        val view = ScriptView.from(json("""{"active":false}"""), ZoneOffset.UTC)
        assertEquals("No network script active", view.headline)
        assertNull(view.handlers)
        assertNull(view.counters)
        assertTrue(!view.canClear)
    }

    @Test
    fun `a script that is not persisted or cannot apply is stated`() {
        val view = ScriptView.from(json("""{"active":true,"id":"x","persisted":false,"unavailable":"hooks not attached"}"""), ZoneOffset.UTC)
        assertEquals(listOf(StatementKind.DEGRADED, StatementKind.DEGRADED), view.statements.map { it.kind })
        assertTrue(view.statements.any { "lost when the app restarts" in it.detail })
        assertTrue(view.statements.any { it.detail == "hooks not attached" })
    }

    @Test
    fun `a compile error gives its line`() {
        val error = ScriptView.installError("script does not compile: missing ; before statement at line 7, column 12")
        assertEquals(7, error.line)
        assertEquals("missing ; before statement at line 7, column 12", error.message)
        assertNull(ScriptView.installError("network intervention unavailable: hooks").line)
    }

    @Test
    fun `log lines show time, handler, entry and message, errors marked, lost lines stated`() {
        val log = ScriptView.log(
            json("""{"lines":[{"seq":1,"timeMs":1700000000000,"level":"log","handler":"onRequest","entryId":"r1-1:4","message":"hello"},{"seq":2,"timeMs":1700000001000,"level":"error","message":"boom"}],"next":3,"skipped":5}"""),
            ZoneOffset.UTC,
        )
        assertEquals(listOf("22:13:20.000  onRequest  r1-1:4  hello", "22:13:21.000  -  boom"), log.lines.map { it.text })
        assertEquals(listOf(false, true), log.lines.map { it.error })
        assertEquals(3, log.next)
        assertEquals(StatementKind.EVICTED, log.lost!!.kind)
        assertEquals("5 lines lost to the log buffer", log.lost!!.detail)
    }

    @Test
    fun `libraries the script cannot reach are stated as degraded`() {
        val view = ScriptView.from(json("""{"active":true,"id":"x","persisted":true,"notApplied":["not applied to ktor-client (CIO engine) traffic"]}"""), ZoneOffset.UTC)
        assertEquals(listOf(StatementKind.DEGRADED), view.statements.map { it.kind })
        assertEquals("not applied to ktor-client (CIO engine) traffic", view.statements.single().detail)
    }

    private fun entry(n: Int, extra: String = """"description":"delay the answer to ?q=o by 1.5 s","delayMs":1500""") =
        """{"id":"r1-1:$n","type":"http","method":"GET","url":"http://127.0.0.1:8090/weather/places?q=o$n","timeMs":${1700000000000 + n * 1000},"intervention":{"scriptId":"ab12cd34ef56","changed":[],$extra}}"""

    private fun page(count: Int, next: String? = null) =
        json("""{"entries":[${(1..count).joinToString(",") { entry(it) }}],"next":${next?.let { "\"$it\"" } ?: "null"}}""")

    @Test
    fun `the active script carries its id, source, line count and the query for its changes`() {
        val view = ScriptView.from(json("""{"active":true,"id":"ab12cd34ef56","source":"var a = 1;\nfunction onRequest(req) {}\n"}"""), ZoneOffset.UTC)
        assertEquals("ab12cd34ef56", view.id)
        assertEquals("script:ab12cd34ef56 run:current", view.changesQuery)
        assertEquals("var a = 1;\nfunction onRequest(req) {}\n", view.source)
        assertEquals(2, view.sourceLines)
        assertEquals("2 lines · read-only", view.sourceCaption)
        val none = ScriptView.from(json("""{"active":false}"""), ZoneOffset.UTC)
        assertNull(none.id); assertNull(none.changesQuery); assertNull(none.source); assertEquals(0, none.sourceLines)
    }

    @Test
    fun `source is cut at 20 lines with Show all N lines, shorter is shown whole`() {
        val long = (1..25).joinToString("\n") { "// line $it" }
        val head = ScriptView.sourceHead(long)
        assertEquals((1..20).joinToString("\n") { "// line $it" }, head.text)
        assertEquals("Show all 25 lines", head.showAll)
        assertEquals("a\nb\nc", ScriptView.sourceHead("a\nb\nc\n").text, "the last newline is no fourth line")
        val short = ScriptView.sourceHead("a\nb")
        assertEquals("a\nb", short.text)
        assertNull(short.showAll)
        assertEquals("1 line · read-only", ScriptView.from(json("""{"active":true,"id":"x","source":"one"}"""), ZoneOffset.UTC).sourceCaption)
    }

    @Test
    fun `changes list time, request with its query and what the script did`() {
        val c = ScriptView.changes(page(2), ZoneOffset.UTC)
        assertEquals(2, c.rows.size)
        assertEquals("22:13:21.000", c.rows[0].time)
        assertEquals("GET /weather/places?q=o1", c.rows[0].request)
        assertEquals("✎ delay the answer to ?q=o by 1.5 s", c.rows[0].change)
        assertEquals("r1-1:1", c.rows[0].entryId)
        assertNull(c.moreText)
        assertNull(c.emptyText)
    }

    @Test
    fun `a change without a description says what was recorded`() {
        val c = ScriptView.changes(json("""{"entries":[${entry(1, """"changed":["url"],"delayMs":null""").replace("\"changed\":[],", "")}]}"""), ZoneOffset.UTC)
        assertEquals("✎ changed url", c.rows.single().change)
    }

    @Test
    fun `more than 20 changes show 20 rows and count the rest, a next cursor makes the count a lower bound`() {
        val c = ScriptView.changes(page(25), ZoneOffset.UTC)
        assertEquals(20, c.rows.size)
        assertEquals("5 more — Show in Network →", c.moreText)
        val open = ScriptView.changes(page(25, next = "c1"), ZoneOffset.UTC)
        assertEquals("5+ more — Show in Network →", open.moreText)
        assertEquals(null, ScriptView.changes(page(20), ZoneOffset.UTC).moreText)
    }

    @Test
    fun `nothing changed yet is one line`() {
        val c = ScriptView.changes(json("""{"entries":[]}"""), ZoneOffset.UTC)
        assertTrue(c.rows.isEmpty())
        assertEquals("none", c.emptyText)
    }

    /** S3: a WebSocket handshake is one handler call and two entries (the HTTP exchange and the connection), both carry the change. */
    private fun ws(n: Int) =
        """{"id":"r1-1:$n","type":"ws-connection","url":"ws://127.0.0.1:8090/weather/alerts/stream?since=0","timeMs":${1700000000000 + n * 1000},"intervention":{"scriptId":"ab12cd34ef56","changed":[],"delayMs":50,"description":"delay the handshake"}}"""

    @Test
    fun `a connection row reads with the type word Network shows for it, not with no word`() {
        val c = ScriptView.changes(json("""{"entries":[${entry(1)},${ws(2)}]}"""), ZoneOffset.UTC)
        assertEquals("GET /weather/places?q=o1", c.rows[0].request)
        assertEquals("WS /weather/alerts/stream?since=0", c.rows[1].request)
    }

    @Test
    fun `the list says how many entries it holds, the counter says what it counts`() {
        assertEquals("4 entries", ScriptView.changes(page(4), ZoneOffset.UTC).countText)
        assertEquals("1 entry", ScriptView.changes(page(1), ZoneOffset.UTC).countText)
        assertEquals("25 entries", ScriptView.changes(page(25), ZoneOffset.UTC).countText)
        assertEquals("25+ entries", ScriptView.changes(page(25, next = "c1"), ZoneOffset.UTC).countText)
        assertNull(ScriptView.changes(json("""{"entries":[]}"""), ZoneOffset.UTC).countText)
        assertEquals(
            "Handler calls this run. One call can change more than one entry: a WebSocket handshake is an HTTP exchange and a connection.",
            ScriptView.COUNTERS_TIP,
        )
    }
}
