package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.adb.AppNotRunningException
import io.yamsergey.dta.daemon.store.DeviceIdentity
import io.yamsergey.dta.daemon.store.HostStore
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkPage
import io.yamsergey.dta.protocol.network.SearchPage
import io.yamsergey.dta.protocol.rpc.DtaJson
import io.yamsergey.dta.protocol.network.NetworkQuery
import io.yamsergey.dta.protocol.network.PatternStop
import io.yamsergey.dta.protocol.network.ProcessRun
import io.yamsergey.dta.protocol.network.RunEnd
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * D-060 (071 edge "The app is not running"): with the app stopped, the current session is the last process run this
 * computer received, answered from its copy, and the answer says that run ended - list, search and a streamed search.
 */
class HostIndexStoppedTest {
    @TempDir
    lateinit var dir: File

    private val stores = mutableListOf<HostStore>()

    @AfterEach
    fun close() = stores.forEach { it.close() }

    private var running = true
    private val app = FakeJournalApp()
    private var clock = 1_000L

    private fun record(n: Int, word: String) {
        val text = "{\"note\":\"$word\"}"
        app.record(HttpEntry("${app.runId}:$n", app.runId, clock++, "okhttp3", method = "GET", url = "https://api.example.test/$word/$n", state = HttpState.COMPLETE, status = 200,
            responseBody = BodyInfo(BodyPart.RESPONSE, text.length.toLong(), completeness = Completeness.COMPLETE, contentType = "application/json", preview = text)))
    }

    private var paused = false
    private var now = 7_000L
    private fun host(store: HostStore) = HostIndex(store, DeviceIdentity("dev1"), "io.example", clock = { now }) {
        if (paused) throw io.yamsergey.dta.daemon.adb.AppPausedException("io.example")
        if (!running) throw AppNotRunningException("io.example is not running on dev1 — launch it first")
        app
    }

    /** Run r1 (1 entry, ended), then r2 (2 entries, the current one) copied here; then the app is force-stopped. */
    private suspend fun stopped(): Pair<HostStore, HostIndex> {
        val store = HostStore(dir).also { stores += it }
        val host = host(store)
        app.runId = "r1"; record(1, "old")
        app.runId = "r2"; record(1, "token"); record(2, "now")
        app.processRuns = listOf(ProcessRun("r2", 2, startedAtMs = 1_100), ProcessRun("r1", 1, startedAtMs = 1_000, endedAtMs = 1_050, ended = RunEnd.PROCESS_ENDED))
        host.list(NetworkQuery())
        running = false
        return store to host
    }

    /** DELTA12: a daemon started after the app stopped serves the bodies this computer holds of its last run. */
    @Test
    fun `a daemon started after the app stopped serves the bodies it holds`() = runBlocking<Unit> {
        val store = HostStore(dir).also { stores += it }
        val bytes = ByteArray(600) { (it % 251).toByte() }
        app.runId = "r2"
        app.record(HttpEntry("r2:1", "r2", clock++, "okhttp3", method = "GET", url = "https://api.example.test/blob", state = HttpState.COMPLETE, status = 200,
            responseBody = BodyInfo(BodyPart.RESPONSE, 600, completeness = Completeness.COMPLETE, contentType = "application/octet-stream", binary = true)))
        app.bodies["r2:1" to BodyPart.RESPONSE] = bytes
        val first = host(store)
        first.list(NetworkQuery())
        first.copyBeforeClear()
        running = false
        val next = host(store)
        assertEquals(bytes.toList(), next.storedBody("r2:1", BodyPart.RESPONSE)?.second?.toList())
        assertEquals(listOf("r2:1"), next.entries(setOf("r2:1")).keys.toList())
    }

