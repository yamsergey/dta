package io.yamsergey.dta.present.core.rules

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import io.yamsergey.dta.protocol.network.FingerprintKey
import io.yamsergey.dta.protocol.network.Redactor
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.network.ScriptRedaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Rule presets and the script text they make (feature 081, rule-scripts contract). */
class RuleScriptsTest {
    private val url = "http://127.0.0.1:8090/weather/places"
    private val path = RuleTarget(TargetKind.PATH_ANY_QUERY, url, "GET")

    private val presets: List<Rule> = listOf(
        Rule(path, RuleAction.Delay(1500), RuleDuration.UNTIL_OFF),
        Rule(path, RuleAction.Slow(51200), RuleDuration.UNTIL_OFF),
        Rule(path, RuleAction.Error(503), RuleDuration.UNTIL_OFF),
        Rule(path, RuleAction.Error(404, "text/plain", "gone"), RuleDuration.NEXT_REQUEST),
        Rule(path, RuleAction.Fail(FailMode.DROPPED), RuleDuration.UNTIL_OFF),
        Rule(path, RuleAction.Fail(FailMode.TIMEOUT), RuleDuration.NEXT_REQUEST),
        Rule(RuleTarget(TargetKind.HOST, "https://api.test/x"), RuleAction.Offline, RuleDuration.UNTIL_OFF),
        Rule(RuleTarget(TargetKind.EXACT_URL, "wss://live.test/feed?token=abc"), RuleAction.DelayMessages(2000), RuleDuration.UNTIL_OFF),
        Rule(RuleTarget(TargetKind.PATH_ANY_QUERY, "wss://live.test/feed"), RuleAction.PauseStream(10_000), RuleDuration.UNTIL_OFF),
        Rule(RuleTarget(TargetKind.HOST, "wss://live.test/feed"), RuleAction.DropConnection, RuleDuration.NEXT_REQUEST),
    )

    @Test
    fun `every preset reads back as the rule it was made from`() {
        presets.forEach { rule -> assertEquals(rule, RuleScripts.parse(RuleScripts.generate(rule)), rule.toString()) }
    }

    @Test
    fun `the header is one line of json the contract names`() {
        val source = RuleScripts.generate(presets[0])
        val first = source.lineSequence().first()
        assertEquals(
            """// dta-rule {"v":1,"target":{"kind":"pathAnyQuery","method":"GET","value":"http://127.0.0.1:8090/weather/places"},"action":{"kind":"delay","ms":1500},"duration":"untilOff"}""",
            first,
        )
        val json = Json.parseToJsonElement(first.removePrefix("// dta-rule ")).jsonObject
        assertEquals("delay", json["action"]!!.jsonObject["kind"]!!.toString().trim('"'))
    }

    @Test
    fun `the generated body has the contract's handlers and descriptions`() {
        fun body(i: Int) = RuleScripts.generate(presets[i])
        assertTrue(body(0).contains("function onRequest(req){ if(!match(req)) return; sleep(1500); description(\"delay 1.5 s (rule)\"); }"), body(0))
        assertTrue(body(1).contains("function onResponse(res, req){ if(!match(req)) return; throttle(51200); description(\"slow network 50 KB/s (rule)\"); }"), body(1))
        assertTrue(body(2).contains("respond({status:503") && body(2).contains("description(\"error 503 (rule)\")"), body(2))
        assertTrue(body(4).contains("description(\"connection dropped (rule)\"); return drop();"), body(4))
        assertTrue(body(5).contains("sleep(60000); description(\"timeout after 60 s (rule)\"); return drop();"), body(5))
        val offline = body(6)
        assertTrue(!offline.contains("match(req)"), "offline has no target check")
        assertTrue(offline.contains("onRequest") && offline.contains("drop()") && offline.contains("onWsReceive") && offline.contains("onWsSend") && offline.contains("conn.close()"), offline)
        assertTrue(offline.contains("description(\"offline (rule)\")"), offline)
        assertTrue(body(7).contains("function onWsReceive(msg, conn){ if(!match(conn)) return; hold(2000); description(\"messages delayed 2 s (rule)\"); }"), body(7))
        assertTrue(body(8).contains("state.get(k) || (Date.now() + 10000)") && body(8).contains("description(\"stream paused 10 s (rule)\"); return drop();"), body(8))
        assertTrue(body(9).contains("description(\"connection dropped (rule)\"); conn.close(); return drop();"), body(9))
    }

    @Test
    fun `next request acts once`() {
        val once = RuleScripts.generate(presets[5])
        assertTrue(once.contains("if (state.get(\"done\")) return;") && once.contains("state.set(\"done\", true);"), once)
        assertTrue(!RuleScripts.generate(presets[0]).contains("state.get(\"done\")"))
    }

    @Test
    fun `match follows the target kind`() {
        assertTrue(RuleScripts.generate(Rule(RuleTarget(TargetKind.EXACT_URL, url), RuleAction.Delay(1), RuleDuration.UNTIL_OFF)).contains("req.url === "))
        assertTrue(RuleScripts.generate(presets[0]).contains("req.url.split(\"?\")[0] === "))
        assertTrue(RuleScripts.generate(presets[0]).contains("req.method"), "a method in the target is checked")
        assertTrue(!RuleScripts.generate(Rule(RuleTarget(TargetKind.PATH_ANY_QUERY, url), RuleAction.Delay(1), RuleDuration.UNTIL_OFF)).contains("req.method"))
        assertTrue(RuleScripts.generate(presets[6].copy(action = RuleAction.Delay(1))).contains("host"))
    }

