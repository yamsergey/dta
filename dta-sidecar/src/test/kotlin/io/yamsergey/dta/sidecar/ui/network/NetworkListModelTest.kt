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
    fun `a problem in the line names the word once`() {
        val m = model(FakeNetworkApi(newestFirst(1)))
        m.setSearch("status:")
        assertEquals("status: needs a value", m.state.problem)
    }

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
    fun `a screen made again with a filter the app cannot read keeps the list it had`() {
        val api = FakeNetworkApi(newestFirst(3))
        val before = model(api, pageSize = 2)
        before.refresh()
        before.setSearch("path:/echo")
        assertTrue(before.state.problem != null)
        val after = model(api, pageSize = 2)
        after.restore(before.state.search, before.state.chips, before.listing())
        after.refresh()
        assertEquals(before.state.items.map { it.id }, after.state.items.map { it.id })
        assertTrue(after.state.loaded)
        assertEquals(before.state.problem, after.state.problem)
        assertEquals(before.state.count, after.state.count)
        after.loadMore()
        assertEquals(3, after.state.items.size, "where the next page starts is kept too")
    }

    @Test
    fun `the count says what the device no longer holds`() {
        val api = FakeNetworkApi(newestFirst(3))
        val m = model(api)
        m.refresh()
        assertEquals("3 requests", m.state.count)
        api.evicted = 5
        m.refresh()
        assertEquals("3 requests · 5 older entries evicted", m.state.count)
        api.evicted = 1
        api.archivedOnly = mapOf("mac" to 4, "pc" to 3)
        m.refresh()
        assertEquals("3 requests · 1 older entry evicted · 7 entries kept on your computer only", m.state.count)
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
        assertEquals("status:error host:example.org  oslo", api.lastLine())
    }

    @Test
    fun `chips map to query line words and join the search`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.toggle(NetworkListModel.Chip.ERRORS)
        assertEquals("status:error", api.lastLine())
        m.toggle(NetworkListModel.Chip.SLOW)
        assertEquals("status:error duration:>1s", api.lastLine())
        m.toggle(NetworkListModel.Chip.WEBSOCKET)
        m.toggle(NetworkListModel.Chip.CHANGED)
        assertEquals("status:error duration:>1s kind:ws has:intervention", api.lastLine())
        m.setSearch("oslo")
        assertEquals("status:error duration:>1s kind:ws has:intervention oslo", api.lastLine())
        m.toggle(NetworkListModel.Chip.ERRORS)
        assertEquals("duration:>1s kind:ws has:intervention oslo", api.lastLine())
        assertEquals(setOf(NetworkListModel.Chip.SLOW, NetworkListModel.Chip.WEBSOCKET, NetworkListModel.Chip.CHANGED), m.state.chips)
    }

    @Test
    fun `HTTP shows only requests and takes the place of WebSocket, as the plugin's kind choice does`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals("kind:http", api.lastLine())
        assertEquals(null, m.state.problem)
        m.toggle(NetworkListModel.Chip.WEBSOCKET)
        assertEquals("kind:ws", api.lastLine())
        assertEquals(setOf(NetworkListModel.Chip.WEBSOCKET), m.state.chips)
        m.toggle(NetworkListModel.Chip.ERRORS)
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals("status:error kind:http", api.lastLine())
        assertEquals(setOf(NetworkListModel.Chip.ERRORS, NetworkListModel.Chip.HTTP), m.state.chips)
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals("status:error", api.lastLine())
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
    fun `a line with a problem keeps the list live under the last line that could be read`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.refresh()
        m.startLive()
        m.setSearch("kind:http")
        m.setSearch("kind:http status:banana")
        api.entries = newestFirst(3)
        api.emit(http(3))
        assertEquals(3, m.state.items.size, "the new request joins the list")
        assertEquals("kind:http", api.lastLine())
        assertTrue(m.state.problem!!.contains("status"), "the mark stays: ${m.state.problem}")
    }

    @Test
    fun `a chip still works beside a search that cannot be read`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api)
        m.setSearch("echo")
        m.setSearch("status:banana")
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals("kind:http echo", api.lastLine())
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals("echo", api.lastLine())
        assertTrue(m.state.problem!!.contains("status"), m.state.problem)
    }

    @Test
    fun `the last readable line goes with a screen made again, and more pages are read with it`() {
        val api = FakeNetworkApi(newestFirst(3))
        val before = model(api, pageSize = 2)
        before.setSearch("kind:http")
        before.setSearch("kind:http status:banana")
        val after = model(api, pageSize = 2)
        after.restore(before.state.search, before.state.chips, before.listing())
        after.loadMore()
        assertEquals("kind:http", api.lastLine())
        after.refresh()
        assertEquals("kind:http", api.lastLine())
    }

    @Test
    fun `the top bar counts the whole run whatever the filter`() {
        val api = FakeNetworkApi(newestFirst(5))
        api.keeps = { it.id == "r1:1" }
        val m = model(api)
        m.refresh()
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals(1, m.state.items.size)
        assertEquals("1 shown", m.state.count)
        assertEquals("5 requests", m.state.headline)
        assertEquals("5", m.state.total)
        m.startLive()
        api.entries = newestFirst(6)
        api.emit(http(6))
        assertEquals("6 requests", m.state.headline)
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals("6", m.state.total)
    }

    @Test
    fun `a run longer than a page is counted with a plus, filtered or not`() {
        val api = FakeNetworkApi(newestFirst(3))
        api.keeps = { it.id == "r1:1" }
        val m = model(api, pageSize = 2)
        m.refresh()
        assertEquals("2+", m.state.total)
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals("2+", m.state.total)
        assertEquals("2+ requests", m.state.headline)
    }

    @Test
    fun `not running, the number stands alone before recorded`() {
        val source = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()
        assertTrue("R.string.dta_sidecar_state_not_running, it)" in source)
        assertTrue("?: \"0" !in source, "no number that was not read")
    }

    @Test
    fun `a filtered list is shown before the run is counted for the top bar`() {
        val api = FakeNetworkApi(newestFirst(5))
        api.keeps = { it.id == "r1:1" }
        val m = model(api)
        val seen = ArrayList<Pair<Int, String?>>()
        val asked = ArrayList<String?>()
        m.onChange = { seen += m.state.items.size to m.state.headline; asked += api.queries.last().q }
        m.restore("", setOf(NetworkListModel.Chip.HTTP))
        m.refresh()
        assertEquals("kind:http", asked.first(), "the page of the list is asked first")
        assertEquals(listOf<Pair<Int, String?>>(1 to null, 1 to "5 requests"), seen)
        // Filtering a list already counted keeps its number while the run is counted again.
        m.toggle(NetworkListModel.Chip.HTTP)
        seen.clear()
        m.toggle(NetworkListModel.Chip.HTTP)
        assertEquals(listOf<Pair<Int, String?>>(1 to "5 requests", 1 to "5 requests"), seen)
    }

    @Test
    fun `a row is worked out only when it is drawn`() {
        var made = 0
        val entry = http(1)
        val row = NetworkListModel(FakeNetworkApi()).itemFor(entry).row
        val item = NetworkListModel.Item(entry) { made++; row }
        assertEquals("r1:1", item.id)
        assertEquals(false, item.isMessage)
        assertEquals(0, made, "a page of 200 rows is read without formatting any")
        item.status
        item.path
        assertEquals(1, made)
    }

    @Test
    fun `an exact count grows with what arrives, and the end reached by scrolling makes it exact`() {
        val api = FakeNetworkApi(newestFirst(2))
        val m = model(api, pageSize = 3)
        m.refresh()
        m.startLive()
        api.emit(http(3), http(4))
        assertEquals("4", m.state.total)
        api.emit(http(4, status = 503))
        assertEquals("4", m.state.total, "an update is not a new request")
    }

    @Test
    fun `a lower bound stays what it was read as`() {
        val api = FakeNetworkApi(newestFirst(5))
        val m = model(api, pageSize = 3)
        m.refresh()
        m.startLive()
        assertEquals("3+", m.state.total)
        api.entries = newestFirst(7)
        api.emit(http(6), http(7))
        assertEquals("3+", m.state.total, "live arrivals don't add to it")
        assertEquals("3+ requests", m.state.headline)
        m.loadMore()
        m.loadMore()
        assertEquals("7", m.state.total, "read to the end, it is counted")
    }

    @Test
    fun `no count is told before the first page, or when it could not be read`() {
        val api = FakeNetworkApi(newestFirst(3))
        val m = model(api)
        assertNull(m.state.headline)
        assertNull(m.state.total)
        api.failure = IllegalStateException("busy")
        m.refresh()
        assertNull(m.state.headline, "a failed first read leaves it unknown")
        api.failure = null
        m.refresh()
        assertEquals("3 requests", m.state.headline)
        api.failure = IllegalStateException("busy")
        m.refresh()
        assertEquals("3 requests", m.state.headline, "what was counted stays")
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
        val record = http(3, status = 503)
        api.entries = listOf(record) + api.entries
        api.emit(record)
        assertEquals(listOf(listOf(record.id)), api.amongCalls, "the sidekick decides, over the new record only")
        assertEquals(before, api.queries.size, "the run is not walked again")
    }

    /** D-432: a search held open on a long run costs what the new records cost. */
    @Test
    fun `with a search new records join, leave and change rows without the run being read again`() {
        val api = FakeNetworkApi(newestFirst(3))
        api.keeps = { (it as io.yamsergey.dta.protocol.network.HttpEntry).status == 503 }
        api.entries = listOf(http(3, status = 503), http(2), http(1, status = 503))
        val m = model(api)
        m.setSearch("status:503")
        m.startLive()
        val before = api.queries.size
        val changed = listOf(http(5), http(4, status = 503), http(1))
        api.entries = listOf(http(5), http(4, status = 503), http(3, status = 503), http(2), http(1))
        api.emit(*changed.toTypedArray())
        assertEquals(listOf("r1:4", "r1:3"), m.state.items.map { it.id }, "the new match on top, the row that no longer matches gone")
        assertEquals(before, api.queries.size)
        assertEquals("2 shown", m.countLine)
        assertEquals("5 requests", m.state.headline, "the top bar counts the run, matched or not")
    }

    /** D-432 (observed beside it): the count of the run stays what it was, through a search and after it. */
    @Test
    fun `the run's count stays exact through a search and after it is cleared`() {
        val api = FakeNetworkApi(newestFirst(199)).apply { countsRun = true }
        val m = model(api)
        m.refresh()
        m.startLive()
        val more = (209 downTo 200).map { http(it) }
        api.entries = more + api.entries
        api.emit(*more.toTypedArray())
        assertEquals("209 requests", m.state.headline)
        m.setSearch("status:200")
        assertEquals("209 requests", m.state.headline, "with the search on")
        m.setSearch("")
        assertEquals("209 requests", m.state.headline, "after it is cleared")
    }

    /** D-439 A: the sidecar opened before the app made its first request. */
    @Test
    fun `the run's count stays exact when the screen was opened on an empty run`() {
        val api = FakeNetworkApi().apply { countsRun = true }
        val m = model(api)
        m.refresh()
        m.startLive()
        api.entries = newestFirst(250)
        api.emit(*api.entries.reversed().toTypedArray())
        assertEquals("250 requests", m.state.headline)
        m.setSearch("status:200")
        assertEquals("250 requests", m.state.headline, "with the search on")
        m.setSearch("")
        assertEquals("250 requests", m.state.headline, "after it is cleared")
    }

    /** D-439 B, C: parallel streams overflow the feed, which ends; what it did not bring is still counted. */
    @Test
    fun `the run's count stays exact after the feed ended and was opened again`() {
        val api = FakeNetworkApi(newestFirst(199)).apply { countsRun = true }
        val m = model(api)
        m.refresh()
        m.startLive()
        // 301 requests the feed never brought.
        api.entries = (500 downTo 200).map { http(it) } + api.entries
        api.end("overflow")
        assertEquals("500 requests", m.state.headline)
        m.setSearch("status:200")
        assertEquals("500 requests", m.state.headline, "with the search on")
        m.setSearch("")
        assertEquals("500 requests", m.state.headline, "after it is cleared")
    }

    /** D-432: a typed search says it is being made, as a chip does. */
    @Test
    fun `a typed search says filtering until it is answered`() {
        val m = model(FakeNetworkApi(newestFirst(3)))
        m.refresh()
        val superseded = m.typed("status:2")
        assertEquals("Filtering…", m.countLine)
        val last = m.typed("status:200")
        superseded(false)
        last(true)
        assertEquals("3 shown", m.countLine)
        m.typed("status:")(true)
        assertEquals("3 shown", m.countLine, "a line that cannot be read is answered with its problem")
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
        assertEquals(1, api.amongCalls.size)
        assertEquals(50, api.amongCalls.single().size, "one question for the whole batch")
        assertEquals(before, api.queries.size)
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

    // --- saved filters from the computer (feature 081 FR-014) ---

    private val host = "-host:telemetry.example.test"
    private val health = "-url:/health"
    private fun withSaved(words: List<String>, api: FakeNetworkApi = FakeNetworkApi(newestFirst(3), stored = 412), off: Set<String> = emptySet(), post: (() -> Unit) -> Unit = { it() }): Triple<NetworkListModel, FakeNetworkApi, FakeFiltersApi> {
        val filters = FakeFiltersApi(if (words.isEmpty()) io.yamsergey.dta.protocol.network.SyncedFilters() else io.yamsergey.dta.protocol.network.SyncedFilters(words, 1_000))
        val chips = SavedChips(filters, MemoryOffStore(off))
        return Triple(NetworkListModel(api, 200, utc, post = post, saved = chips), api, filters)
    }

    @Test
    fun `saved filters are applied by default and the query line starts with them`() {
        val (m, api, _) = withSaved(listOf(host, health))
        m.refresh()
        assertEquals("$host $health", api.lastLine())
        assertEquals(listOf(host, health), m.state.saved!!.chips.map { it.word })
    }

    @Test
    fun `they come before the typed search and the quick chips, and a key typed there wins`() {
        val (m, api, _) = withSaved(listOf(host, "status:4xx"))
        m.refresh()
        m.toggle(NetworkListModel.Chip.SLOW)
        m.setSearch("token status:5xx")
        assertEquals("$host duration:>1s token status:5xx", api.lastLine(), "the typed status wins over the saved one")
    }

    @Test
    fun `turning one off asks again without it and asks nothing of the computer`() {
        val (m, api, filters) = withSaved(listOf(host, health))
        m.refresh()
        val reads = filters.reads
        m.toggleSaved(host)
        assertEquals(health, api.lastLine())
        assertEquals("1 saved filter on (1 off on this phone)", m.state.saved!!.summary)
        m.toggleSaved(health)
        assertNull(api.queries.last().q, "none on: nothing is added")
        m.toggleSaved(host)
        assertEquals(host, api.lastLine())
        assertEquals(reads, filters.reads, "a tap reads nothing from the device")
    }

    @Test
    fun `the count line is the plugin's`() {
        val (m, _, _) = withSaved(listOf(host, health))
        m.refresh()
        assertEquals("3 shown · 412 in the history · 2 saved filters on", m.state.count)
        m.toggleSaved(host)
        assertEquals("3 shown · 412 in the history · 1 saved filter on (1 off on this phone)", m.state.count)
    }

    @Test
    fun `without saved filters the count line is as it was`() {
        val (m, _, _) = withSaved(emptyList(), FakeNetworkApi(newestFirst(3)))
        m.refresh()
        assertNull(m.state.saved)
        assertEquals("3 requests", m.state.count)
    }

    @Test
    fun `a sync pushed while the list is open redraws the row and asks again`() {
        val (m, api, filters) = withSaved(listOf(host))
        m.startLive()
        val before = api.queries.size
        filters.sync(listOf(host, health), at = 3_000)
        assertEquals("$host $health", api.lastLine())
        assertTrue(api.queries.size > before)
        assertEquals(3_000L, m.state.saved!!.syncedAtMs)
        m.stopLive()
        assertFalse(filters.listening)
    }

    @Test
    fun `live records are not inserted unfiltered while saved filters are on`() {
        val later = ArrayList<Pair<Long, () -> Unit>>()
        val api = FakeNetworkApi(newestFirst(3))
        val filters = FakeFiltersApi(io.yamsergey.dta.protocol.network.SyncedFilters(listOf(host), 1))
        val m = NetworkListModel(api, 200, utc, later = { d, t -> later += d to t }, saved = SavedChips(filters, MemoryOffStore()))
        m.startLive()
        val reads = api.queries.size
        api.emit(http(9))
        assertEquals(reads, api.queries.size, "not guessed into the list")
        assertEquals(1, later.size, "the list is read again, once")
    }

    @Test
    fun `a saved filter with a problem is not sent`() {
        val (m, api, _) = withSaved(listOf("nosuchkey:1", health))
        m.refresh()
        assertEquals(health, api.lastLine())
        assertEquals("3 shown · 412 in the history · 1 saved filter on (1 not applied)", m.state.count)
    }

    @Test
    fun `a failed read of the synced filters is stated and the list still loads`() {
        val (m, api, filters) = withSaved(listOf(host))
        filters.failure = IllegalStateException("no answer")
        m.refresh()
        assertEquals(3, m.state.items.size)
        assertTrue("no answer" in m.state.savedError.orEmpty(), "${m.state.savedError}")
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
    @Test
    fun `a sync that changes nothing reads nothing and keeps the pages read`() {
        val (m, api, filters) = withSaved(listOf(host), FakeNetworkApi(newestFirst(450)))
        m.startLive()
        m.loadMore()
        val before = api.queries.size
        filters.sync(listOf(host), at = 9_000)
        assertEquals(before, api.queries.size)
        assertEquals(400, m.state.items.size)
        assertEquals(9_000L, m.state.saved!!.syncedAtMs, "the row still says when")
    }

    @Test
    fun `changed filters are asked with as many rows as the list had`() {
        val api = FakeNetworkApi(newestFirst(450))
        api.keeps = { it.id != "r1:449" }
        val (m, _, filters) = withSaved(listOf(), api)
        m.startLive()
        m.loadMore()
        assertEquals(400, m.state.items.size)
        filters.sync(listOf(host))
        assertEquals(400, m.state.items.size)
        assertTrue(m.state.items.none { it.id == "r1:449" })
        assertTrue(m.state.hasMore)
        m.loadMore()
        assertEquals(449, m.state.items.size, "and the next page follows the last one read")
    }

    @Test
    fun `a feed that ended keeps the pages read`() {
        val api = FakeNetworkApi(newestFirst(450))
        val m = model(api)
        m.refresh()
        m.startLive()
        m.loadMore()
        api.end("overflow")
        assertEquals(400, m.state.items.size)
        m.toggle(NetworkListModel.Chip.ERRORS)
        assertEquals(200, m.state.items.size, "a filter the person picks starts from the top")
    }

    @Test
    fun `while the app refuses a feed the list is read again, and the feed is opened when it can be`() {
        // An app reading its history answers lists and refuses a feed: the list stayed as it was first read, "0 requests" with a socket writing.
        val api = FakeNetworkApi(emptyList())
        api.refuseFeed = true
        val later = ArrayList<Pair<Long, () -> Unit>>()
        val m = NetworkListModel(api, 200, utc, later = { d, t -> later += d to t })
        m.refresh()
        m.startLive()
        assertEquals(listOf(NetworkListModel.FEED_RETRY_MS), later.map { it.first })
        api.entries = newestFirst(3)
        later.removeAt(0).second()
        assertEquals(3, m.state.items.size, "what was written meanwhile is shown")
        assertEquals(1, later.size)
        api.refuseFeed = false
        later.removeAt(0).second()
        assertEquals(1, api.feedOpened)
        assertTrue(later.isEmpty())
        api.emit(http(4))
        assertEquals(4, m.state.items.size)
    }

    @Test
    fun `a list no longer followed asks for no feed`() {
        val api = FakeNetworkApi(newestFirst(2))
        api.refuseFeed = true
        val later = ArrayList<Pair<Long, () -> Unit>>()
        val m = NetworkListModel(api, 200, utc, later = { d, t -> later += d to t })
        m.startLive()
        m.stopLive()
        val before = api.queries.size
        later.forEach { it.second() }
        assertEquals(before, api.queries.size)
        assertEquals(0, api.feedOpened)
    }


    @Test
    fun `a chip says it is filtering until the app answered, never a count of rows it did not filter`() {
        val api = FakeNetworkApi(newestFirst(3))
        val m = model(api)
        m.refresh()
        val during = mutableListOf<String>()
        var told = 0
        m.onChange = { told++ }
        api.onList = { during += m.countLine }
        val task = m.choose(NetworkListModel.Chip.HTTP)
        assertEquals("Filtering…", m.countLine, "at once, the worker may be waiting for the app")
        assertEquals(1, told)
        task()
        assertEquals("Filtering…", during.first(), "while the app has not answered")
        assertEquals("3 shown", m.countLine)
        assertTrue(NetworkListModel.Chip.HTTP in m.state.chips)
    }

    @Test
    fun `two chips chosen one after the other are filtering until the second is read`() {
        val api = FakeNetworkApi(newestFirst(3))
        val m = model(api)
        m.refresh()
        val first = m.choose(NetworkListModel.Chip.HTTP)
        val second = m.choose(NetworkListModel.Chip.ERRORS)
        first()
        assertEquals("Filtering…", m.countLine)
        second()
        assertEquals("3 shown", m.countLine)
    }
}