    /** DELTA12: an empty body is a fact of the exchange; this computer has all of it, with no file to read. */
    @Test
    fun `an empty body of a stopped app is served, not left out as not running`() = runBlocking<Unit> {
        app.runId = "r2"
        app.record(HttpEntry("r2:1", "r2", clock++, "okhttp3", method = "GET", url = "https://api.example.test/empty", state = HttpState.COMPLETE, status = 204,
            responseBody = BodyInfo(BodyPart.RESPONSE, 0, completeness = Completeness.COMPLETE, contentType = "application/json")))
        val host = host(HostStore(dir).also { stores += it })
        host.list(NetworkQuery())
        running = false
        val body = host.storedBody("r2:1", BodyPart.RESPONSE)
        assertEquals(0, body?.second?.size)
    }

    /** DELTA12: every read of a stopped app says the device was not read, whatever the entry and whichever daemon. */
    @Test
    fun `an HTTP entry of a stopped app says the device was not read, live run and archive`() = runBlocking<Unit> {
        val (store, following) = stopped()
        for (host in listOf(following, host(store))) {
            for (id in listOf("r2:1", "r1:1")) {
                val said = host.entry(id).notRead.orEmpty()
                assertTrue("this computer's copy" in said && "was not read" in said, "$id: $said")
            }
        }
        running = true
        now += 1_000
        assertEquals(null, following.entry("r2:1").notRead, "running: all is read")
        running = false
        assertTrue(following.entry("r2:1").notRead != null, "an app just stopped is said at once: only a failed look is kept")
        running = true
        paused = true
        now += 1_000
        assertTrue("the app is paused" in following.entry("r2:1").notRead.orEmpty())
    }

    /** D-033: saying what was not read must not make entry reads wait on a busy app, nor ask it per entry of an export. */
    @Test
    fun `entry reads ask after the app once a second and do not wait for one that does not answer`() = runBlocking<Unit> {
        val (store, _) = stopped()
        var asked = 0
        val counting = HostIndex(store, DeviceIdentity("dev1"), "io.example", clock = { now }) {
            asked++
            throw AppNotRunningException("io.example is not running on dev1 — launch it first")
        }
        repeat(10) { counting.entry("r1:1") }
        assertEquals(1, asked, "one ask within the second")
        now += 1_000
        counting.entry("r1:1")
        assertEquals(2, asked)
        val silent = HostIndex(store, DeviceIdentity("dev1"), "io.example", clock = { now }) { kotlinx.coroutines.awaitCancellation() }
        val body = kotlinx.coroutines.withTimeoutOrNull(5_000) { silent.notReadNow() ?: "" }
        assertEquals("", body, "an app that does not answer is not said to be stopped, and is not waited for")
    }

    /** DELTA12 (D-446): a body read of a stopped app says what was not read, and one not held here fails as a history not read does. */
    @Test
    fun `a body of a stopped app is answered with the statement, and one not copied says the history was not read`() = runBlocking<Unit> {
        val (_, host) = stopped()
        val service = NetworkService(host = host) { throw AppNotRunningException("io.example is not running on dev1 — launch it first") }
        val held = DtaJson.encodeToString(BodyResult.serializer(), service.body("r2:1", BodyPart.RESPONSE))
        assertTrue("this computer's copy" in held && "was not read" in held, held)
        val missing = runCatching { service.body("r2:99", BodyPart.RESPONSE) }.exceptionOrNull()
        assertTrue(missing is io.yamsergey.dta.daemon.adb.HistoryUnreadException, "$missing")
    }

    /** DELTA13 audit: an explicit archive scope of a paused app with nothing held says paused, not "not running". */
    @Test
    fun `an archive scope of a paused app with nothing held says it is paused`() = runBlocking<Unit> {
        paused = true
        val host = host(HostStore(dir).also { stores += it })
        val scope = host.list(NetworkQuery(archiveScope = io.yamsergey.dta.protocol.network.ArchiveScope(all = true))).scope!!
        assertTrue(scope.deviceNotRead)
        assertTrue(scope.notRead.orEmpty().startsWith("the app is paused (frozen by the system)") && "was not read" in scope.notRead.orEmpty(), "${scope.notRead}")
        paused = false; running = false
        assertEquals(null, host.list(NetworkQuery(archiveScope = io.yamsergey.dta.protocol.network.ArchiveScope(all = true))).scope!!.notRead, "stopped: the words every client has")
    }

