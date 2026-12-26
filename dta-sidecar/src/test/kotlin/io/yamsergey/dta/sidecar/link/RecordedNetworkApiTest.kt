package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.EntryKind
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkFilter
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.RunScope
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsState
import io.yamsergey.dta.protocol.rpc.DtaJson
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the app recorded answers like the app does (feature 081, FR-004): the same query line, run scope and entry detail, read from the files. */
class RecordedNetworkApiTest {
    @TempDir
    lateinit var dir: File

    private fun http(run: String, n: Int, status: Int? = 200, url: String = "http://127.0.0.1:8090/weather/forecast/oslo?units=metric", method: String = "GET", body: Int = 0) = HttpEntry(
        "$run:$n", run, 1_700_000_000_000L + n * 1000, "okhttp3", method = method, url = url, state = if (status == null) HttpState.PENDING else HttpState.COMPLETE, status = status, durationMs = 20,
        responseBody = if (body > 0) BodyInfo(BodyPart.RESPONSE, body.toLong(), contentType = "text/plain", completeness = Completeness.COMPLETE) else null,
    )

    private fun segment(index: Int, vararg entries: NetworkEntry) {
        val segments = File(dir, "segments").also { it.mkdirs() }
        File(segments, "seg-%06d.jsonl".format(index)).writeText(entries.joinToString("") { "{\"entry\":" + DtaJson.encodeToString(NetworkEntry.serializer(), it) + "}\n" })
    }

    private fun api() = RecordedNetworkApi { RecordedRun.open(dir) }

    private fun query(q: String? = null) = NetworkQuery(filter = NetworkFilter(kinds = listOf(EntryKind.HTTP, EntryKind.WS_CONNECTION), runs = RunScope.CURRENT), limit = 200, q = q)

    @Test
    fun `the list is the last run, newest first, as the app lists it`() {
        segment(0, http("r1", 1), http("r1", 2), http("r2", 1), http("r2", 2, status = 503))
        val page = api().list(query())
        assertEquals(listOf("r2:2", "r2:1"), page.entries.map { it.id }, "the current run is the last one recorded")
        assertEquals(true, api().recorded)
    }

    @Test
    fun `a latest run that recorded nothing is an empty list, not the run before it`() {
        segment(0, http("r100-1", 1), http("r100-1", 2))
        File(dir, "state.json").writeText("""{"journalId":"j1","latestRun":"r200-2"}""")
        val page = api().list(query())
        assertEquals(emptyList(), page.entries.map { it.id })
        assertEquals(2, page.coverage.stored, "the history is still there")
        assertEquals("r100-1:2", api().entry("r100-1:2", null, null).entry.id)
    }

    @Test
    fun `records of a run later than the one the state names are the latest`() {
        segment(0, http("r100-1", 1), http("r300-3", 1))
        File(dir, "state.json").writeText("""{"journalId":"j1","latestRun":"r200-2"}""")
        assertEquals(listOf("r300-3:1"), api().list(query()).entries.map { it.id })
    }

    @Test
    fun `the coverage of a recorded list says what the device no longer holds`() {
        segment(0, http("r1", 3))
        File(dir, "state.json").writeText("""{"journalId":"j1","evicted":4,"archivedOnly":{"mac":7}}""")
        val coverage = api().list(query()).coverage
        assertEquals(4, coverage.evicted)
        assertEquals(mapOf("mac" to 7), coverage.archivedOnly)
    }

    @Test
    fun `status host and method words keep what they say`() {
        segment(0, http("r1", 1), http("r1", 2, status = 404), http("r1", 3, url = "http://127.0.0.1:8090/weather/places"), http("r1", 4, method = "POST"))
        assertEquals(listOf("r1:3", "r1:1"), api().list(query("status:200 host:127.0.0.1 method:GET")).entries.map { it.id })
        assertEquals(listOf("r1:2"), api().list(query("status:4xx")).entries.map { it.id })
        assertEquals(listOf("r1:3"), api().list(query("places")).entries.map { it.id })
        assertEquals(listOf("r1:4"), api().list(query("POST")).entries.map { it.id })
    }

    @Test
    fun `a socket connection is listed with its state`() {
        val ws = WsConnectionEntry("r1:9", "r1", 1_700_000_100_000, "okhttp3-ws", url = "ws://127.0.0.1:8090/live", state = WsState.OPEN, messageCount = 4)
        segment(0, http("r1", 1), ws)
        assertEquals(listOf("r1:9", "r1:1"), api().list(query()).entries.map { it.id })
        assertEquals(listOf("r1:9"), api().list(query("kind:ws-connection")).entries.map { it.id })
    }

    @Test
    fun `an entry and its body come from the files`() {
        segment(0, http("r1", 1, body = 11))
        File(dir, "bodies").mkdirs()
        File(dir, "bodies/r1_1.response").writeText("hello world")
        val api = api()
        assertEquals("r1:1", api.entry("r1:1").entry.id)
        val chunk = api.bodyRange("r1:1", BodyPart.RESPONSE, 6, 100)
        assertEquals(11, chunk.totalBytes)
        assertEquals("world", String(chunk.bytes))
        assertEquals("hello", String(api.bodyRange("r1:1", BodyPart.RESPONSE, 0, 5).bytes))
    }

    @Test
    fun `a body the app did not keep is an error that says so`() {
        segment(0, http("r1", 1, body = 11))
        val e = assertFailsWith<IllegalStateException> { api().bodyRange("r1:1", BodyPart.RESPONSE, 0, 10) }
        assertTrue(e.message!!.contains("not stored"), e.message)
    }

    @Test
    fun `nothing recorded lists nothing and follows nothing`() {
        val api = RecordedNetworkApi { null }
        assertTrue(api.list(query()).entries.isEmpty())
        assertNull(api.openFeed(object : FeedListener {
            override fun onBatch(batch: io.yamsergey.dta.protocol.network.FeedBatch) {}
            override fun onEnded(ended: io.yamsergey.dta.protocol.network.FeedEnded) {}
        }))
    }
}
