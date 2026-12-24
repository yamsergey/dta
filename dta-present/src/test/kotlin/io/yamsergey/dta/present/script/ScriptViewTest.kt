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
    fun `a script of the list shows its name, origin, switch, hits, handlers and counters`() {
        val view = ScriptView.from(
            json("""{"id":"ab12cd34ef56","name":"auth.js","origin":"user","enabled":true,"installedAtMs":1700000000000,"persisted":true,"handlers":["onRequest","onResponse"],"invocations":12,"changes":3,"errors":1}"""),
        )
        assertEquals("auth.js", view.name)
        assertEquals("user", view.origin)
        assertTrue(view.enabled)
        assertEquals("3 hits", view.hitsText)
        assertEquals("onRequest, onResponse", view.handlers)
        assertEquals("12 calls · 3 changed · 1 error", view.counters)
        assertTrue(view.statements.isEmpty())
        assertNull(view.rule, "a user script has no rule line")
    }

    @Test
    fun `hits read no hits, 1 hit, N hits`() {
        fun hits(n: Int) = ScriptView.from(json("""{"id":"x","name":"n","changes":$n}""")).hitsText
        assertEquals(listOf("no hits", "1 hit", "2 hits"), listOf(hits(0), hits(1), hits(2)))
    }

    @Test
    fun `a script that is off is stated by its switch and stays in the list`() {
        val view = ScriptView.from(json("""{"id":"x","name":"n","enabled":false,"origin":"rule"}"""))
        assertEquals(false, view.enabled)
        assertTrue(view.isRule)
    }

    @Test
    fun `a script that is not persisted or cannot apply is stated`() {
        val view = ScriptView.from(json("""{"id":"x","name":"n","persisted":false,"unavailable":"hooks not attached"}"""))
        assertEquals(listOf(StatementKind.DEGRADED, StatementKind.DEGRADED), view.statements.map { it.kind })
        assertTrue(view.statements.any { "lost when the app restarts" in it.detail })
        assertTrue(view.statements.any { it.detail == "hooks not attached" })
    }

    private val ruleSource = """// dta-rule {"v":1,"target":{"kind":"pathAnyQuery","method":"GET","value":"http://127.0.0.1:8090/weather/places"},"action":{"kind":"delay","ms":1500},"duration":"untilOff"}
function onRequest(req){ if(!match(req)) return; sleep(1500); }"""

    @Test
    fun `a rule shows its target and action read from its header`() {
        val rule = RuleLine.of(ruleSource)!!
        assertEquals("GET /weather/places", rule.target)
        assertEquals("delay 1.5 s", rule.action)
        assertEquals("GET /weather/places → delay 1.5 s · until turned off", rule.text)
        fun action(json: String) = RuleLine.of("""// dta-rule {"v":1,"target":{"kind":"host","value":"https://api.test/x"},"action":$json,"duration":"nextRequest"}""")!!
        assertEquals("host api.test", action("""{"kind":"offline"}""").target)
        assertEquals("offline", action("""{"kind":"offline"}""").action)
        assertEquals("error 503", action("""{"kind":"error","status":503}""").action)
        assertEquals("slow network 50 KB/s", action("""{"kind":"slow","bytesPerSecond":51200}""").action)
        assertEquals("timeout after 10 s", action("""{"kind":"fail","mode":"timeout","ms":10000}""").action)
        assertEquals("next request", action("""{"kind":"offline"}""").duration)
        assertNull(RuleLine.of("function onRequest(r) {}"), "no header, no rule")
        assertNull(RuleLine.of("// dta-rule {broken"), "a broken header is no rule")
    }

    @Test
    fun `a rule row takes its line from the source the list leaves out`() {
        val list = json("""{"scripts":[{"id":"r1","name":"Delay 1.5 s · /weather/places","origin":"rule","enabled":true,"installedAtMs":5,"changes":2}],"order":["r1"]}""")
        assertNull(ScriptListView.from(list).rows.single().rule, "no source read yet")
        val row = ScriptListView.from(list, mapOf("r1" to ruleSource)).rows.single()
        assertEquals("GET /weather/places → delay 1.5 s · until turned off", row.rule!!.text)
        assertEquals(mapOf("r1" to "r1|5"), ScriptListView.ruleKeys(list))
    }

    @Test
    fun `the list keeps the order, counts the scripts that are on and offers Turn all rules off only while a rule is on`() {
        val list = json("""{"scripts":[
            {"id":"u1","name":"auth.js","origin":"user","enabled":true},
            {"id":"r1","name":"Delay","origin":"rule","enabled":true},
            {"id":"r2","name":"Offline","origin":"rule","enabled":false}],"order":["u1","r1","r2"]}""")
        val view = ScriptListView.from(list)
        assertEquals(listOf("u1", "r1", "r2"), view.rows.map { it.id })
        assertEquals("3 scripts · 2 on", view.headline)
        assertTrue(view.canTurnRulesOff)
        assertEquals(listOf("r1"), view.rulesOn, "a user script and a rule that is already off are left alone")
        assertEquals("Turn all rules off", ScriptListView.TURN_OFF)
        val none = ScriptListView.from(json("""{"scripts":[{"id":"u1","name":"a","origin":"user"}],"order":["u1"]}"""))
        assertEquals("1 script · 1 on", none.headline)
        assertTrue(!none.canTurnRulesOff)
        assertEquals("No network scripts", ScriptListView.from(json("""{"scripts":[],"order":[]}""")).headline)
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
        val view = ScriptView.from(json("""{"id":"x","name":"n","persisted":true,"notApplied":["not applied to ktor-client (CIO engine) traffic"]}"""))
        assertEquals(listOf(StatementKind.DEGRADED), view.statements.map { it.kind })
        assertEquals("not applied to ktor-client (CIO engine) traffic", view.statements.single().detail)
    }

    private fun entry(n: Int, extra: String = """"description":"delay the answer to ?q=o by 1.5 s","delayMs":1500""") =
        """{"id":"r1-1:$n","type":"http","method":"GET","url":"http://127.0.0.1:8090/weather/places?q=o$n","timeMs":${1700000000000 + n * 1000},"interventions":[{"scriptId":"ab12cd34ef56","changed":[],$extra}]}"""

    private fun page(count: Int, next: String? = null) =
        json("""{"entries":[${(1..count).joinToString(",") { entry(it) }}],"next":${next?.let { "\"$it\"" } ?: "null"}}""")

    @Test
    fun `the script carries its id, source, line count and the query for its changes`() {
        val view = ScriptView.from(json("""{"id":"ab12cd34ef56","name":"n","source":"var a = 1;\nfunction onRequest(req) {}\n"}"""))
        assertEquals("ab12cd34ef56", view.id)
        assertEquals("script:ab12cd34ef56 run:current", view.changesQuery)
        assertEquals("var a = 1;\nfunction onRequest(req) {}\n", view.source)
        assertEquals(2, view.sourceLines)
        assertEquals("2 lines · read-only", view.sourceCaption)
        val none = ScriptView.from(json("""{"id":"x","name":"n"}"""))
        assertNull(none.source); assertEquals(0, none.sourceLines); assertNull(none.sourceCaption)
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
        assertEquals("1 line · read-only", ScriptView.from(json("""{"id":"x","name":"n","source":"one"}""")).sourceCaption)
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
    fun `an entry two scripts changed reads each script's own part in its row`() {
        val both = """{"id":"r1-1:1","type":"http","method":"GET","url":"http://127.0.0.1:8090/a","timeMs":1700000000000,"interventions":[
            {"scriptId":"aaaaaaaaaaaa","scriptName":"tagger","changed":["headers"],"description":"tagged"},
            {"scriptId":"bbbbbbbbbbbb","scriptName":"Delay 1.5 s","rule":true,"changed":[],"delayMs":1500,"description":"delay 1.5 s (rule)"}]}"""
        val page = json("""{"entries":[$both]}""")
        assertEquals("✎ tagged", ScriptView.changes(page, ZoneOffset.UTC, scriptId = "aaaaaaaaaaaa").rows.single().change)
        assertEquals("✎ delay 1.5 s (rule)", ScriptView.changes(page, ZoneOffset.UTC, scriptId = "bbbbbbbbbbbb").rows.single().change)
        assertEquals("script:bbbbbbbbbbbb run:current", ScriptView.from(json("""{"id":"bbbbbbbbbbbb","name":"n"}""")).changesQuery, "the query is per script")
    }

    @Test
    fun `nothing changed yet is one line`() {
        val c = ScriptView.changes(json("""{"entries":[]}"""), ZoneOffset.UTC)
        assertTrue(c.rows.isEmpty())
        assertEquals("none", c.emptyText)
    }

    /** S3: a WebSocket handshake is one handler call and two entries (the HTTP exchange and the connection), both carry the change. */
    private fun ws(n: Int) =
        """{"id":"r1-1:$n","type":"ws-connection","url":"ws://127.0.0.1:8090/weather/alerts/stream?since=0","timeMs":${1700000000000 + n * 1000},"interventions":[{"scriptId":"ab12cd34ef56","changed":[],"delayMs":50,"description":"delay the handshake"}]}"""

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
