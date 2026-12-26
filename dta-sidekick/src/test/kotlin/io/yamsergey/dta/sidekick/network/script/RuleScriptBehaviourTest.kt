package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.present.core.rules.FailMode
import io.yamsergey.dta.present.core.rules.Rule
import io.yamsergey.dta.present.core.rules.RuleAction
import io.yamsergey.dta.present.core.rules.RuleDuration
import io.yamsergey.dta.present.core.rules.RuleScripts
import io.yamsergey.dta.present.core.rules.RuleTarget
import io.yamsergey.dta.present.core.rules.TargetKind
import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The sources RuleScripts generates, run in the real script engine: what each preset does to traffic (feature 081, FR-030, FR-030a). */
class RuleScriptBehaviourTest {

    private val places = "http://127.0.0.1:8090/weather/places"
    private val path = RuleTarget(TargetKind.PATH_ANY_QUERY, places, "GET")
    private val ws = RuleTarget(TargetKind.HOST, "wss://live.test/feed")

    private fun chain(rule: Rule): ScriptChain {
        val runtime = ScriptRuntime()
        runtime.install(RuleScripts.generate(rule), name = RuleScripts.name(rule), origin = ScriptOrigin.RULE)
        return runtime.current()!!
    }

    private fun request(url: String = "$places?q=osl", method: String = "GET") =
        ScriptRequest(url, method, listOf(Header("Accept", "*/*")), "okhttp3", "r1-1:1", null)

    private fun connection(url: String = "wss://live.test/feed?token=x", id: String = "c1") = ScriptConnection(url, "okhttp3-ws", id)

    @Test
    fun `a next request rule is spent by its first hit, so the app turns it off itself`() {
        fun spentBy(rule: Rule): List<String> {
            val runtime = ScriptRuntime()
            val spent = mutableListOf<String>()
            runtime.onSpent = { spent += it }
            runtime.install(RuleScripts.generate(rule), id = "a", name = RuleScripts.name(rule), origin = ScriptOrigin.RULE)
            runtime.account(ScriptHandler.REQUEST, runtime.current()!!.onRequest(request()), null)
            return spent
        }
        assertEquals(listOf("a"), spentBy(Rule(path, RuleAction.Error(503), RuleDuration.NEXT_REQUEST)))
        assertEquals(emptyList(), spentBy(Rule(path, RuleAction.Error(503), RuleDuration.UNTIL_OFF)))
        // A paused stream is spent only when its window has passed: its first held message must not end it.
        assertTrue(!ScriptRuntime.spentByOneHit(ScriptOrigin.RULE, RuleScripts.generate(Rule(ws, RuleAction.PauseStream(10_000), RuleDuration.NEXT_REQUEST))))
        assertTrue(!ScriptRuntime.spentByOneHit(ScriptOrigin.USER, RuleScripts.generate(Rule(path, RuleAction.Error(503), RuleDuration.NEXT_REQUEST))))
    }

    @Test
    fun `delay holds the matching request and only it`() {
        val c = chain(Rule(path, RuleAction.Delay(60)))
        val hit = c.onRequest(request())
        assertEquals(Effect.None, hit.effect)
        assertTrue(hit.delayMs >= 50, "held ${hit.delayMs} ms")
        assertTrue(hit.description.orEmpty().endsWith("(rule)"), "described: ${hit.description}")
        assertEquals(0, c.onRequest(request("http://127.0.0.1:8090/weather/forecast/oslo")).delayMs)
        assertEquals(0, c.onRequest(request(method = "POST")).delayMs, "the method is part of the target")
    }

    @Test
    fun `slow network throttles the response of the matching request`() {
        val c = chain(Rule(path, RuleAction.Slow(2048)))
        val hit = c.onResponse(ScriptResponse(200, emptyList(), null), request())
        assertEquals(2048L, hit.throttleBytesPerSecond)
        assertNull(c.onResponse(ScriptResponse(200, emptyList(), null), request("http://127.0.0.1:8090/other")).throttleBytesPerSecond)
    }

    @Test
    fun `error answers with the status and body, the request never reaches the server`() {
        val c = chain(Rule(path, RuleAction.Error(503)))
        val mock = assertIs<Effect.Mock>(c.onRequest(request()).effect).response
        assertEquals(503, mock.status)
        assertEquals("""{"error":"Service unavailable"}""", String(mock.body))
        assertTrue(mock.headers.any { it.name.equals("content-type", true) && it.value == "application/json" })
        assertEquals(Effect.None, c.onRequest(request("http://127.0.0.1:8090/other")).effect)
    }

    @Test
    fun `fail dropped drops the call`() {
        val c = chain(Rule(path, RuleAction.Fail(FailMode.DROPPED)))
        assertEquals(Effect.Drop, c.onRequest(request()).effect)
    }

