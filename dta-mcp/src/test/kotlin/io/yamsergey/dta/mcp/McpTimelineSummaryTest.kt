package io.yamsergey.dta.mcp

import io.yamsergey.dta.client.DaemonCallException
import io.yamsergey.dta.daemon.timeline.Timeline
import io.yamsergey.dta.protocol.ops.DeviceRule
import io.yamsergey.dta.protocol.ops.Selected
import io.yamsergey.dta.protocol.ops.SelectionStatement
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.timeline.InputAction
import io.yamsergey.dta.protocol.timeline.InputPayload
import io.yamsergey.dta.protocol.timeline.Kinds
import io.yamsergey.dta.protocol.timeline.Sources
import io.yamsergey.dta.protocol.timeline.TimelineEvent
import io.yamsergey.dta.protocol.timeline.TimelinePage
import io.yamsergey.dta.protocol.timeline.TimelineRead
import io.yamsergey.dta.protocol.ui.UiEvent
import io.yamsergey.dta.protocol.ui.UiEventKind
import io.yamsergey.dta.protocol.ui.UiSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Features 015/016 (T015): every tool answer says what the app did since the last call, from every source. */
@org.junit.jupiter.api.extension.ExtendWith(NoBoundHits::class)
class McpTimelineSummaryTest {
    private val journal = Timeline(session = "j")
    private val uiCalls = mutableListOf<JsonObject>()
    private var uiFails = false
    private var seq = 0L

    private fun toast(text: String) {
        seq++
        val ui = UiEvent("1:$seq", seq, seq, seq, UiEventKind.TOAST, UiSource.TOAST, text = text)
        journal.ingest(TimelineRead(1, listOf(TimelineEvent(ui.id, seq, seq, seq, Sources.UI, Kinds.ui("toast"), ui = ui)), lastSeq = seq))
    }

    private fun click(text: String) {
        seq++
        journal.ingest(TimelineRead(1, listOf(TimelineEvent("1:$seq", seq, seq, seq, Sources.INPUT, Kinds.CLICK, input = InputPayload(InputAction.CLICK, text = text, via = "view"))), lastSeq = seq))
    }

    private val tools = McpTools(call = { op, params ->
        if (op == "timeline.events") {
            uiCalls += params
            if (uiFails) throw DaemonCallException(-32014, "app not connected", null)
            val since = (params["since"] as? JsonPrimitive)?.content
            val read: TimelinePage = journal.page(if (since == "end") journal.end() else since, 50)
            // As the daemon answers an mcp connection while the agents' setting is on (feature 072): redacted.
            val page = io.yamsergey.dta.protocol.timeline.TimelineRedaction.page(read)
            Selected(null, DtaJson.encodeToJsonElement(TimelinePage.serializer(), page))
        } else {
            Selected(SelectionStatement("emulator-5554", DeviceRule.ONLY_DEVICE, app = "com.example"), buildJsonObject { put("ok", true) })
        }
    })

    private fun call(session: String? = null) = runBlocking { tools.invoke("network_list", JsonObject(emptyMap()), session) }

    /** The cursor the hint names, and the events a read from it gives (the call the hint suggests). */
    private fun followed(text: String): List<String> {
        val cursor = Regex("""timeline_events since=(\S+) for details""").find(text)!!.groupValues[1]
        return journal.page(cursor, 50).events.map { it.id }
    }

    /** D-311 (015 US3): the hint names the cursor from before the announced events, so the call it suggests returns exactly them. */
    @Test
    fun `the hint's cursor returns the events it announces, one page`() {
        call()
        toast("Saved"); toast("Again")
        val text = call().text
        assertTrue("Since your last call: 2 events" in text, text)
        assertEquals(listOf("1:1", "1:2"), followed(text), text)
        // The next call announces only what came after, and its hint returns those.
        toast("Third")
        assertEquals(listOf("1:3"), followed(call().text))
    }

    @Test
    fun `the hint's cursor returns the events it announces, more than one page`() {
        call()
        repeat(60) { toast("t$it") }
        val text = call().text
        assertTrue("Since your last call: 50 events" in text, text)
        assertEquals((1..50).map { "1:$it" }, followed(text), "the announced 50, not the rest")
        // The 10 that did not fit are announced by the next call, and its hint returns them.
        val next = call().text
        assertEquals((51..60).map { "1:$it" }, followed(next), next)
    }

    @Test
    fun `the first call starts after what is kept and adds nothing`() {
        toast("old")
        val first = call()
        assertFalse("Since your last call" in first.text, first.text)
        assertEquals("end", (uiCalls.single()["since"] as JsonPrimitive).content)
        assertEquals("com.example", (uiCalls.single()["app"] as JsonPrimitive).content)
    }

    /** Decision 2026-11-22 (3), 072: the summary line is read through the same connection, so the daemon redacts it as it does the call's answer; it asks for nothing. */
    @Test
    fun `the summary is redacted by the daemon and asks for no redaction`() {
        call()
        toast("Saved, token=SEED-MS1")
        val second = call()
        assertTrue(uiCalls.none { "redact" in it }, "no per-call redaction: $uiCalls")
        assertFalse("SEED-MS1" in second.text, second.text)
        assertTrue("Since your last call" in second.text, second.text)
    }

    @Test
    fun `events between two calls end the second answer`() {
        call()
        toast("Saved")
        val second = call()
        assertTrue(second.text.endsWith("Since your last call: 1 event — toast \"Saved\". timeline_events since=j:0 for details."), second.text)
        val third = call()
        assertFalse("Since your last call" in third.text, third.text)
    }

    @Test
    fun `every source is counted`() {
        call()
        click("Delete")
        toast("Deleted")
        assertTrue(call().text.endsWith("Since your last call: 2 events — click \"Delete\", toast \"Deleted\". timeline_events since=j:0 for details."))
    }

    @Test
    fun `each session has its own cursor`() {
        call("a")
        call("b")
        toast("Saved")
        assertTrue("toast \"Saved\"" in call("a").text)
        assertTrue("toast \"Saved\"" in call("b").text)
    }

    @Test
    fun `a timeline that cannot be read never fails the tool`() {
        call()
        uiFails = true
        val outcome = call()
        assertFalse(outcome.isError)
        assertFalse("Since your last call" in outcome.text)
    }

    @Test
    fun `reading the timeline itself adds no summary`() = runBlocking {
        call()
        toast("Saved")
        val calls = uiCalls.size
        tools.invoke("timeline_events", JsonObject(emptyMap()), null)
        assertEquals(calls + 1, uiCalls.size)
    }
}
