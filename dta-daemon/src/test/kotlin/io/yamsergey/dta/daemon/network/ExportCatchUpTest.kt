package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.client.DtaScratch
import io.yamsergey.dta.daemon.adb.AppNotRunningException
import io.yamsergey.dta.daemon.connection.AppConnection
import io.yamsergey.dta.daemon.store.DeviceIdentity
import io.yamsergey.dta.daemon.store.HostStore
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkQuery
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An export made while this computer still reads the device's history (just after a daemon start) is not a part of it. */
class ExportCatchUpTest {
    @TempDir
    lateinit var dir: File

    private val stores = mutableListOf<HostStore>()

    @AfterEach
    fun close() = stores.forEach { it.close() }

    private var running = true

    private val app = FakeJournalApp().also { a ->
        repeat(3_000) { a.record(HttpEntry("r1-1:${it + 1}", "r1-1", 1_000L + it, "okhttp3", method = "GET", url = "https://api/x/$it", state = HttpState.COMPLETE, status = 200)) }
    }

    /** A daemon that has just started: it reads the journal in the background, so a query reads one page and answers. */
    private fun host(): HostIndex {
        val connection = { if (running) app as AppConnection else throw AppNotRunningException("io.example is not running") }
        return HostIndex(HostStore(dir.resolve("store")).also { stores += it }, DeviceIdentity("dev1", "emulator-5554"), "io.example") { connection() }.also {
            it.pageSize = 100
            it.catchUpBudgetPages = 5
            it.shortBacklogRecords = 0
            it.readInBackground()
        }
    }

    private fun export(host: HostIndex) = NetworkExport(
        page = { host.list(it) }, entry = { host.entry(it) }, body = { _, _, _ -> null }, version = "test",
        scratch = DtaScratch(dir.resolve("scratch")), catchUp = { host.catchUp(it) },
    )

    @Test
    fun `an export just after a start holds everything the device holds`() = runBlocking {
        val result = export(host()).export(NetworkQuery(), dir.resolve("a.har"))
        assertEquals(3_000, result.entries)
        assertEquals(null, result.recordsNotRead)
    }

    @Test
    fun `an export of the archive just after a start holds it too`() = runBlocking {
        val result = export(host()).export(NetworkQuery(archive = true), dir.resolve("b.har"))
        assertEquals(3_000, result.entries)
    }

    @Test
    fun `an export of a half read history whose app has stopped says how much it lacks`() = runBlocking {
        val host = host()
        host.list(NetworkQuery(limit = 1))
        running = false
        val file = dir.resolve("c.har")
        val result = export(host).export(NetworkQuery(), file)
        assertEquals(100, result.entries)
        assertEquals(2_900L, result.recordsNotRead)
        assertTrue("2900 records" in file.readText(), "the file says it too")
    }
}