    @Test
    fun `fail timeout holds the call for a minute at least and then drops it`() {
        val c = chain(Rule(path, RuleAction.Fail(FailMode.TIMEOUT, 10_000)))
        assertTrue(RuleScripts.generate(Rule(path, RuleAction.Fail(FailMode.TIMEOUT, 10_000))).contains("sleep(60000)"))
        // The client gave up at once (a cancelled call): the hold stops, then the call is dropped.
        val result = CallAbort.around({ true }) { c.onRequest(request()) }
        assertEquals(Effect.Drop, result.effect)
        assertTrue(result.delayMs < 5_000, "the held call stopped with its client: ${result.delayMs} ms")
    }

    @Test
    fun `offline drops every request and cuts every connection`() {
        val c = chain(Rule(RuleTarget(TargetKind.HOST, "http://127.0.0.1:8090/"), RuleAction.Offline))
        assertEquals(Effect.Drop, c.onRequest(request("https://anything.test/x")).effect)
        val received = c.onWsReceive(ScriptMessage.text("tick"), connection("wss://other.test/y", "c9"))
        assertEquals(Effect.Drop, received.effect)
        assertEquals(listOf("c9"), received.closes)
        val sent = c.onWsSend(ScriptMessage.text("hi"), connection("wss://other.test/y", "c9"))
        assertEquals(Effect.Drop, sent.effect)
        assertEquals(listOf("c9"), sent.closes)
    }

    @Test
    fun `next request acts once`() {
        val c = chain(Rule(path, RuleAction.Error(503), RuleDuration.NEXT_REQUEST))
        assertIs<Effect.Mock>(c.onRequest(request()).effect)
        assertEquals(Effect.None, c.onRequest(request()).effect, "the second matching request passes")
    }

    @Test
    fun `targets match by exact url, path with any query and host`() {
        val exact = chain(Rule(RuleTarget(TargetKind.EXACT_URL, "$places?q=osl"), RuleAction.Fail(FailMode.DROPPED)))
        assertEquals(Effect.Drop, exact.onRequest(request("$places?q=osl")).effect)
        assertEquals(Effect.None, exact.onRequest(request("$places?q=o")).effect)
        val anyQuery = chain(Rule(RuleTarget(TargetKind.PATH_ANY_QUERY, places), RuleAction.Fail(FailMode.DROPPED)))
        assertEquals(Effect.Drop, anyQuery.onRequest(request("$places?q=o")).effect)
        assertEquals(Effect.Drop, anyQuery.onRequest(request(places)).effect)
        assertEquals(Effect.None, anyQuery.onRequest(request("http://127.0.0.1:8090/weather/forecast/oslo")).effect)
        val host = chain(Rule(RuleTarget(TargetKind.HOST, places), RuleAction.Fail(FailMode.DROPPED)))
        assertEquals(Effect.Drop, host.onRequest(request("http://127.0.0.1:8090/anything/else?x=1")).effect)
        assertEquals(Effect.None, host.onRequest(request("http://other.test/weather/places")).effect)
    }

    @Test
    fun `delay messages holds each incoming message of the connection`() {
        val c = chain(Rule(ws, RuleAction.DelayMessages(60)))
        val hit = c.onWsReceive(ScriptMessage.text("tick"), connection())
        assertEquals(Effect.None, hit.effect)
        assertTrue(hit.delayMs >= 50, "held ${hit.delayMs} ms")
        assertEquals(0, c.onWsReceive(ScriptMessage.text("tick"), connection("wss://other.test/feed")).delayMs)
    }

    @Test
    fun `pause stream drops the messages for its time, per connection, then lets them through`() {
        val c = chain(Rule(ws, RuleAction.PauseStream(300)))
        assertEquals(Effect.Drop, c.onWsReceive(ScriptMessage.text("a"), connection(id = "c1")).effect)
        assertEquals(Effect.Drop, c.onWsReceive(ScriptMessage.text("b"), connection(id = "c1")).effect)
        // Another connection has its own pause.
        assertEquals(Effect.Drop, c.onWsReceive(ScriptMessage.text("x"), connection(id = "c2")).effect)
        Thread.sleep(350)
        assertEquals(Effect.None, c.onWsReceive(ScriptMessage.text("c"), connection(id = "c1")).effect)
    }

    @Test
    fun `drop connection cuts it the way a network failure does, once with next request`() {
        val c = chain(Rule(ws, RuleAction.DropConnection, RuleDuration.NEXT_REQUEST))
        val first = c.onWsReceive(ScriptMessage.text("a"), connection())
        assertEquals(Effect.Drop, first.effect)
        assertEquals(listOf("c1"), first.closes)
        val second = c.onWsReceive(ScriptMessage.text("b"), connection())
        assertEquals(Effect.None, second.effect)
        assertTrue(second.closes.isEmpty())
    }

    @Test
    fun `drop connection until turned off cuts every connection of the target`() {
        val c = chain(Rule(ws, RuleAction.DropConnection))
        assertEquals(listOf("c1"), c.onWsReceive(ScriptMessage.text("a"), connection()).closes)
        assertEquals(listOf("c2"), c.onWsReceive(ScriptMessage.text("a"), connection(id = "c2")).closes)
        assertTrue(c.onWsReceive(ScriptMessage.text("a"), connection("wss://other.test/feed", "c3")).closes.isEmpty())
    }
}