    /** 079 US6, FR-008: a paused app answers from the copy as a stopped one does, but its run did not end. */
    @Test
    fun `a list and a search with the app paused answer from the copy and the run is not ended`() = runBlocking<Unit> {
        val (_, host) = stopped()
        running = true
        paused = true
        val page = host.list(NetworkQuery())
        assertEquals(listOf("r2:2", "r2:1"), page.entries.map { it.id })
        assertEquals("r2", page.scope!!.run!!.runId)
        assertEquals(null, page.scope!!.run!!.ended, "paused is not ended")
        assertEquals(null, page.scope!!.run!!.endedMs)
        val found = host.search(NetworkQuery(q = "token"))
        assertEquals(listOf("r2:1"), found.entries.map { it.id })
        assertEquals(null, found.scope!!.run!!.ended)
        // The frozen app is gone later: now the run ends.
        paused = false; running = false
        host.appEnded(9_000)
        assertEquals(RunEnd.PROCESS_ENDED, host.list(NetworkQuery()).scope!!.run!!.ended)
    }

    /** 079 FR-008: an entry read (like a list) on a paused app answers from the copy; an id the copy lacks says the app is paused. */
    @Test
    fun `an entry with the app paused answers from the copy, live run and archive`() = runBlocking<Unit> {
        val (_, host) = stopped()
        running = true
        paused = true
        assertEquals("r2:1", host.entry("r2:1").entry.id)
        assertEquals("r1:1", host.entry("r1:1").entry.id)
        assertFailsWith<io.yamsergey.dta.daemon.adb.AppPausedException> { host.entry("r2:99") }
    }

    /** 071 "The app is not running": an entry read of a stopped app answers from the copy, live run and archive. */
    @Test
    fun `an entry with the app stopped answers from the copy, live run and archive`() = runBlocking<Unit> {
        val (_, host) = stopped()
        assertEquals("r2:1", host.entry("r2:1").entry.id)
        assertEquals("r1:1", host.entry("r1:1").entry.id)
        assertFailsWith<AppNotRunningException> { host.entry("r2:99") }
    }

    /** An entry read on a paused app (hit and miss) leaves the list and search answered from the copy, the run not ended. */
    @Test
    fun `a list after entry reads on a paused app still answers from the copy and the run is not ended`() = runBlocking<Unit> {
        val (_, host) = stopped()
        running = true
        paused = true
        assertEquals("r2:1", host.entry("r2:1").entry.id)
        assertFailsWith<io.yamsergey.dta.daemon.adb.AppPausedException> { host.entry("r2:99") }
        val page = host.list(NetworkQuery())
        assertEquals(listOf("r2:2", "r2:1"), page.entries.map { it.id })
        assertEquals(null, page.scope!!.run!!.ended)
        assertEquals(listOf("r2:1"), host.search(NetworkQuery(q = "token")).entries.map { it.id })
    }

    /** 079 D3: an app paused before this computer ever read it has no copy: an empty list that says what was searched, no error. */
    @Test
    fun `an app paused before it was ever read answers an empty list and an empty search, not an error`() = runBlocking<Unit> {
        paused = true
        val host = host(HostStore(dir).also { stores += it })
        val page = host.list(NetworkQuery())
        assertEquals(emptyList(), page.entries.map { it.id })
        assertEquals(false, page.scope!!.archive)
        assertEquals(0L, page.scope!!.entries)
        assertEquals(null, page.scope!!.run?.ended)
        val found = host.search(NetworkQuery(q = "token"))
        assertEquals(emptyList(), found.entries.map { it.id })
        assertTrue(found.scope != null)
        // Not running (not paused) with nothing copied stays an error.
        paused = false; running = false
        assertFailsWith<AppNotRunningException> { host.list(NetworkQuery()) }
    }

