package io.yamsergey.dta.sidecar.bridge

import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The numbers the notification shows, by the same `status:error` meaning as the Errors chip and the CLI. */
class RequestCounterTest {
    private val counter = RequestCounter()

    private fun http(id: String, status: Int?, state: HttpState = HttpState.COMPLETE, ms: Long? = 20, url: String = "https://api.test/weather/places?q=osl") =
        HttpEntry(id = id, runId = "r", timeMs = 0, library = "okhttp3", method = "GET", url = url, state = state, status = status, durationMs = ms)

    @Test
    fun `a call that is updated is one request`() {
        counter.accept(http("r:1", null, HttpState.PENDING, null))
        counter.accept(http("r:1", 200))
        assertEquals(1, counter.state().requests)
        assertEquals(0, counter.state().errors)
    }

    @Test
    fun `4xx, 5xx and failed are errors, once each, and a retry that succeeds is not one`() {
        counter.accept(http("r:1", 404))
        counter.accept(http("r:2", 503))
        counter.accept(http("r:3", null, HttpState.FAILED, null))
        counter.accept(http("r:4", 200))
        counter.accept(http("r:2", 503))
        assertEquals(4, counter.state().requests)
        assertEquals(3, counter.state().errors)
        counter.accept(http("r:1", 200))
        assertEquals(2, counter.state().errors)
    }

    @Test
    fun `a socket counts once, its messages not at all, a failed one or one closed with 1006 is an error`() {
        counter.accept(WsConnectionEntry(id = "r:5", runId = "r", timeMs = 0, library = "okhttp3-ws", url = "wss://api.test/v2", state = WsState.OPEN))
        counter.accept(WsMessageEntry(id = "r:6", runId = "r", timeMs = 1, library = "okhttp3-ws", connectionId = "r:5", direction = io.yamsergey.dta.protocol.network.Direction.IN, opcode = io.yamsergey.dta.protocol.network.MessageOpcode.TEXT, payload = io.yamsergey.dta.protocol.network.BodyInfo(part = io.yamsergey.dta.protocol.network.BodyPart.MESSAGE, storedBytes = 1, completeness = io.yamsergey.dta.protocol.network.Completeness.COMPLETE)))
        assertEquals(1, counter.state().requests)
        counter.accept(WsConnectionEntry(id = "r:5", runId = "r", timeMs = 0, library = "okhttp3-ws", url = "wss://api.test/v2", state = WsState.CLOSED, closeCode = 1006))
        assertEquals(1, counter.state().errors)
    }

    @Test
    fun `the last request says method, path and query, status and time`() {
        assertNull(counter.state().last)
        counter.accept(http("r:1", 200, ms = 31))
        val last = counter.state().last!!
        assertEquals("GET", last.method)
        assertEquals("/weather/places?q=osl", last.target)
        assertEquals("200", last.status)
        assertEquals(31L, last.ms)
        counter.accept(http("r:2", null, HttpState.FAILED, null, url = "https://api.test"))
        assertEquals("/", counter.state().last!!.target)
        assertEquals("failed", counter.state().last!!.status)
    }
}
