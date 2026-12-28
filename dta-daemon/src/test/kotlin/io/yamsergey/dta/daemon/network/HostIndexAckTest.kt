package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.store.DeviceIdentity
import io.yamsergey.dta.daemon.store.HostStore
import io.yamsergey.dta.protocol.network.BodyInfo
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.Completeness
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkQuery
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertNotEquals
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 066 T017: this computer tells the device what it has archived (research R1, R5, R11). */
class HostIndexAckTest {
    @TempDir
    lateinit var dir: File

    private val stores = mutableListOf<HostStore>()
    private var now = 100_000L

    @AfterEach
    fun close() = stores.forEach { it.close() }

    private fun store() = HostStore(dir).also { stores += it }

    private fun index(app: FakeJournalApp, store: HostStore = store()) =
        HostIndex(store, DeviceIdentity("dev1", "emulator-5554"), "io.example", clock = { now }) { app }

    private fun http(app: FakeJournalApp, n: Int, body: String? = null, state: HttpState = HttpState.COMPLETE) =
        HttpEntry("${app.runId}:$n", app.runId, now + n, "okhttp3", method = "GET", url = "https://api/x/$n", state = state, status = 200,
            responseBody = body?.let { BodyInfo(BodyPart.RESPONSE, it.length.toLong(), completeness = Completeness.COMPLETE) })
            .also { e -> app.record(e); body?.let { app.bodies[e.id to BodyPart.RESPONSE] = it.toByteArray() } }

    @Test
    fun `after a complete catch-up the device is told the cursor, and which entries wait for their bodies`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        repeat(5) { http(app, it + 1, body = if (it % 2 == 0) "body-$it" else null) }
        val s = store()
        val host = index(app, s)
        host.list(NetworkQuery())
        val ack = app.acks.single()
        assertEquals("j1", ack.journalId)
        assertEquals(s.hostId, ack.hostId)
        assertEquals("0:5", ack.through)
        assertEquals(listOf("r1-1:1", "r1-1:3", "r1-1:5"), ack.keep, "bodies not copied yet hold their entries")
        assertNull(host.list(NetworkQuery()).coverage.archiveHeld)
    }

    @Test
    fun `at most one acknowledgement every 10 s, and one after bodies were copied`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        repeat(3) { http(app, it + 1, body = "b$it") }
        val host = index(app)
        host.list(NetworkQuery())
        host.list(NetworkQuery())
        assertEquals(1, app.acks.size)
        now += 10_000
        host.list(NetworkQuery())
        assertEquals(2, app.acks.size)
        CopyWorker(host, sleep = {}).runOnce()
        assertEquals(3, app.acks.size)
        assertTrue(app.acks.last().keep.isEmpty(), "every body is here now")
    }

    @Test
    fun `no acknowledgement while the copy is far behind, and the answer says so`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        repeat(HostIndex.MAX_KEEP + 1) { http(app, it + 1, body = "b") }
        val host = index(app)
        assertEquals("copy-behind", host.list(NetworkQuery()).coverage.archiveHeld)
        assertTrue(app.acks.isEmpty())
    }

    @Test
    fun `entries kept here only, and those another computer took`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        repeat(6) { http(app, it + 1) }
        val s = store()
        val host = index(app, s)
        host.list(NetworkQuery())
        app.entriesOverride = 2
        app.archivedOnly = mapOf(s.hostId to 4, "another" to 3)
        val coverage = host.list(NetworkQuery()).coverage
        assertEquals(4L, coverage.hostOnly)
        assertEquals(3, coverage.archivedByOther)
        assertEquals(6, host.list(NetworkQuery()).entries.size, "every entry is still listed")
    }

    /** D-421: a session's history goes with its daemon; what that daemon archived was not another computer's. */
    @Test
    fun `every DTA run of this computer is one computer to the device`() {
        val first = HostStore(java.io.File(dir, "session"), home = dir).also { stores += it }
        val firstId = first.hostId
        first.close()
        java.io.File(dir, "session").deleteRecursively()
        val s = HostStore(java.io.File(dir, "session"), home = dir).also { stores += it }
        assertEquals(firstId, s.hostId, "a new session is not a new computer: the device counts what it removed by this id")
    }

    @Test
    fun `entries an earlier DTA run archived and this one does not hold are said to be an earlier run's`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        repeat(6) { http(app, it + 1) }
        val s = store()
        val host = index(app, s)
        host.list(NetworkQuery())
        app.entriesOverride = 2
        app.archivedOnly = mapOf(s.hostId to 10, "another" to 3)
        val coverage = host.list(NetworkQuery()).coverage
        assertEquals(4L, coverage.hostOnly)
        assertEquals(6, coverage.archivedByEarlierRun, "4 of the 10 are held here and are said as such, once")
        assertEquals(3, coverage.archivedByOther)
    }

    @Test
    fun `entries held here are not also said to be elsewhere, whoever the device counted them for`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        repeat(6) { http(app, it + 1) }
        val s = store()
        val host = index(app, s)
        host.list(NetworkQuery())
        app.entriesOverride = 2
        app.archivedOnly = mapOf("other" to 7)
        val coverage = host.list(NetworkQuery()).coverage
        assertEquals(4L, coverage.hostOnly)
        assertEquals(3, coverage.archivedByOther, "4 of the 7 are on this computer")
        assertNull(coverage.archivedByEarlierRun)
    }

    @Test
    fun `lines the device removed after this computer archived them are not a rollback`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        repeat(6) { http(app, it + 1) }
        val s = store()
        val host = index(app, s)
        host.list(NetworkQuery())
        // The device removed everything archived: those lines read as nothing now.
        app.cutLines += 0 until 6
        app.archivedOnly = mapOf(s.hostId to 6)
        app.archivedThrough = "0:6"
        app.entriesOverride = 1
        http(app, 7)
        val page = host.list(NetworkQuery())
        assertEquals(7, page.entries.size, "the live history goes on: ${page.entries.map { it.id }}")
        assertNull(page.coverage.archivedEpochs, "no epoch was closed as rolled back")
        assertEquals(6L, page.coverage.hostOnly)
    }
}