    @Test
    fun `a list with the app stopped answers the last run from the copy and says it ended`() = runBlocking<Unit> {
        val (_, host) = stopped()
        host.appEnded(5_000)
        val page = host.list(NetworkQuery())
        assertEquals(listOf("r2:2", "r2:1"), page.entries.map { it.id })
        val run = page.scope!!.run!!
        assertEquals("r2", run.runId)
        assertEquals(2, run.entries)
        assertEquals(RunEnd.PROCESS_ENDED, run.ended)
        assertEquals(1_002L, run.endedMs, "D-310: the time of the run's last record (r2:2), not the moment the process was seen to go (5000)")
        assertEquals(2, page.scope!!.entries)
    }

    /**
     * D-060 (harness NET-QRY-085): an answer can come before the connection manager says the process ended; the first answer
     * that finds the app gone records the end then, and the later "ended" event does not move it.
     */
    @Test
    fun `the first answer that finds the app gone says when, before the ended event`() = runBlocking<Unit> {
        val (_, host) = stopped()
        val first = host.list(NetworkQuery()).scope!!.run!!
        assertEquals(RunEnd.PROCESS_ENDED, first.ended)
        assertEquals(1_002L, first.endedMs, "D-310: the run's last record, not when this computer found the app gone (7000)")
        now = 9_000L
        host.appEnded(8_500)
        assertEquals(1_002L, host.list(NetworkQuery()).scope!!.run!!.endedMs, "the same after the ended event, whenever the process was seen to go")
    }

    @Test
    fun `a search and a streamed search with the app stopped read the last run`() = runBlocking<Unit> {
        val (_, host) = stopped()
        host.appEnded(5_000)
        val found = host.search(NetworkQuery(q = "token"))
        assertEquals(listOf("r2:1"), found.entries.map { it.id })
        assertEquals(RunEnd.PROCESS_ENDED, found.scope!!.run!!.ended)
        val pass = host.find(NetworkQuery(q = "token"), null)
        assertEquals("r2", pass.scope.run!!.runId)
        assertEquals(1_002L, pass.scope.run!!.endedMs)
        val items = mutableListOf<String>()
        pass.walk(PatternStop.NONE) { items += it.entry.id }
        assertEquals(listOf("r2:1"), items)
    }

    @Test
    fun `a daemon that never saw the app run answers its last run from the copy, ended at an unknown time`() = runBlocking<Unit> {
        val (store, _) = stopped()
        val fresh = host(store)
        val page = fresh.list(NetworkQuery())
        assertEquals(listOf("r2:2", "r2:1"), page.entries.map { it.id })
        assertEquals("r2", page.scope!!.run!!.runId)
        assertEquals(RunEnd.PROCESS_ENDED, page.scope!!.run!!.ended)
    }

    @Test
    fun `with nothing copied the stopped app is still said not running`() = runBlocking<Unit> {
        val store = HostStore(dir).also { stores += it }
        running = false
        assertFailsWith<AppNotRunningException> { host(store).list(NetworkQuery()) }
    }

    /**
     * D-296 (071 edge "No run received yet": "The list is empty and says why; with the switch on, the archive shows"): the app is not running
     * and this computer holds nothing of it. The archive switch answers from the store: an empty list that says what it read, not an error.
     */
    @Test
    fun `with the archive switch on, an app that is not running and has no history answers an empty archive, not not running`() = runBlocking<Unit> {
        running = false
        val host = host(HostStore(dir).also { stores += it })
        val page = host.list(NetworkQuery(archive = true))
        assertEquals(emptyList(), page.entries.map { it.id })
        assertEquals("all", page.scope!!.explicit, "the scope read is the whole archive")
        val found = host.search(NetworkQuery(archive = true, q = "token"))
        assertEquals(emptyList(), found.entries.map { it.id })
        assertEquals("all", found.scope!!.explicit)
        // Without the switch the app's current run is asked for, and the app is not running: that stays said.
        assertFailsWith<AppNotRunningException> { host.list(NetworkQuery()) }
    }

    /** A fresh daemon beside a stopped app has read none of its history: "No entries" alone would say there is none. */
    @Test
    fun `an empty archive of a stopped app says the device's history was not read`() = runBlocking<Unit> {
        running = false
        val host = host(HostStore(dir).also { stores += it })
        val listed = DtaJson.encodeToString(NetworkPage.serializer(), host.list(NetworkQuery(archive = true)))
        assertTrue("\"deviceNotRead\":true" in listed, listed)
        val found = DtaJson.encodeToString(SearchPage.serializer(), host.search(NetworkQuery(archive = true, q = "token")))
        assertTrue("\"deviceNotRead\":true" in found, found)
    }