    @Test
    fun `a source without a valid header is no rule`() {
        assertNull(RuleScripts.parse("function onRequest(r) {}"))
        assertNull(RuleScripts.parse("// dta-rule {broken"))
        assertNull(RuleScripts.parse("""// dta-rule {"v":2,"target":{"kind":"host","value":"a"},"action":{"kind":"offline"},"duration":"untilOff"}"""))
        assertNull(RuleScripts.parse("""// dta-rule {"v":1,"target":{"kind":"nope","value":"a"},"action":{"kind":"offline"},"duration":"untilOff"}"""))
        assertNull(RuleScripts.parse("""// dta-rule {"v":1,"target":{"kind":"host","value":"a"},"action":{"kind":"unknown"},"duration":"untilOff"}"""))
    }

    @Test
    fun `the name and the line say target and action`() {
        assertEquals("Delay 1.5 s · /weather/places", RuleScripts.name(presets[0]))
        assertEquals("GET /weather/places → delay 1.5 s · until turned off", RuleScripts.line(presets[0]))
        assertEquals("host api.test → offline · next request", RuleScripts.line(presets[6].copy(duration = RuleDuration.NEXT_REQUEST)))
        assertEquals("error 503", RuleScripts.actionText(presets[2].action))
        assertEquals("slow network 50 KB/s", RuleScripts.actionText(presets[1].action))
        assertEquals("timeout after 60 s", RuleScripts.actionText(presets[5].action))
        assertEquals("messages delayed 2 s", RuleScripts.actionText(presets[7].action))
        assertEquals("stream paused 10 s", RuleScripts.actionText(presets[8].action))
        assertEquals("connection dropped", RuleScripts.actionText(presets[9].action))
    }

    @Test
    fun `a rule's name and line say the address as the person typed it`() {
        val rule = Rule(RuleTarget(TargetKind.EXACT_URL, "https://api.test/v1/me?token=s3cr3t&page=2", "GET"), RuleAction.Delay(1000), RuleDuration.UNTIL_OFF)
        assertEquals("Delay 1 s · /v1/me?token=s3cr3t&page=2", RuleScripts.name(rule))
        assertEquals("GET /v1/me?token=s3cr3t&page=2 → delay 1 s · until turned off", RuleScripts.line(rule))
    }

    @Test
    fun `an agent reads a rule's name and target masked, with the fingerprint its entries have`() {
        val url = "https://api.test/echo?access_token=SEED%2BQUERY-123&page=2"
        val rule = Rule(RuleTarget(TargetKind.EXACT_URL, url, "POST"), RuleAction.Delay(1500), RuleDuration.UNTIL_OFF)
        Redactor.use(FingerprintKey(ByteArray(32) { 2 }))
        try {
            val stored = ScriptInfo(id = "a1", name = RuleScripts.name(rule), origin = ScriptOrigin.RULE, enabled = true, persisted = true, source = RuleScripts.generate(rule))
            val read = ScriptRedaction.script(stored, mutableListOf())
            val mask = Redactor.url(url, "entry").first.substringAfter("access_token=").substringBefore('&')
            assertEquals("Delay 1.5 s · /echo?access_token=$mask&page=2", read.name)
            assertTrue("QUERY-123" !in read.source!!, read.source)
            val line = RuleScripts.line(assertNotNull(RuleScripts.parse(read.source!!)))
            assertEquals("POST /echo?access_token=$mask&page=2 → delay 1.5 s · until turned off", line)
        } finally {
            Redactor.use(null)
        }
    }

    @Test
    fun `values with quotes and backslashes survive the script text`() {
        val rule = Rule(RuleTarget(TargetKind.EXACT_URL, "https://x.test/a\"b\\c"), RuleAction.Error(500, "text/plain", "say \"hi\"\n"), RuleDuration.UNTIL_OFF)
        assertEquals(rule, RuleScripts.parse(RuleScripts.generate(rule)))
    }

    @Test
    fun `a header can be read from a source that does not start with it`() {
        val source = "\n\n" + RuleScripts.generate(presets[0])
        assertEquals(presets[0], RuleScripts.parse(source))
        val obj: JsonObject = Json.parseToJsonElement(RuleScripts.generate(presets[0]).lineSequence().first().removePrefix("// dta-rule ")).jsonObject
        assertEquals(1, obj["v"]!!.toString().toInt())
    }

    /** A timeout holds the call past any usual client timeout (a 10 s hold would race with a 10 s client timeout), then drops it. */
    @Test
    fun `a timeout rule holds the call for a minute at least, whatever its stored time`() {
        val short = Rule(path, RuleAction.Fail(FailMode.TIMEOUT, 10_000))
        assertTrue(RuleScripts.generate(short).contains("sleep(60000); "), RuleScripts.generate(short))
        assertEquals(short, RuleScripts.parse(RuleScripts.generate(short)))
        val long = Rule(path, RuleAction.Fail(FailMode.TIMEOUT, 90_000))
        assertTrue(RuleScripts.generate(long).contains("sleep(90000); "))
    }
}
