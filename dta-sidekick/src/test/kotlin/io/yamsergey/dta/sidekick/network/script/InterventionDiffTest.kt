package io.yamsergey.dta.sidekick.network.script

import io.yamsergey.dta.protocol.network.ChangedField
import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class InterventionDiffTest {

    private val ref = ScriptRef("s", "named", ScriptOrigin.USER)

    @Test
    fun `no effect, delay, throttle or error is no record`() {
        assertNull(InterventionDiff.record(ref, ScriptHandler.REQUEST, ScriptResult<RequestChange>(Effect.None, scriptMs = 3)))
    }

    @Test
    fun `changed fields are exactly the ones the script changed`() {
        val record = InterventionDiff.record(
            ref, ScriptHandler.REQUEST,
            ScriptResult(Effect.Change(RequestChange(headers = listOf(Header("A", "b")), body = byteArrayOf(1))), delayMs = 10, scriptMs = 2),
        )
        assertEquals(InterventionRecord("s", "named", handlers = listOf(ScriptHandler.REQUEST), changed = listOf(ChangedField.HEADERS, ChangedField.BODY), delayMs = 10, scriptMs = 2), record)
        val response = InterventionDiff.record(ref, ScriptHandler.RESPONSE, ScriptResult(Effect.Change(ResponseChange(status = 200))))
        assertEquals(listOf(ChangedField.STATUS), response!!.changed)
        val message = InterventionDiff.record(ref, ScriptHandler.WS_SEND, ScriptResult(Effect.Change(MessageChange(text = "x"))))
        assertEquals(listOf(ChangedField.PAYLOAD), message!!.changed)
    }

    @Test
    fun `mock, drop, delay-only, throttle and errors are recorded`() {
        assertEquals(true, InterventionDiff.record(ref, ScriptHandler.REQUEST, ScriptResult<RequestChange>(Effect.Mock(ScriptedResponse(503, emptyList(), byteArrayOf()))))!!.mocked)
        assertEquals(true, InterventionDiff.record(ref, ScriptHandler.REQUEST, ScriptResult<RequestChange>(Effect.Drop))!!.dropped)
        assertEquals(2000, InterventionDiff.record(ref, ScriptHandler.REQUEST, ScriptResult<RequestChange>(Effect.None, delayMs = 2000))!!.delayMs)
        assertEquals(100, InterventionDiff.record(ref, ScriptHandler.RESPONSE, ScriptResult<ResponseChange>(Effect.None, throttleBytesPerSecond = 100))!!.throttleBytesPerSecond)
        val error = InterventionDiff.record(ref, ScriptHandler.REQUEST, ScriptResult<RequestChange>(Effect.None, error = "onRequest: boom"))!!
        assertEquals("onRequest: boom", error.error)
        assertEquals(emptyList(), error.handlers, "a failed handler had no effect")
    }

    @Test
    fun `a description rides on what the handler did, and alone is no record`() {
        val record = InterventionDiff.record(ref, ScriptHandler.REQUEST, ScriptResult<RequestChange>(Effect.None, delayMs = 10, description = "slow auth"))
        assertEquals("slow auth", record!!.description)
        assertNull(InterventionDiff.record(ref, ScriptHandler.REQUEST, ScriptResult<RequestChange>(Effect.None, description = "looked")))
        val merged = InterventionDiff.merge(listOf(record), listOf(InterventionRecord("s", handlers = listOf(ScriptHandler.RESPONSE), description = "then 503")))
        assertEquals("slow auth; then 503", merged.single().description)
    }

    @Test
    fun `request and response records of one exchange merge`() {
        val a = InterventionRecord("s", handlers = listOf(ScriptHandler.REQUEST), changed = listOf(ChangedField.HEADERS), delayMs = 100, scriptMs = 1)
        val b = InterventionRecord("s", handlers = listOf(ScriptHandler.RESPONSE), changed = listOf(ChangedField.STATUS), delayMs = 50, scriptMs = 2, throttleBytesPerSecond = 10)
        assertEquals(
            listOf(InterventionRecord("s", handlers = listOf(ScriptHandler.REQUEST, ScriptHandler.RESPONSE), changed = listOf(ChangedField.HEADERS, ChangedField.STATUS), delayMs = 150, scriptMs = 3, throttleBytesPerSecond = 10)),
            InterventionDiff.merge(listOf(a), listOf(b)),
        )
        assertEquals(listOf(a), InterventionDiff.merge(listOf(a), emptyList()))
        assertEquals(listOf(b), InterventionDiff.merge(emptyList(), listOf(b)))
    }

    @Test
    fun `merging keeps one record per script, in first-seen order`() {
        val a1 = InterventionRecord("a", handlers = listOf(ScriptHandler.REQUEST), delayMs = 1)
        val b1 = InterventionRecord("b", handlers = listOf(ScriptHandler.REQUEST), delayMs = 2)
        val a2 = InterventionRecord("a", handlers = listOf(ScriptHandler.RESPONSE), delayMs = 3)
        val merged = InterventionDiff.merge(listOf(a1, b1), listOf(a2))
        assertEquals(listOf("a", "b"), merged.map { it.scriptId })
        assertEquals(4, merged[0].delayMs)
    }

    @Test
    fun `a rule script and a cut connection are on the record`() {
        val rule = InterventionDiff.record(ScriptRef("r", "Drop connection", ScriptOrigin.RULE), ScriptHandler.WS_RECEIVE, ScriptResult<MessageChange>(Effect.Drop, closes = listOf("c1"), description = "connection dropped (rule)"))!!
        assertEquals(true, rule.rule)
        assertEquals(true, rule.closedConnection)
        assertEquals("Drop connection", rule.scriptName)
        assertEquals(true, InterventionDiff.record(ref, ScriptHandler.WS_RECEIVE, ScriptResult<MessageChange>(Effect.None, closes = listOf("c1")))!!.closedConnection, "a cut alone is a visible effect")
    }
}
