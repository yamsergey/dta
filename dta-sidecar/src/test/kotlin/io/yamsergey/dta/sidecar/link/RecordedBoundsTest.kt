package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.EntryKind
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.NetworkFilter
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsState
import io.yamsergey.dta.protocol.rpc.DtaJson
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-409: a recorded history is read in bounded pieces, whatever its size: the :dta process has 192 MB. */
class RecordedBoundsTest {
    @TempDir
    lateinit var dir: File

    private fun http(n: Int) = HttpEntry("r1-1:$n", "r1-1", 1_700_000_000_000L + n, "okhttp3", method = "GET", url = "http://127.0.0.1:8090/n/$n", state = HttpState.COMPLETE, status = 200, durationMs = 1)

    private fun message(n: Int) = WsMessageEntry(
        "r1-1:$n", "r1-1", 1_700_000_000_000L + n, "okhttp3", connectionId = "r1-1:0", direction = Direction.IN, opcode = MessageOpcode.TEXT,
        payload = BodyInfo(BodyPart.MESSAGE, 2, completeness = Completeness.COMPLETE, preview = "m$n"),
    )

    private fun segments(entries: List<NetworkEntry>) {
        val segments = File(dir, "segments").also { it.mkdirs() }
        entries.chunked(1000).forEachIndexed { i, chunk ->
            File(segments, "seg-%06d.jsonl".format(i)).writeText(chunk.joinToString("") { "{\"entry\":" + DtaJson.encodeToString(NetworkEntry.serializer(), it) + "}\n" })
        }
    }

    private fun query(q: String? = null) = NetworkQuery(filter = NetworkFilter(kinds = listOf(EntryKind.HTTP, EntryKind.WS_CONNECTION)), limit = 200, q = q)

    @Test
    fun `a page of a large history decodes its rows only`() {
        segments((1..3000).map(::http))
        val run = RecordedRun.open(dir)!!
        val page = RecordedNetworkApi { run }.list(query())
        assertEquals((3000 downTo 2801).map { "r1-1:$it" }, page.entries.map { it.id })
        assertEquals("r1-1:2801", page.next)
        assertEquals(3000, page.coverage.stored)
        assertTrue(run.decodedEntries <= 205, "decoded ${run.decodedEntries} of 3000 for one page")
    }

    @Test
    fun `the next page starts where the last ended, and an entry is read alone`() {
        segments((1..3000).map(::http))
        val run = RecordedRun.open(dir)!!
        val api = RecordedNetworkApi { run }
        assertEquals("r1-1:2800", api.list(query().copy(before = "r1-1:2801")).entries.first().id)
        assertEquals("r1-1:5", api.entry("r1-1:5", null, null).entry.id)
        assertTrue(run.decodedEntries <= 210, "decoded ${run.decodedEntries}")
    }

    @Test
    fun `history beyond what is indexed is stated, not silently cut`() {
        segments((1..3000).map(::http))
        val page = RecordedNetworkApi { RecordedRun.open(dir, cap = 500)!! }.list(query())
        assertEquals(3000, page.coverage.stored)
        assertEquals(listOf("2500 older entries not read here"), page.coverage.notSearched)
    }

    /** The list states what it left out; what is asked for by its id is still on the device and is read (seen at 200 MB). */
    @Test
    fun `an entry older than the indexed ones is read by its id`() {
        segments((1..3000).map(::http))
        val run = RecordedRun.open(dir, cap = 500)!!
        assertEquals("r1-1:5", RecordedNetworkApi { run }.entry("r1-1:5", null, null).entry.id)
        assertTrue(run.decodedEntries <= 5, "decoded ${run.decodedEntries}")
    }

    @Test
    fun `a socket older and longer than the index still gives every message window`() {
        val socket = WsConnectionEntry("r1-1:0", "r1-1", 1_700_000_000_000L, "okhttp3", url = "http://127.0.0.1:8090/ws", state = WsState.OPEN)
        segments(listOf<NetworkEntry>(socket) + (1..3000).map(::message))
        val run = RecordedRun.open(dir, cap = 500)!!
        val end = RecordedNetworkApi { run }.entry("r1-1:0", "end", 200)
        assertEquals((2801..3000).map { "r1-1:$it" }, end.messages!!.map { it.id })
        assertEquals(2800, end.messagesBefore)
        val middle = RecordedNetworkApi { run }.entry("r1-1:0", "r1-1:1000", 200)
        assertEquals((900..1099).map { "r1-1:$it" }, middle.messages!!.map { it.id })
        assertEquals(899 to 1901, middle.messagesBefore to middle.messagesTruncated)
        assertTrue(run.decodedEntries <= 410, "decoded ${run.decodedEntries}")
    }

    @Test
    fun `a socket's window decodes its own messages only`() {
        val socket = WsConnectionEntry("r1-1:0", "r1-1", 1_700_000_000_000L, "okhttp3", url = "http://127.0.0.1:8090/ws", state = WsState.OPEN)
        segments(listOf<NetworkEntry>(socket) + (1..3000).map(::message))
        val run = RecordedRun.open(dir)!!
        val detail = RecordedNetworkApi { run }.entry("r1-1:0", "end", 200)
        assertEquals((2801..3000).map { "r1-1:$it" }, detail.messages!!.map { it.id })
        assertEquals(2800, detail.messagesBefore)
        assertEquals(null, detail.messagesTruncated)
        assertTrue(run.decodedEntries <= 205, "decoded ${run.decodedEntries}")
        val middle = RecordedNetworkApi { run }.entry("r1-1:0", "r1-1:1000", 200)
        assertEquals("r1-1:900", middle.messages!!.first().id)
        assertEquals(899 to 1901, middle.messagesBefore to middle.messagesTruncated)
    }
}
