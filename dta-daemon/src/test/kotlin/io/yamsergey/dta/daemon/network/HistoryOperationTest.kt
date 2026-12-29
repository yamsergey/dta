package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.connection.AppConnection
import io.yamsergey.dta.daemon.store.DeleteTarget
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 066 T024: the per-app picture of the history, and its settings (the operations contract). */
class HistoryOperationTest {
    @TempDir
    lateinit var dir: File

    private val stores = mutableListOf<HostStore>()
    private var now = 100_000L

    @AfterEach
    fun close() = stores.forEach { it.close() }

    private fun store() = HostStore(dir).also { stores += it }

    private fun http(app: FakeJournalApp, n: Int, body: String? = null) =
        HttpEntry("${app.runId}:$n", app.runId, now + n, "okhttp3", method = "GET", url = "https://api/x/$n", state = HttpState.COMPLETE, status = 200,
            responseBody = body?.let { BodyInfo(BodyPart.RESPONSE, it.length.toLong(), completeness = Completeness.COMPLETE) })
            .also { e -> app.record(e); body?.let { app.bodies[e.id to BodyPart.RESPONSE] = it.toByteArray() } }

    @Test
    fun `the device's part and this computer's, per app`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        repeat(6) { http(app, it + 1, body = if (it == 0) "body" else null) }
        val host = HostIndex(store(), DeviceIdentity("dev1", "emulator-5554"), "io.example", clock = { now }) { app }
        host.list(NetworkQuery())
        app.entriesOverride = 4
        val summary = host.history()
        val device = assertNotNull(summary.device)
        assertEquals(4, device.entries)
        assertEquals(10_000L, device.bytes)
        assertEquals(256L shl 20, device.keepBytes)
        assertEquals(3, device.archivedEntries, "one entry still waits for its body")
        assertEquals(now + 6, device.latestMs)
        assertEquals(6L, summary.archive.entries, "the live epoch is on this computer")
        assertEquals(1, summary.archive.installations.size)
        assertEquals(2L, summary.hostOnly)
        assertNull(summary.deviceUnknown)
    }

    @Test
    fun `when the app cannot be reached the device's part is unknown, never zero`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        http(app, 1)
        val s = store()
        HostIndex(s, DeviceIdentity("dev1", "emulator-5554"), "io.example", clock = { now }) { app }.list(NetworkQuery())
        val gone = HostIndex(s, DeviceIdentity("dev1", "emulator-5554"), "io.example", clock = { now }) { error("io.example is not running") }
        val summary = gone.history()
        assertNull(summary.device)
        assertTrue(summary.deviceUnknown!!.contains("not running"), summary.deviceUnknown)
        assertEquals(1L, summary.archive.entries)
    }

    @Test
    fun `a stalled app is not said to be stopped, nor to be started`() = runBlocking<Unit> {
        val s = store()
        for (e in listOf(
            io.yamsergey.dta.daemon.connection.StalledAppException("the app did not answer at ws://x (timeout) — it may be stalled"),
            io.yamsergey.dta.daemon.connection.RequestTimeoutException("journal.read timed out"),
        )) {
            val said = assertNotNull(HostIndex(s, DeviceIdentity("dev1", "emulator-5554"), "io.example", clock = { now }) { throw e }.history().deviceUnknown)
            assertTrue("did not answer" in said && "may be stalled" in said, said)
            assertTrue("start it" !in said && "not running" !in said, said)
        }
    }

    /** A dial to a stalled app takes longer than the quick answer waits, which then said "reading" for ever (seen on the device). */
    @Test
    fun `the quick answer says a stall too, not that the history is being read`() = runBlocking<Unit> {
        val host = HostIndex(store(), DeviceIdentity("dev1", "emulator-5554"), "io.example", clock = { now }) {
            kotlinx.coroutines.delay(HostIndex.HISTORY_WAIT_MS + 300)
            throw io.yamsergey.dta.daemon.connection.StalledAppException("the app did not answer at ws://x")
        }
        val first = assertNotNull(host.history().deviceUnknown)
        assertTrue("has not answered yet" in first && "reading the app's history" !in first, first)
        kotlinx.coroutines.delay(600)
        val next = assertNotNull(host.history().deviceUnknown)
        assertTrue("may be stalled" in next && "reading the app's history" !in next, next)
    }

    /** Seen on the device: the app ran again and was being read, and the quick answer still said it did not answer. */
    @Test
    fun `a stall is not repeated once the app has answered`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        http(app, 1)
        var stalled = true
        var slow = false
        val host = HostIndex(store(), DeviceIdentity("dev1", "emulator-5554"), "io.example", clock = { now }) {
            if (stalled) throw io.yamsergey.dta.daemon.connection.StalledAppException("the app did not answer at ws://x")
            if (slow) kotlinx.coroutines.delay(HostIndex.HISTORY_WAIT_MS + 300)
            app
        }
        assertTrue("may be stalled" in host.history().deviceUnknown!!)
        stalled = false
        host.list(NetworkQuery())
        slow = true
        val said = host.history().deviceUnknown.orEmpty()
        assertTrue("may be stalled" !in said, said)
    }

    @Test
    fun `the timeline's state of a stalled app does not ask to open it again`() = runBlocking<Unit> {
        fun said(error: Exception) = io.yamsergey.dta.daemon.timeline.TimelineService(
            io.yamsergey.dta.daemon.timeline.Timeline("s1"), held = { null }, connect = { throw error }, running = { true },
        ).let { service -> runBlocking { service.refresh() }; service.sources().first().reason.orEmpty() }
        val stalled = said(io.yamsergey.dta.daemon.connection.StalledAppException("the app did not answer"))
        assertTrue("may be stalled" in stalled && "open the app" !in stalled, stalled)
        assertTrue("open the app again if it stopped" in said(io.yamsergey.dta.daemon.connection.ConnectException("not running")))
    }

    /** "No events." of a stopped app reads as "nothing happened": the page says what was not read. */
    @Test
    fun `the timeline of a stopped app says what its answer leaves out`() = runBlocking<Unit> {
        var running = false
        val service = io.yamsergey.dta.daemon.timeline.TimelineService(
            io.yamsergey.dta.daemon.timeline.Timeline("s1"), held = { null }, connect = { throw io.yamsergey.dta.daemon.connection.ConnectException("not running") }, running = { running },
        )
        suspend fun said() = service.page(null, 10, null, emptySet(), emptySet()).notRead.orEmpty()
        val stopped = said()
        assertTrue("the app is not running" in stopped && "was not read" in stopped && "Start the app" in stopped, stopped)
        running = true
        assertEquals("", said(), "a running app out of reach is told by its sources")
    }

    /** D-438: an answer from this computer's copy names its newest entry's time, as the network's does. */
    @Test
    fun `the timeline of a stopped app names the newest entry it holds`() = runBlocking<Unit> {
        val timeline = io.yamsergey.dta.daemon.timeline.Timeline("s1")
        val at = java.time.LocalDateTime.of(2026, 12, 28, 15, 3, 22).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        timeline.ingest(io.yamsergey.dta.protocol.timeline.TimelineRead(epoch = 7, events = listOf(
            io.yamsergey.dta.protocol.timeline.TimelineEvent("7:1", 1, monoMs = 1, wallMs = at, source = io.yamsergey.dta.protocol.timeline.Sources.UI, kind = "ui/x"),
        )))
        val service = io.yamsergey.dta.daemon.timeline.TimelineService(
            timeline, held = { null }, connect = { throw io.yamsergey.dta.daemon.connection.ConnectException("not running") }, running = { false },
        )
        // The end of the process, which this computer notes itself now, is no entry of the app's.
        val said = service.page(null, 10, null, emptySet(), emptySet()).notRead.orEmpty()
        assertTrue("timeline before (newest entry 2026-12-28 15:03:22)." in said, said)
    }

    /** DELTA12 (D-448): a daemon that never read the timeline has none to show, and says why: it is not stored here. */
    @Test
    fun `the timeline of a stopped app a daemon never read says it is not stored on this computer`() = runBlocking<Unit> {
        val service = io.yamsergey.dta.daemon.timeline.TimelineService(
            io.yamsergey.dta.daemon.timeline.Timeline("s1"), held = { null }, connect = { throw io.yamsergey.dta.daemon.connection.ConnectException("not running") }, running = { false },
        )
        val said = service.page(null, 10, null, emptySet(), emptySet()).notRead.orEmpty()
        assertTrue("not stored on this computer" in said && "has read none" in said && "Start the app" in said, said)
        assertTrue("only what this computer read" !in said, said)
    }

    @Test
    fun `an older library is said, not shown as empty`() = runBlocking<Unit> {
        val app = FakeJournalApp().apply { reportsSize = false }
        http(app, 1)
        val summary = HostIndex(store(), DeviceIdentity("dev1", "emulator-5554"), "io.example", clock = { now }) { app }.history()
        assertNull(summary.device)
        assertTrue(summary.deviceUnknown!!.contains("update it"))
    }

    @Test
    fun `settings go to the device and come back as in force`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        val service = NetworkService(connection = { app as AppConnection })
        val set = service.setHistory(keepBytes = 64L shl 20, warnBytes = null)
        assertEquals(64L shl 20, set.keepBytes)
        assertEquals(64L shl 20, app.keep)
        assertEquals(512L shl 20, set.warnBytes)
    }

    @Test
    fun `deleting before a date can be one app's only`() {
        val s = store()
        val device = DeviceIdentity("dev1", "emulator-5554")
        val install = io.yamsergey.dta.daemon.store.InstallationInfo(versionName = "1.0", versionCode = 1, lastUpdateMs = 100, signingSha256 = "aa")
        listOf("io.example", "io.other").forEach { pkg ->
            val epoch = s.openEpoch(device, pkg, install, "j-$pkg", 1_000)
            s.closeEpoch(epoch.id, 2_000, io.yamsergey.dta.protocol.network.EpochCloseReason.CLEARED, 0)
        }
        val preview = s.delete(DeleteTarget.ClosedBefore(5_000, "io.example"), dryRun = true)
        assertEquals(1, preview.epochs)
        assertEquals(2, s.delete(DeleteTarget.ClosedBefore(5_000), dryRun = true).epochs)
    }
}