    /** The CLI and MCP search as a stream: it answers a stopped app's empty archive as the list does, not with "not running". */
    @Test
    fun `a streamed search of a stopped app's empty archive answers as the list does`() = runBlocking<Unit> {
        running = false
        val host = host(HostStore(dir).also { stores += it })
        val answered = runCatching { host.find(NetworkQuery(archive = true, q = "token"), null) }
        assertEquals(null, answered.exceptionOrNull()?.message, "no failure: the archive is read, as for a list")
        val pass = answered.getOrThrow()
        assertEquals("all", pass.scope.explicit)
        assertTrue(pass.scope.deviceNotRead)
        val items = mutableListOf<String>()
        pass.walk(PatternStop.NONE) { items += it.entry.id }
        assertEquals(emptyList(), items)
    }

    /**
     * The app went on recording after this computer last read it, then stopped: the copy answers, and every answer says that it is
     * the copy, that the newer history on the device was not read, and how to read it.
     */
    @Test
    fun `answers from the copy of a stopped app say so and that the device's newer history was not read`() = runBlocking<Unit> {
        val (_, host) = stopped()
        val listed = DtaJson.encodeToString(NetworkPage.serializer(), host.list(NetworkQuery()))
        val searched = DtaJson.encodeToString(SearchPage.serializer(), host.search(NetworkQuery(q = "token")))
        val streamed = DtaJson.encodeToString(io.yamsergey.dta.protocol.network.HistoryScope.serializer(), host.find(NetworkQuery(q = "token"), null).scope)
        val kept = DtaJson.encodeToString(NetworkPage.serializer(), host.list(NetworkQuery(archive = true)))
        for (answer in listOf(listed, searched, streamed, kept)) {
            assertTrue("\"deviceNotRead\":true" in answer, answer)
            assertTrue("this computer's copy" in answer && "was not read" in answer && "Start the app" in answer, answer)
        }
        running = true
        assertTrue("deviceNotRead" !in DtaJson.encodeToString(NetworkPage.serializer(), host.list(NetworkQuery())), "running again: all is read")
        paused = true
        val frozen = DtaJson.encodeToString(NetworkPage.serializer(), host.list(NetworkQuery()))
        assertTrue("the app is paused" in frozen && "this computer's copy" in frozen && "Open the app" in frozen, frozen)
    }

    /** A socket still open when last read may have more messages on the device than the copy has. */
    @Test
    fun `a socket read from the copy of a stopped app says the device was not read`() = runBlocking<Unit> {
        app.runId = "r1"
        app.record(io.yamsergey.dta.protocol.network.WsConnectionEntry("r1:1", "r1", clock++, "okhttp3-ws", url = "wss://api.example.test/live", state = io.yamsergey.dta.protocol.network.WsState.OPEN))
        record(2, "now")
        app.processRuns = listOf(ProcessRun("r1", 2, startedAtMs = 1_000))
        val host = host(HostStore(dir).also { stores += it })
        host.list(NetworkQuery())
        fun read() = runBlocking { DtaJson.encodeToString(io.yamsergey.dta.protocol.network.NetworkEntryDetail.serializer(), host.entry("r1:1")) }
        assertTrue("notRead" !in read(), "running: all is read")
        running = false
        val answer = read()
        assertTrue("this computer's copy" in answer && "was not read" in answer, answer)
    }

