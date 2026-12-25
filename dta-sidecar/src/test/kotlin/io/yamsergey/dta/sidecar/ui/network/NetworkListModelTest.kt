package io.yamsergey.dta.sidecar.ui.network

import io.yamsergey.dta.present.network.EntryRows
import io.yamsergey.dta.protocol.network.EntryKind
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsState
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.rpc.RpcErrorException
import io.yamsergey.dta.sidecar.ui.network.FakeNetworkApi.Companion.http
import kotlinx.serialization.json.jsonObject
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The network list (feature 081, US1): pages of 200, more on scroll, live inserts, chips, the query line unchanged. */
class NetworkListModelTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private fun model(api: FakeNetworkApi, pageSize: Int = 200) = NetworkListModel(api, pageSize, utc)
    private fun newestFirst(n: Int) = (n downTo 1).map { http(it) }

    @Test
    fun `the first page asks for 200 newest first with http, socket connections and socket messages`() {
        val api = FakeNetworkApi(newestFirst(3))
        model(api).refresh()
        val q = api.queries.single()
        assertEquals(200, q.limit)
        assertEquals(listOf(EntryKind.HTTP, EntryKind.WS_CONNECTION, EntryKind.WS_MESSAGE), q.filter?.kinds, "a message is a row of its own")
        assertEquals(io.yamsergey.dta.protocol.network.RunScope.CURRENT, q.filter?.runs, "the app's current run, as the plugin's list without the archive")
        assertNull(q.q, "no search: no query line")
        assertNull(q.before)
    }

    @Test
    fun `a row says status method path with the full query host library time duration and size`() {
        val api = FakeNetworkApi(listOf(http(3, url = "http://127.0.0.1:8090/weather/places?q=osl&units=metric", durationMs = 22, responseBytes = 104)))
        val m = model(api)
        m.refresh()
        val item = m.state.items.single()
        assertEquals("200", item.status)
        assertEquals("GET", item.method)
        assertEquals("/weather/places?q=osl&units=metric", item.path, "the query is not cut")
        assertEquals("127.0.0.1:8090 · okhttp", item.source)
        assertEquals("22 ms · 104 B", item.timing)
        assertTrue(Regex("""\d\d:\d\d:\d\d(\.\d+)?""").matches(item.time), item.time)
        assertNull(item.changed)
    }

    @Test
    fun `the rows are the plugin's rows for the same entries in the same order`() {
        val api = FakeNetworkApi(newestFirst(5))
        val m = model(api)
        m.refresh()
        assertEquals(api.entries.map { it.id }, m.state.items.map { it.id })
        val canned = api.entries.map { EntryRows.of(DtaJson.encodeToJsonElement(NetworkEntry.serializer(), it).jsonObject, utc) }
        assertEquals(canned.map { it.outcome.text }, m.state.items.map { it.status })
        assertEquals(canned.map { it.time }, m.state.items.map { it.time })
        assertEquals(canned.map { it.timing }, m.state.items.map { it.timing })
    }

    @Test
    fun `a changed row says what the script did`() {
        val rule = InterventionRecord(scriptId = "a1", scriptName = "Delay 1.5 s", rule = true, delayMs = 1500, description = "delayed 1.5 s")
        val api = FakeNetworkApi(listOf(http(1, interventions = listOf(rule)), http(2)))
        val m = model(api)
        m.refresh()
        assertEquals("delayed 1.5 s", m.state.items[0].changed)
        assertNull(m.state.items[1].changed)
    }

    @Test
    fun `a socket connection row shows its messages and state`() {
        val ws = WsConnectionEntry("r1:9", "r1", 1_700_000_100_000, "okhttp3-ws", url = "wss://example.org/live/prices", state = WsState.OPEN, openedAtMs = 1_700_000_100_000, messageCount = 12)
        val api = FakeNetworkApi(listOf(ws))
        val m = model(api)
        m.refresh()
        val item = m.state.items.single()
        assertEquals("WS", item.method)
        assertEquals("101 · open", item.status)
        assertTrue(item.timing.contains("12 msgs"), item.timing)
    }

    @Test
    fun `more pages load on scroll after the cursor and stop at the end`() {
        val api = FakeNetworkApi(newestFirst(5))
        val m = model(api, pageSize = 2)
        m.refresh()
        assertEquals(listOf("r1:5", "r1:4"), m.state.items.map { it.id })
        assertTrue(m.state.hasMore)
        m.loadMore()
        assertEquals("r1:4", api.queries.last().before)
        assertEquals(listOf("r1:5", "r1:4", "r1:3", "r1:2"), m.state.items.map { it.id })
        m.loadMore()
        assertEquals(listOf("r1:5", "r1:4", "r1:3", "r1:2", "r1:1"), m.state.items.map { it.id })
        assertEquals(false, m.state.hasMore)
        val calls = api.queries.size
        m.loadMore()
        assertEquals(calls, api.queries.size, "nothing more: no call")
    }

    @Test
    fun `counts and the rest are stated without a number the app did not give`() {
        val api = FakeNetworkApi(newestFirst(5), stored = 1000)
        val m = model(api, pageSize = 2)
        m.refresh()
        assertEquals("2 shown · more", m.state.count, "the stored count includes socket messages: it is not this list's")
        assertEquals("2+ requests", m.state.headline)
        val all = FakeNetworkApi(newestFirst(3))
        val m2 = model(all)
        m2.refresh()
        assertEquals("3 requests", m2.state.count)
        assertEquals("3 requests", m2.state.headline)
        val one = FakeNetworkApi(listOf(http(1)))
        val m3 = model(one)
        m3.refresh()
        assertEquals("1 request", m3.state.count)
        assertEquals("1 request", m3.state.headline)
    }

    @Test
    fun `the status cell is short enough for its column`() {
        val ws = WsConnectionEntry("r1:9", "r1", 1_700_000_100_000, "okhttp3-ws", url = "wss://example.org/live", state = WsState.OPEN, messageCount = 1)
        val api = FakeNetworkApi(listOf(http(4, status = null, durationMs = null), http(3, status = 503), ws, http(1)))
        val m = model(api)
        m.refresh()
        assertEquals(listOf("…", "503", "WS", "200"), m.state.items.map { it.statusCell })
    }

    @Test
    fun `a failed request says failed in a short word`() {
        val failed = io.yamsergey.dta.protocol.network.HttpEntry("r1:5", "r1", 1_700_000_005_000, "okhttp3", method = "GET", url = "http://h/x", state = io.yamsergey.dta.protocol.network.HttpState.FAILED, failure = "java.net.ConnectException: refused")
        val ended = io.yamsergey.dta.protocol.network.HttpEntry("r1:6", "r1", 1_700_000_006_000, "okhttp3", method = "GET", url = "http://h/y", state = io.yamsergey.dta.protocol.network.HttpState.PROCESS_ENDED)
        val m = model(FakeNetworkApi(listOf(ended, failed)))
        m.refresh()
        assertEquals(listOf("ended", "failed"), m.state.items.map { it.statusCell })
    }

    @Test
    fun `search passes the query line unchanged`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.setSearch("status:error host:example.org  oslo")
        assertEquals("status:error host:example.org  oslo", api.queries.last().q)
    }

    @Test
    fun `chips map to query line words and join the search`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.toggle(NetworkListModel.Chip.ERRORS)
        assertEquals("status:error", api.queries.last().q)
        m.toggle(NetworkListModel.Chip.SLOW)
        assertEquals("status:error duration:>1s", api.queries.last().q)
        m.toggle(NetworkListModel.Chip.WEBSOCKET)
        m.toggle(NetworkListModel.Chip.CHANGED)
        assertEquals("status:error duration:>1s kind:ws has:intervention", api.queries.last().q)
        m.setSearch("oslo")
        assertEquals("status:error duration:>1s kind:ws has:intervention oslo", api.queries.last().q)
        m.toggle(NetworkListModel.Chip.ERRORS)
        assertEquals("duration:>1s kind:ws has:intervention oslo", api.queries.last().q)
        assertEquals(setOf(NetworkListModel.Chip.SLOW, NetworkListModel.Chip.WEBSOCKET, NetworkListModel.Chip.CHANGED), m.state.chips)
    }

    @Test
    fun `HTTP shows only requests and takes the place of WebSocket, as the plugin's kind choice does`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals("kind:http", api.queries.last().q)
        assertEquals(null, m.state.problem)
        m.toggle(NetworkListModel.Chip.WEBSOCKET)
        assertEquals("kind:ws", api.queries.last().q)
        assertEquals(setOf(NetworkListModel.Chip.WEBSOCKET), m.state.chips)
        m.toggle(NetworkListModel.Chip.ERRORS)
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals("status:error kind:http", api.queries.last().q)
        assertEquals(setOf(NetworkListModel.Chip.ERRORS, NetworkListModel.Chip.HTTP), m.state.chips)
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals("status:error", api.queries.last().q)
    }

    @Test
    fun `a line with a problem is stated and asks nothing`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.refresh()
        val calls = api.queries.size
        m.setSearch("status:banana")
        assertEquals(calls, api.queries.size)
        assertTrue(m.state.problem!!.contains("status"), m.state.problem)
        m.setSearch("status:error")
        assertNull(m.state.problem)
    }

    @Test
    fun `a failure states what and why and keeps the rows`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.refresh()
        api.failure = RpcErrorException(-32000, "the store is reading earlier runs")
        m.refresh()
        assertTrue(m.state.error!!.contains("the store is reading earlier runs"), m.state.error)
        assertEquals(2, m.state.items.size, "what was shown stays")
        api.failure = null
        m.refresh()
        assertNull(m.state.error)
    }

    @Test
    fun `a live record is inserted on top and an update replaces its row in place`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.refresh()
        m.startLive()
        assertEquals(1, api.feedOpened)
        api.emit(http(3, status = null, durationMs = null))
        assertEquals(listOf("r1:3", "r1:2", "r1:1"), m.state.items.map { it.id })
        assertEquals("pending", m.state.items[0].status.lowercase())
        api.emit(http(3, status = 503))
        assertEquals(listOf("r1:3", "r1:2", "r1:1"), m.state.items.map { it.id })
        assertEquals("503", m.state.items[0].status)
        api.emit(http(1, status = 404))
        assertEquals("404", m.state.items[2].status)
    }

    @Test
    fun `the list is read again once the feed is open so nothing between the two is missed`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.refresh()
        val before = api.queries.size
        m.startLive()
        assertEquals(1, api.feedOpened)
        assertEquals(before + 1, api.queries.size)
    }

    @Test
    fun `a feed event is handed to the poster and never handled on the thread that delivered it`() {
        // The event thread is the one that delivers the answer a blocked call waits for: handling an event there under the model's lock deadlocked the sidecar.
        val api = FakeNetworkApi(newestFirst(2))
        val tasks = ArrayList<() -> Unit>()
        val m = NetworkListModel(api, 200, utc, post = { tasks += it })
        m.refresh()
        m.startLive()
        api.emit(http(3))
        assertEquals(listOf("r1:2", "r1:1"), m.state.items.map { it.id }, "nothing handled yet")
        assertEquals(1, tasks.size)
        tasks.forEach { it() }
        assertEquals(listOf("r1:3", "r1:2", "r1:1"), m.state.items.map { it.id })
        api.end("overflow")
        assertEquals(1, tasks.size - 1, "the end of a feed is handed over too")
    }

    private fun wsMessage(n: Int, text: String, direction: Direction = Direction.IN, connection: String = "r1:9", timeMs: Long = 1_700_000_200_000 + n * 10L) =
        WsMessageEntry("r1:$n", "r1", timeMs, "okhttp3-ws", connectionId = connection, url = "wss://ws.kraken.com/v2", direction = direction, opcode = MessageOpcode.TEXT,
            payload = BodyInfo(BodyPart.MESSAGE, text.length.toLong(), completeness = Completeness.COMPLETE, preview = text))

    @Test
    fun `the list asks for connections, requests and socket messages`() {
        val api = FakeNetworkApi(newestFirst(1))
        model(api).refresh()
        assertEquals(setOf(io.yamsergey.dta.protocol.network.EntryKind.HTTP, io.yamsergey.dta.protocol.network.EntryKind.WS_CONNECTION, io.yamsergey.dta.protocol.network.EntryKind.WS_MESSAGE),
            api.queries.last().filter!!.kinds!!.toSet())
    }

    @Test
    fun `a socket message is its own row, in time order, with its direction, payload and socket`() {
        val api = FakeNetworkApi(newestFirst(1))
        val m = model(api)
        m.refresh()
        m.startLive()
        api.emit(wsMessage(30, """{"channel":"ticker"}""", Direction.IN), wsMessage(31, "subscribe", Direction.OUT))
        val rows = m.state.items
        assertEquals(listOf("r1:31", "r1:30", "r1:1"), rows.map { it.id }, "newest first")
        val sent = rows.first { it.id == "r1:31" }
        val received = rows.first { it.id == "r1:30" }
        assertTrue(sent.isMessage && received.isMessage)
        assertEquals("↑", sent.arrow)
        assertEquals("↓", received.arrow)
        assertEquals("""{"channel":"ticker"}""", received.preview)
        assertEquals("WS /v2 · 20 B", received.messageSource)
        assertFalse(rows.first { it.id == "r1:1" }.isMessage)
    }

    @Test
    fun `a message of an earlier time goes where its time puts it, and a repeat replaces the row`() {
        val api = FakeNetworkApi(newestFirst(1))
        val m = model(api)
        m.refresh()
        m.startLive()
        api.emit(wsMessage(30, "a", timeMs = 1_700_000_300_000), wsMessage(32, "c", timeMs = 1_700_000_500_000))
        api.emit(wsMessage(31, "b", timeMs = 1_700_000_400_000))
        assertEquals(listOf("r1:32", "r1:31", "r1:30"), m.state.items.map { it.id }.filter { it != "r1:1" })
        api.emit(wsMessage(31, "b again", timeMs = 1_700_000_400_000))
        assertEquals(1, m.state.items.count { it.id == "r1:31" })
        assertEquals("b again", m.state.items.first { it.id == "r1:31" }.preview)
    }

    @Test
    fun `the list keeps at most MAX_ROWS rows and says there is more when it dropped the oldest`() {
        val api = FakeNetworkApi(newestFirst(1))
        val m = model(api)
        m.refresh()
        m.startLive()
        val many = (100 until 100 + NetworkListModel.MAX_ROWS + 50).map { wsMessage(it, "m$it", timeMs = 1_700_001_000_000L + it) }
        api.emit(*many.toTypedArray())
        assertEquals(NetworkListModel.MAX_ROWS, m.state.items.size)
        assertEquals("r1:${100 + NetworkListModel.MAX_ROWS + 49}", m.state.items.first().id, "the newest stay")
        assertTrue(m.state.hasMore)
    }

    @Test
    fun `with a search the live record asks the sidekick again instead of guessing`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.setSearch("status:error")
        m.startLive()
        val before = api.queries.size
        api.emit(http(3, status = 503))
        assertEquals(before + 1, api.queries.size)
        assertEquals("status:error", api.queries.last().q)
    }

    @Test
    fun `a feed that ended is read again and opened again`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.refresh()
        m.startLive()
        val before = api.queries.size
        api.end("overflow")
        assertEquals(before + 1, api.queries.size)
        assertEquals(2, api.feedOpened)
    }

    @Test
    fun `stopping live closes the feed`() {
        val api = FakeNetworkApi(newestFirst(1))
        val m = model(api)
        m.startLive()
        m.stopLive()
        assertNull(api.listener)
    }

    @Test
    fun `a recorded run says so, has no live feed and the same rows`() {
        val api = FakeNetworkApi(newestFirst(3), recorded = true)
        val m = model(api)
        m.refresh()
        m.startLive()
        assertTrue(m.state.recorded)
        assertEquals(0, api.feedOpened)
        assertEquals(3, m.state.items.size)
    }

    @Test
    fun `with a search a flood of live records is read again at most once at a time and not faster than the gap`() {
        // A socket writing ten messages a second with a search on queued a list read per batch behind the one worker: entries, ViewModels and every other call waited minutes.
        val api = FakeNetworkApi(newestFirst(2))
        val later = ArrayList<Pair<Long, () -> Unit>>()
        var now = 10_000L
        val m = NetworkListModel(api, 200, utc, clock = { now }, later = { delay, task -> later += delay to task })
        m.setSearch("status:error")
        m.startLive()
        val before = api.queries.size
        repeat(50) { n -> api.emit(http(100 + n, status = 503)); now += 20 }
        assertEquals(1, later.size, "one read is waiting, the other 49 records only mark it")
        assertTrue(later.single().first in 1..NetworkListModel.REFRESH_GAP_MS, "and not before the gap since the last read: ${later.single().first}")
        later.single().second()
        assertEquals(before + 1, api.queries.size)
        api.emit(http(200, status = 503))
        assertEquals(2, later.size, "after it ran the next record arms the next read")
    }

    @Test
    fun `a read that is waiting comes back to nothing when the list is not followed any more`() {
        val api = FakeNetworkApi(newestFirst(2))
        val later = ArrayList<Pair<Long, () -> Unit>>()
        val m = NetworkListModel(api, 200, utc, later = { delay, task -> later += delay to task })
        m.setSearch("status:error")
        m.startLive()
        api.emit(http(3, status = 503))
        m.stopLive()
        val before = api.queries.size
        later.forEach { it.second() }
        assertEquals(before, api.queries.size)
    }

    @Test
    fun `a list with socket messages counts rows, not requests`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.refresh()
        assertEquals("2 requests", m.state.count)
        m.startLive()
        api.emit(wsMessage(30, "a"))
        assertEquals("3 rows", m.state.count)
        assertEquals("3 rows", m.state.headline)
    }

    @Test
    fun `a batch of ten messages into a list of 3000 rows keeps the cap and the order (the time is printed, not asserted, it varies with the machine)`() {
        val api = FakeNetworkApi(newestFirst(1))
        val m = model(api)
        m.refresh()
        m.startLive()
        api.emit(*(100 until 100 + NetworkListModel.MAX_ROWS).map { wsMessage(it, """{"channel":"ticker","n":$it}""", timeMs = 1_700_001_000_000L + it) }.toTypedArray())
        assertEquals(NetworkListModel.MAX_ROWS, m.state.items.size)
        var worst = 0L
        repeat(20) { round ->
            val batch = (0 until 10).map { wsMessage(10_000 + round * 10 + it, "x", timeMs = 1_700_002_000_000L + round * 10 + it) }
            val t0 = System.nanoTime()
            api.emit(*batch.toTypedArray())
            worst = maxOf(worst, (System.nanoTime() - t0) / 1_000_000)
        }
        println("onFeed of 10 messages into 3000 rows: worst of 20 = $worst ms")
        assertEquals(10_199L, m.state.items.first().id.substringAfter(":").toLong(), "the newest row is on top")
        assertEquals(NetworkListModel.MAX_ROWS, m.state.items.size)
    }
}
