package io.yamsergey.dta.present

import io.yamsergey.dta.present.StatementKind
import io.yamsergey.dta.present.StatementKind.AUTO
import io.yamsergey.dta.present.StatementKind.BINARY
import io.yamsergey.dta.present.StatementKind.DECODED
import io.yamsergey.dta.present.StatementKind.DEGRADED
import io.yamsergey.dta.present.StatementKind.EVICTED
import io.yamsergey.dta.present.StatementKind.FAILED
import io.yamsergey.dta.present.StatementKind.FALLBACK
import io.yamsergey.dta.present.StatementKind.INCOMPLETE
import io.yamsergey.dta.present.StatementKind.NOT_CAPTURED
import io.yamsergey.dta.present.StatementKind.PENDING
import io.yamsergey.dta.present.StatementKind.PROCESS_ENDED
import io.yamsergey.dta.present.StatementKind.REDACTED
import io.yamsergey.dta.present.StatementKind.REDUCED_DETAIL
import io.yamsergey.dta.present.StatementKind.SCRIPTED
import io.yamsergey.dta.protocol.ops.AppRule
import io.yamsergey.dta.protocol.ops.DeviceRule
import io.yamsergey.dta.protocol.ops.SelectionStatement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class StatementsTest {

    private fun canned(name: String): JsonObject =
        Json.parseToJsonElement(javaClass.getResource("/canned/$name.json")!!.readText()).jsonObject

    private val list = canned("network-list")
    private fun entry(index: Int) = list["entries"]!!.jsonArray[index].jsonObject
    private fun List<Statement>.kinds() = map { it.kind }

    @Test
    fun `kinds follow the statements table with its glyphs, ASCII forms and tokens`() {
        assertEquals(
            listOf("fallback", "degraded", "reduced detail", "incomplete", "evicted", "auto", "inferred", "scripted", "injected", "redacted", "decoded", "binary", "failed", "pending", "process ended", "paused", "not captured", "source"),
            StatementKind.entries.map { it.word },
        )
        assertEquals("▲" to "!", FALLBACK.glyph to FALLBACK.ascii)
        assertEquals("◐" to "~", INCOMPLETE.glyph to INCOMPLETE.ascii)
        assertEquals("◌" to "?", AUTO.glyph to AUTO.ascii)
        assertEquals("✎" to "*", SCRIPTED.glyph to SCRIPTED.ascii)
        assertEquals("◼" to "[]", PROCESS_ENDED.glyph to PROCESS_ENDED.ascii)
        assertEquals("❚❚" to "||", StatementKind.PAUSED.glyph to StatementKind.PAUSED.ascii)
        assertEquals("caveat", StatementKind.PAUSED.token)
        assertEquals("caveat", REDUCED_DETAIL.token)
        assertEquals("inferred", AUTO.token)
        assertEquals("intervened", SCRIPTED.token)
        assertEquals("status-server", FAILED.token)
        assertEquals("ink-muted", NOT_CAPTURED.token)
    }

    @Test
    fun `entries state what happened to them, in table order`() {
        assertEquals(emptyList(), Statements.forEntry(entry(0)))
        val scripted = Statements.forEntry(entry(1))
        assertEquals(listOf(INCOMPLETE, SCRIPTED, BINARY), scripted.kinds())
        assertEquals("truncated", scripted[0].word)
        assertEquals("truncated: body bound 64 KB", scripted[0].detail)
        assertEquals("script abc123 changed status, delay, delayed 2000 ms", scripted[1].detail)
        assertEquals(listOf(PENDING), Statements.forEntry(entry(2)).kinds())
        assertEquals(listOf(PROCESS_ENDED), Statements.forEntry(entry(3)).kinds())
        val failed = Statements.forEntry(entry(4)).single()
        assertEquals(FAILED, failed.kind)
        assertEquals("UnknownHostException: down.example.com", failed.detail)
        assertEquals(emptyList(), Statements.forEntry(entry(5)))
    }

    @Test
    fun `web traffic says where it came from, the app's own says nothing (061)`() {
        fun e(library: String?) = Json.parseToJsonElement(
            """{"id":"r1","type":"http","state":"complete"${library?.let { ",\"library\":\"$it\"" } ?: ""}}""",
        ).jsonObject
        val web = Statements.forEntry(e("webview")).single()
        assertEquals(StatementKind.SOURCE, web.kind)
        assertEquals("webview", web.word)
        assertEquals("◍" to "w", StatementKind.SOURCE.glyph to StatementKind.SOURCE.ascii)
        assertEquals("custom tab", Statements.forEntry(e("custom-tab")).single().word)
        assertEquals(emptyList(), Statements.forEntry(e("okhttp")))
        assertEquals(emptyList(), Statements.forEntry(e(null)))
        // A mark among others comes last: what happened to the entry first.
        val failed = Json.parseToJsonElement("""{"id":"r2","type":"http","state":"failed","failure":"x","library":"webview"}""").jsonObject
        assertEquals(listOf(FAILED, StatementKind.SOURCE), Statements.forEntry(failed).kinds())
    }

    @Test
    fun `a body the app did not read states nothing`() {
        val body = """{"part":"response","storedBytes":41,"declaredBytes":41,"completeness":"not-read","completenessReason":"the app closed the body without reading it; 41 of 41 bytes were captured by the close"}"""
        val entry = kotlinx.serialization.json.Json.parseToJsonElement("""{"id":"r1","type":"http","responseBody":$body}""").jsonObject
        assertEquals(emptyList(), Statements.forEntry(entry))
        assertEquals(emptyList(), Statements.forBody(kotlinx.serialization.json.Json.parseToJsonElement("""{"body":$body}""").jsonObject).kinds())
    }

    @Test
    fun `the plugin's Network tab drops degraded marks, keeping every other statement`() {
        val all = Statements.forNetworkList(list)
        val shown = Statements.forNetworkTab(all)
        assertTrue(all.any { it.kind == DEGRADED })
        assertEquals(all.filter { it.kind != DEGRADED }, shown)
    }

    @Test
    fun `a list states eviction, unsearched runs and degradation codes verbatim`() {
        val statements = Statements.forNetworkList(list)
        assertEquals(listOf(DEGRADED, DEGRADED, EVICTED), statements.kinds())
        assertEquals("network-hooks-unavailable", statements[0].code)
        assertEquals("network: network-hooks-unavailable", statements[0].detail)
        assertEquals("not searched: previous runs", statements[1].detail)
        assertEquals("34 older entries evicted", statements[2].detail)
    }

    @Test
    fun `a list says the app is still reading its earlier history`() {
        val page = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"entries":[],"coverage":{"searched":0,"stored":0,"persisted":true,"deviceReading":true}}""",
        ).jsonObject
        val s = Statements.forNetworkList(page)
        assertEquals(listOf(PENDING), s.kinds())
        assertEquals("the app is still reading its earlier history", s[0].detail)
    }

    @Test
    fun `a list states what the host has not caught up with, and the archive beside it`() {
        val page = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"entries":[],"coverage":{"searched":0,"stored":0,"persisted":true,
               "hostLagRecords":120,"bodiesPending":3,"bodiesNotArchived":2,"archivedEpochs":4,"archivingStopped":"archiving stopped: disk full"}}""",
        ).jsonObject
        val s = Statements.forNetworkList(page)
        assertEquals(listOf(DEGRADED, DEGRADED, PENDING, PENDING, NOT_CAPTURED), s.kinds())
        assertEquals("archiving stopped: disk full", s[0].detail)
        assertEquals("2 bodies not archived", s[1].detail)
        assertEquals("120 records not read from the device yet", s[2].detail)
        assertEquals("3 bodies not copied to this computer yet", s[3].detail)
        assertEquals("4 archived epochs not shown (archive list; --archive)", s[4].detail)
    }

    @Test
    fun `an archived entry says so, with why its history was archived`() {
        val mark = Statements.forArchived(kotlinx.serialization.json.Json.parseToJsonElement("""{"epoch":"e1","reason":"new-build","closedMs":5,"version":"1.4.0"}""").jsonObject)
        assertEquals("archived", mark.word)
        assertEquals("archived: new build, version 1.4.0", mark.detail)
    }

    /** 072 FR-004: an answer to an agent says redacted (and how to use the fingerprints) or that the setting is off; a list of masked places with none says nothing to mask. */
    @Test
    fun `an agent's answer states redaction on, with how many values, or off`() {
        fun detail(json: String) = Statements.forBody(kotlinx.serialization.json.Json.parseToJsonElement("""{"body":{"part":"response","storedBytes":1,"completeness":"complete"},"redaction":$json}""").jsonObject).single { it.kind == REDACTED || it.kind == DEGRADED }.detail
        assertEquals("redacted for agents: 0 values masked (fingerprints: search redacted:#…)", detail("""{"applied":true,"forAgents":true,"masked":[],"withheld":[]}"""))
        assertEquals("redacted for agents: 1 values masked (fingerprints: search redacted:#…); withheld: entry e binary body", detail("""{"applied":true,"forAgents":true,"masked":[{"place":"p","fingerprint":"0123456789ab","length":3}],"withheld":["entry e binary body"]}"""))
        assertEquals("not redacted: redaction for agents is off in the plugin's settings", detail("""{"applied":false,"forAgents":true}"""))
    }

    @Test
    fun `bodies state decoding, binary, completeness and redaction`() {
        val decoded = Statements.forBody(canned("body-decoded"))
        assertEquals(listOf(REDACTED, DECODED), decoded.kinds())
        assertEquals("decoded as protobuf fixture.v1.Order (schema fixture)", decoded[1].detail)
        assertEquals("redacted for agents: 2 values masked (fingerprints: search redacted:#…)", decoded[0].detail)

        val warned = Statements.forBody(canned("body-truncated-warnings"))
        assertEquals(listOf(DEGRADED, DEGRADED, DEGRADED, INCOMPLETE, BINARY), warned.kinds())
        assertTrue(warned.any { it.detail == "decoded as fixture.v1.Order with warnings: unknown field 9" }, "$warned")
        assertTrue(warned.any { it.detail == "not redacted: redaction for agents is off in the plugin's settings" }, "$warned")
        assertTrue(warned.any { it.code == "body-store-unavailable" }, "$warned")
    }

    @Test
    fun `a capture states fallback with its reason, reduced detail and degradation codes`() {
        val statements = Statements.forCapture(canned("layout-fallback"))
        assertEquals(listOf(FALLBACK, DEGRADED, REDUCED_DETAIL), statements.kinds())
        assertEquals("fallback: no DTA in com.example.plain", statements[0].detail)
        assertTrue("Build it with DTA" in statements[0].sentence, statements[0].sentence)
        assertEquals("compose-tooling-absent", statements[1].code)
        assertTrue("ui-tooling" in statements[1].sentence && "debug build" in statements[1].sentence, "cause and next step: ${statements[1].sentence}")
        assertEquals("detail full reduced to basic", statements[2].detail)
    }

    // D-193 (057 US4-AS4): the next step is stated once, also when the reason already says it.
    @Test
    fun `the fallback banner says build it with DTA once`() {
        val reason = "com.android.settings is running on emulator-5554 without DTA — build it with DTA"
        val capture = kotlinx.serialization.json.buildJsonObject { put("fallbackReason", kotlinx.serialization.json.JsonPrimitive(reason)) }
        val sentence = Statements.forCapture(capture).single().sentence
        assertEquals(1, Regex("build it with DTA", RegexOption.IGNORE_CASE).findAll(sentence).count(), sentence)
        assertTrue(sentence.startsWith("Layout from the system fallback: $reason"), sentence)
        assertTrue("Compose names and source lines" in sentence, sentence)
        // A reason that does not say it still gets the next step, once.
        val other = Statements.forCapture(kotlinx.serialization.json.buildJsonObject { put("fallbackReason", kotlinx.serialization.json.JsonPrimitive("layout capture exceeded 5000ms")) }).single().sentence
        assertEquals(1, Regex("build it with DTA", RegexOption.IGNORE_CASE).findAll(other).count(), other)
    }

    @Test
    fun `every degradation code says what is missing and what to do`() {
        val codes = io.yamsergey.dta.protocol.layout.DegradationCodes::class.java.declaredFields
            .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { it.isAccessible = true; it.get(null) as String }
        assertTrue(codes.size > 10, "$codes")
        val missing = codes.filter { Degradations.explain(it) == null }
        assertEquals(emptyList(), missing, "codes without an explanation")
    }

    @Test
    fun `a capability whose reason carries a code is explained by it`() {
        val report = kotlinx.serialization.json.Json.parseToJsonElement("""
            {"capabilities":[{"name":"layout","status":"degraded","reason":"compose present, enrichment unavailable: compose-tooling-absent"}]}
        """).jsonObject
        val layout = Statements.forCapability(report).single()
        assertEquals("compose-tooling-absent", layout.code)
        assertTrue("ui-tooling" in layout.sentence, layout.sentence)
    }

    @Test
    fun `libraries not captured are information, other gaps are degradation`() {
        val statements = Statements.forCapability(canned("capability"))
        assertEquals(listOf(DEGRADED, NOT_CAPTURED), statements.kinds())
        assertEquals("java-websocket", statements[0].subject)
        assertEquals("degraded", statements[0].word)
        assertEquals("grpc", statements[1].subject)
        assertEquals("not captured", statements[1].word)
    }

    @Test
    fun `marks keep table order, at most three, then +N`() {
        val many = listOf(PENDING, SCRIPTED, INCOMPLETE, BINARY, FAILED).map { Statement(it, it.word) }
        val marks = Statements.marks(many)
        assertEquals(listOf(INCOMPLETE, SCRIPTED, BINARY), marks.shown.kinds())
        assertEquals(2, marks.more)
        assertEquals("+2", marks.moreLabel)
        assertEquals(0, Statements.marks(many.take(2)).more)
        assertEquals(null, Statements.marks(many.take(2)).moreLabel)
    }

    @Test
    fun `a history cleared by another client is stated with who and how much`() {
        val data = kotlinx.serialization.json.Json.parseToJsonElement("""{"subscription":"s1","device":"emulator-5554","app":"com.example.shop","cleared":{"clearedEntries":3,"clearedAtMs":1},"by":"mcp"}""") as kotlinx.serialization.json.JsonObject
        val st = Statements.forCleared(data)!!
        assertEquals(StatementKind.EVICTED, st.kind)
        assertEquals("cleared", st.word)
        assertEquals("History cleared by mcp: 3 entries removed.", st.detail)
        assertEquals(null, Statements.forCleared(kotlinx.serialization.json.JsonObject(emptyMap())))
    }

    @Test
    fun `a partly captured library is explained as partial`() {
        val report = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"capabilities":[{"name":"network","status":"degraded","reason":"x","libraries":[
               {"name":"okhttp3-ws","status":"degraded","reason":"failures is not captured","notCaptured":["failures"],"captured":["connections"]}]}]}""",
        ) as kotlinx.serialization.json.JsonObject
        val ws = Statements.forCapability(report).single { it.subject == "okhttp3-ws" }
        kotlin.test.assertEquals(io.yamsergey.dta.protocol.layout.DegradationCodes.NETWORK_LIBRARY_PARTIAL, ws.code)
        kotlin.test.assertTrue("only in part" in ws.sentence, ws.sentence)
    }

    /** Feature 020: a pushed message never reads as a server message. */
    @Test
    fun `a pushed message says who pushed it and how it reached the app`() {
        fun message(injected: String) = Json.parseToJsonElement(
            """{"type":"ws-message","id":"r1-1:9","direction":"in","opcode":"text","payload":{"part":"message","storedBytes":2,"completeness":"complete"},"injected":$injected}""",
        ).jsonObject
        val client = Statements.forEntry(message("""{"by":"client","delivery":"reading-thread","waitedMs":12}""")).single()
        assertEquals(StatementKind.INJECTED, client.kind)
        assertEquals("pushed by the client, not sent by the server; delivered on the library's reading thread after 12 ms", client.detail)
        val script = Statements.forEntry(message("""{"by":"script","scriptId":"3fa2","handler":"ws-send","delivery":"dta-thread","waitedMs":1000}""")).single()
        assertEquals("pushed by script 3fa2 (ws-send), not sent by the server; delivered from DTA's thread after 1000 ms (no frame arrived)", script.detail)
        val topLevel = Statements.forEntry(message("""{"by":"script","scriptId":"3fa2","delivery":"reading-thread","waitedMs":0}""")).single()
        assertEquals("pushed by script 3fa2, not sent by the server; delivered on the library's reading thread after 0 ms", topLevel.detail)
        assertEquals("intervened", StatementKind.INJECTED.token)
    }

    // ---- 066: the device history ---------------------------------------------------------

    private fun coverage(json: String) = Statements.forNetworkList(
        kotlinx.serialization.json.Json.parseToJsonElement("""{"entries":[],"coverage":{"searched":0,"stored":0,"persisted":true,$json}}""").jsonObject,
    )

    private val mb = 1024L * 1024

    @Test
    fun `a device history over its warning size says how large, why and what to do`() {
        val s = coverage(""""deviceBytes":${1126 * mb},"keepBytes":${256 * mb},"warnBytes":${512 * mb},"trimHeld":"no-archive"""")
        val large = s.single { it.code == "history-large" }
        assertEquals("device history 1.1 GB, over its 512.0 MB warning size", large.detail)
        assertTrue(large.sentence.contains("no DTA client has archived it yet"), large.sentence)
        assertTrue(large.sentence.contains("dta network clear") && large.sentence.contains("dta network history set"), large.sentence)
        assertTrue(Statements.forNetworkTab(s).none { it.code == "history-large" }, "068: in the plugin it is a notification, not a mark")
        assertTrue(s.none { it.code == "history-trim-held" }, "one statement, not two")
    }

    @Test
    fun `over the budget but under the warning size, the hold is said with its reason`() {
        val s = coverage(""""deviceBytes":${300 * mb},"keepBytes":${256 * mb},"warnBytes":${512 * mb},"trimHeld":"unarchived"""")
        val held = s.single { it.code == "history-trim-held" }
        assertEquals("the device keeps 44.0 MB over its 256.0 MB budget", held.detail)
        assertTrue(held.sentence.contains("what is over the budget is not archived yet"), held.sentence)
        val copying = coverage(""""deviceBytes":${300 * mb},"keepBytes":${256 * mb},"warnBytes":${512 * mb},"trimHeld":"unarchived","archiveHeld":"copy-behind","bodiesPending":2310""")
        assertTrue(copying.single { it.code == "history-trim-held" }.sentence.contains("this computer is still copying 2310 bodies"))
    }

    @Test
    fun `entries kept here only, and those another computer took`() {
        val s = coverage(""""hostOnly":3896,"archivedByOther":12""")
        assertEquals("3896 entries kept on this computer only", s.single { it.code == "history-host-only" }.detail)
        assertTrue(s.single { it.code == "history-other-host" }.sentence.contains("another computer"))
    }

    @Test
    fun `entries an earlier run of this computer took are said to be its own`() {
        val s = coverage(""""archivedByEarlierRun":18131""").single { it.code == "history-earlier-run" }
        assertTrue("earlier DTA run on this computer" in s.sentence && "another computer" !in s.sentence, s.sentence)
    }

    @Test
    fun `nothing is said when the history is within its budget`() {
        val s = coverage(""""deviceBytes":${100 * mb},"keepBytes":${256 * mb},"warnBytes":${512 * mb}""")
        assertTrue(s.none { it.code?.startsWith("history-") == true }, s.toString())
    }

    @Test
    fun `the Network tab shows what changes the answer, not the archiving's waits (068)`() {
        val all = coverage(""""deviceReading":true,"hostLagRecords":2140,"bodiesPending":15061,"deviceBytes":${300 * mb},"keepBytes":${256 * mb},"warnBytes":${512 * mb},"trimHeld":"unarchived","hostOnly":3896,"archivedByOther":12,"archivedEpochs":6,"evicted":3""")
        val waits = setOf("device-reading", "host-lag", "bodies-copying", "history-trim-held", "history-large", "history-host-only")
        assertTrue(waits.filter { it != "history-large" }.all { code -> all.any { it.code == code } }, "CLI and MCP say every wait: ${all.map { it.code }}")
        assertTrue(all.single { it.code == "bodies-copying" }.detail!!.contains("15061"))
        val shown = Statements.forNetworkTab(all)
        assertTrue(shown.none { it.code in waits }, shown.toString())
        assertTrue(shown.any { it.code == "history-other-host" }, "entries taken by another computer are missing from the answer")
        assertTrue(shown.any { it.word == "archived" }, "earlier histories not shown")
        assertTrue(shown.any { it.code == "network-history-evicted" })
    }

    // D-211 (V3): a marker whose reason is "code: what changed" shows the code's sentence, then what changed - never the raw code first.
    @Test
    fun `a marker reason with specifics after its code reads as the code's sentence`() {
        val result = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"degraded":[{"capability":"layout","reason":"screen-changed-during-capture: Splash Screen pkg closed; the app's pixels changed in [0,0][1080,2400]"}]}""",
        ) as kotlinx.serialization.json.JsonObject
        val line = Statements.forCapture(result).single().line
        assertTrue(line.startsWith("The screen changed while the tree was captured"), line)
        assertTrue("Splash Screen pkg closed; the app's pixels changed in [0,0][1080,2400]" in line, line)
        assertTrue(!line.startsWith("Layout: screen-changed"), line)
    }

    @Test
    fun `a script is called by its name, and by its id only when it has none`() {
        fun said(intervention: String, type: String = "http") = Statements.forEntry(kotlinx.serialization.json.Json.parseToJsonElement(
            """{"id":"a","type":"$type","interventions":[$intervention]}""") as kotlinx.serialization.json.JsonObject).single().detail
        val named = """"scriptId":"2b824f69d175","scriptName":"Add header""""
        assertEquals("script Add header changed status, headers", said("""{$named,"changed":["status","headers"]}"""))
        assertEquals("answered by the script Add header", said("""{$named,"mocked":true}"""))
        assertEquals("dropped by the script Add header", said("""{$named,"dropped":true}"""))
        assertEquals("script Add header acted on its messages", said("""{$named}""", "ws-connection"))
        assertEquals("connection cut by the script Add header", said("""{$named,"closedConnection":true}""", "ws-connection"))
        assertEquals("script 2b824f69d175 changed headers", said("""{"scriptId":"2b824f69d175","scriptName":"","changed":["headers"]}"""))
    }

    @Test
    fun `a response the script answered or dropped is not said to have changed nothing`() {
        fun said(intervention: String) = Statements.forEntry(kotlinx.serialization.json.Json.parseToJsonElement(
            """{"id":"a","interventions":[$intervention]}""") as kotlinx.serialization.json.JsonObject).single().detail
        assertEquals("answered by the script r1 — error 503 (rule)", said("""{"scriptId":"r1","mocked":true,"description":"error 503 (rule)"}"""))
        assertEquals("answered by the script r1, delayed 20 ms", said("""{"scriptId":"r1","mocked":true,"delayMs":20}"""))
        assertEquals("dropped by the script r1", said("""{"scriptId":"r1","dropped":true}"""))
        assertEquals("script r1 changed nothing", said("""{"scriptId":"r1"}"""))
    }

    @Test
    fun `an answer that did not read a stopped app's device says so, and how to read it`() {
        val page = Json.parseToJsonElement("""{"entries":[],"coverage":{"searched":0},"scope":{"archive":false,"entries":0,"explicit":"all","deviceNotRead":true}}""").jsonObject
        val s = Statements.forNetworkList(page).firstOrNull { it.code == "device-not-read" }
        assertNotNull(s, "nothing says the device was not read")
        assertTrue("not running" in s.sentence && "Start the app" in s.sentence, s.sentence)
        assertTrue(Statements.forNetworkTab(listOf(s)).isNotEmpty(), "the Network tab shows it too")
    }

    /** D-433: a history with no journal drops older entries for its own reason, which is what is said. */
    @Test
    fun `entries dropped from a memory-only history are not blamed on the size limit`() {
        val page = Json.parseToJsonElement("""{"entries":[],"coverage":{"searched":5000,"stored":5000,"persisted":false,"evicted":7}}""").jsonObject
        val evicted = Statements.forNetworkList(page).single { it.code == "network-history-evicted" }
        assertEquals("7 older entries evicted", evicted.detail)
        assertEquals("7 older entries were dropped: the app keeps this history in memory only, and only the newest entries are kept there.", evicted.sentence)
    }
}