    /** DELTA11: the daemon that followed the app still has its feed's subscription when the app is stopped. */
    @Test
    fun `a socket of a stopped app says the device was not read, also to the daemon that was following it`() = runBlocking<Unit> {
        app.runId = "r1"
        app.record(io.yamsergey.dta.protocol.network.WsConnectionEntry("r1:1", "r1", clock++, "okhttp3-ws", url = "wss://api.example.test/live", state = io.yamsergey.dta.protocol.network.WsState.OPEN))
        record(2, "now")
        app.processRuns = listOf(ProcessRun("r1", 2, startedAtMs = 1_000))
        val host = host(HostStore(dir).also { stores += it })
        host.list(NetworkQuery())
        assertTrue(host.openFeed()?.subscription != null && host.feedLive, "following")
        fun read(id: String) = runBlocking { DtaJson.encodeToString(io.yamsergey.dta.protocol.network.NetworkEntryDetail.serializer(), host.entry(id)) }
        assertTrue("notRead" !in read("r1:1"), "running: all is read")
        running = false
        val answer = read("r1:1")
        assertTrue("this computer's copy" in answer && "newest entry" in answer && "was not read" in answer, answer)
        assertTrue("was not read" in read("r1:2"), "an HTTP entry too: every read of a stopped app says it")
        running = true; paused = true
        now += 1_000
        val frozen = read("r1:1")
        assertTrue("the app is paused" in frozen, frozen)
    }

    /** As a list: `--archive` with no run of a stopped app here has nothing to read on the device, and does not fail. */
    @Test
    fun `reading up before an export of a stopped app's archive does not fail`() = runBlocking<Unit> {
        running = false
        val host = host(HostStore(dir).also { stores += it })
        val answered = runCatching { host.catchUp(NetworkQuery(archive = true)) }
        assertEquals(null, answered.exceptionOrNull()?.message)
    }

    /**
     * D-310 (071 data-model: `ScopeRun.endedMs` is the time of the run's last record, on both sides): the value while the app is stopped is the one
     * the app gives after it starts again, also when the process died long after its last record; a run with no record has no end time.
     */
    @Test
    fun `the end of a run is its last record's time while the app is stopped and after it starts again`() = runBlocking<Unit> {
        val (_, host) = stopped()
        host.appEnded(60_000)        // the process was seen to go a minute after the last record
        now = 61_000L
        val whileStopped = host.list(NetworkQuery()).scope!!.run!!
        assertEquals(1_002L, whileStopped.endedMs)
        // The app starts again: a new run; the app's own account of r2 ends at its last record (what NetworkStore keeps).
        running = true
        app.runId = "r3"; record(1, "again")
        app.processRuns = listOf(
            ProcessRun("r3", 3, startedAtMs = 62_000),
            ProcessRun("r2", 2, startedAtMs = 1_100, endedAtMs = 1_002, ended = RunEnd.PROCESS_ENDED),
            ProcessRun("r1", 1, startedAtMs = 1_000, endedAtMs = 1_050, ended = RunEnd.PROCESS_ENDED),
        )
        val after = host.list(NetworkQuery()).scope!!.previous!!
        assertEquals("r2", after.runId)
        assertEquals(whileStopped.endedMs, after.endedMs, "the same end before and after the start")
        assertEquals(whileStopped.ended, after.ended)
    }

    @Test
    fun `a run with no record has no end time while stopped`() = runBlocking<Unit> {
        val store = HostStore(dir).also { stores += it }
        val host = host(store)
        app.runId = "r1"; record(1, "old")
        app.runId = "r2"
        app.processRuns = listOf(ProcessRun("r2", 2, startedAtMs = 1_100), ProcessRun("r1", 1, startedAtMs = 1_000, endedAtMs = 1_000, ended = RunEnd.PROCESS_ENDED))
        host.list(NetworkQuery())
        running = false
        host.appEnded(9_000)
        val run = host.list(NetworkQuery()).scope!!.run!!
        assertEquals("r2", run.runId)
        assertEquals(RunEnd.PROCESS_ENDED, run.ended)
        assertEquals(null, run.endedMs, "no record, no last record's time (the process was seen to go at 9000, which is not a record)")
    }

