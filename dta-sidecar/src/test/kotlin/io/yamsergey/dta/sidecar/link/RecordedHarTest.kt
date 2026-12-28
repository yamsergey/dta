package io.yamsergey.dta.sidecar.link

import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.EntryKind
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.NetworkEntry
import io.yamsergey.dta.protocol.network.WsConnectionEntry
import io.yamsergey.dta.protocol.network.WsMessageEntry
import io.yamsergey.dta.protocol.network.WsState
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.sidecar.settings.SidecarSettings
import io.yamsergey.dta.sidecar.ui.network.ShareModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** "HAR of this run" from the files holds the whole run, also the part the list does not index (constitution X). */
class RecordedHarTest {
    @TempDir
    lateinit var dir: File

    private fun http(n: Int) = HttpEntry("r2-1:$n", "r2-1", 1_700_000_000_000L + n, "okhttp3", method = "GET", url = "http://127.0.0.1:8090/n/$n", state = HttpState.COMPLETE, status = 200, durationMs = 1)

    private fun socket(n: Int) = WsConnectionEntry("r2-1:$n", "r2-1", 1_700_000_000_000L + n, "okhttp3", url = "ws://127.0.0.1:8098/ws", state = WsState.CLOSED)

    private fun message(n: Int, socket: Int) = WsMessageEntry(
        "r2-1:$n", "r2-1", 1_700_000_000_000L + n, "okhttp3", connectionId = "r2-1:$socket", direction = Direction.IN, opcode = MessageOpcode.TEXT,
        payload = BodyInfo(BodyPart.MESSAGE, "m$n".length.toLong(), completeness = Completeness.COMPLETE, preview = "m$n"),
    )

    private fun segments(entries: List<NetworkEntry>) {
        val segments = File(dir, "segments").also { it.mkdirs() }
        entries.chunked(10).forEachIndexed { i, chunk ->
            File(segments, "seg-%06d.jsonl".format(i)).writeText(chunk.joinToString("") { "{\"entry\":" + DtaJson.encodeToString(NetworkEntry.serializer(), it) + "}\n" })
        }
    }

    /** A request of an earlier run, ten requests, two sockets with fifteen messages each, and one request written again later. */
    private fun history() {
        val earlier = HttpEntry("r1-1:0", "r1-1", 1_600_000_000_000L, "okhttp3", method = "GET", url = "http://127.0.0.1:8090/old", state = HttpState.COMPLETE, status = 200, durationMs = 1)
        segments(
            listOf<NetworkEntry>(earlier) + (0..9).map(::http) + socket(10) + (11..25).map { message(it, 10) } +
                socket(26) + (27..41).map { message(it, 26) } + http(3).copy(status = 201),
        )
    }

    private fun model() = ShareModel(RecordedNetworkApi { RecordedRun.open(dir, cap = 8)!! }, SidecarSettings(File(dir, "settings.json")).also { it.maskSecretsInShare = false }, "1.0.2-test", File(dir, "cache"))

    @Test
    fun `the HAR of a run larger than the index holds every request and message`() {
        history()
        val har = model().har()
        val entries = Json.parseToJsonElement(har.file.readText()).jsonObject["log"]!!.jsonObject["entries"]!!.jsonArray.map { it.jsonObject }
        assertEquals(12 to 30, har.entries to har.messages, har.summary)
        assertEquals(12, entries.size)
        assertEquals(listOf(15, 15), entries.mapNotNull { it["_webSocketMessages"]?.jsonArray?.size })
        assertEquals("201", entries[3]["response"]!!.jsonObject["status"].toString(), "the latest record of an entry")
        assertEquals(null, har.leftOut)
    }

    @Test
    fun `the HAR row counts every request of a run larger than the index`() {
        history()
        assertEquals(12, model().harSize().requests)
    }

    /** The app left while its run was walked: the files give the rest, and nothing twice. */
    @Test
    fun `a walk the app leaves half way is finished from the files`() {
        history()
        val files = RecordedNetworkApi { RecordedRun.open(dir, cap = 8)!! }
        val live = object : NetworkApi by files {
            override fun walkRun(kinds: List<EntryKind>, each: (NetworkEntry) -> Unit): RunRead {
                (0..3).forEach { each(http(it)) }
                throw NotRunningException(LinkStatus(LinkState.NOT_RUNNING, "gone"))
            }
        }
        val given = ArrayList<String>()
        SwitchingNetworkApi({ true }, live, files).walkRun(listOf(EntryKind.HTTP)) { given += it.id }
        assertEquals((0..9).map { "r2-1:$it" }, given)
    }
}

/** The rules' hit counts of a recorded run are of the whole run too. */
class RecordedRunEntriesTest {
    @TempDir
    lateinit var dir: File

    @Test
    fun `the latest run's entries are all given, past what the list indexes`() {
        val segments = File(dir, "segments").also { it.mkdirs() }
        val entries = (0..29).map { HttpEntry("r2-1:$it", "r2-1", 1_700_000_000_000L + it, "okhttp3", method = "GET", url = "http://127.0.0.1:8090/n/$it", state = HttpState.COMPLETE, status = 200, durationMs = 1) }
        File(segments, "seg-000000.jsonl").writeText(entries.joinToString("") { "{\"entry\":" + DtaJson.encodeToString(NetworkEntry.serializer(), it) + "}\n" })
        assertEquals(entries.map { it.id }, RecordedRun.open(dir, cap = 8)!!.latestRunEntries().map { it.id }.toList())
    }
}