    /** D-310 review: the end is read again when this computer's copy of the run changed (a record copied after the first answer), also for a run that had none. */
    @Test
    fun `a record copied after the first answer moves the end, also of a run that had none`() = runBlocking<Unit> {
        val (store, host) = stopped()
        host.appEnded(9_000)
        assertEquals(1_002L, host.list(NetworkQuery()).scope!!.run!!.endedMs)
        val epoch = store.liveEpoch(DeviceIdentity("dev1").key, "io.example")!!.id
        store.putEntries(epoch, listOf(HttpEntry("r2:3", "r2", 1_500, "okhttp3", method = "GET", url = "https://api.example.test/late/3", state = HttpState.COMPLETE, status = 200)))
        assertEquals(1_500L, host.list(NetworkQuery()).scope!!.run!!.endedMs, "a late record moves the end")
    }

    @Test
    fun `a run with no record has no end until a record is copied, and then has it`() = runBlocking<Unit> {
        val store = HostStore(dir).also { stores += it }
        val host = host(store)
        app.runId = "r1"; record(1, "old")
        app.runId = "r2"
        app.processRuns = listOf(ProcessRun("r2", 2, startedAtMs = 1_100), ProcessRun("r1", 1, startedAtMs = 1_000, endedAtMs = 1_000, ended = RunEnd.PROCESS_ENDED))
        host.list(NetworkQuery())
        running = false
        host.appEnded(9_000)
        assertEquals(null, host.list(NetworkQuery()).scope!!.run!!.endedMs)
        assertEquals(null, host.list(NetworkQuery()).scope!!.run!!.endedMs, "asked again: still none")
        val epoch = store.liveEpoch(DeviceIdentity("dev1").key, "io.example")!!.id
        store.putEntries(epoch, listOf(HttpEntry("r2:1", "r2", 2_000, "okhttp3", method = "GET", url = "https://api.example.test/late/1", state = HttpState.COMPLETE, status = 200)))
        assertEquals(2_000L, host.list(NetworkQuery()).scope!!.run!!.endedMs, "a record copied later gives the run its end")
    }

    private fun all() = NetworkQuery(archiveScope = io.yamsergey.dta.protocol.network.ArchiveScope(all = true))

    /** `--archive-scope all` reads the archived histories only: beside a stopped app a bare "No entries." would say there is nothing. */
    @Test
    fun `the whole archive of a stopped app says the device was not read, with and without a copy`() = runBlocking<Unit> {
        val bare = HostStore(java.io.File(dir, "bare")).also { stores += it }
        running = false
        assertTrue(host(bare).list(all()).scope!!.deviceNotRead, "no copy, list")
        assertTrue(host(bare).search(all().copy(q = "token")).scope!!.deviceNotRead, "no copy, search")
        assertTrue(host(bare).find(all().copy(q = "token"), null).scope.deviceNotRead, "no copy, streamed search")
        running = true
        val (_, host) = stopped()
        for (scope in listOf(host.list(all()).scope!!, host.search(all().copy(q = "token")).scope!!, host.find(all().copy(q = "token"), null).scope)) {
            assertTrue(scope.deviceNotRead, "with a copy: $scope")
            assertTrue("--archive" in scope.notRead.orEmpty(), "where the copy is listed: $scope")
        }
        running = true
        assertEquals(false, host.list(all()).scope!!.deviceNotRead, "a running app: nothing to say")
    }

    /** With nothing to answer from, the refusal of every history read says the same: the recorded history was not read. */
    @Test
    fun `with nothing copied every refusal of a stopped app says its recorded history was not read`() = runBlocking<Unit> {
        running = false
        val host = host(HostStore(dir).also { stores += it })
        val asks: Map<String, suspend () -> Any?> = mapOf(
            "list" to { host.list(NetworkQuery()) },
            "search" to { host.search(NetworkQuery(q = "token")) },
            "streamed search" to { host.find(NetworkQuery(q = "token"), null) },
            "entry" to { host.entry("r1:1") },
            "export" to { host.catchUp(NetworkQuery()) },
        )
        for ((name, ask) in asks) {
            val said = runCatching { ask() }.exceptionOrNull()
            assertTrue(said is AppNotRunningException, "$name: $said")
            assertTrue("was not read" in said.message.orEmpty() && "DTA on the device" in said.message.orEmpty(), "$name: ${said.message}")
        }
    }
}
