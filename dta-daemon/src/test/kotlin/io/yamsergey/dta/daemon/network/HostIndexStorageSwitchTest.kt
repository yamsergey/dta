package io.yamsergey.dta.daemon.network

import io.yamsergey.dta.daemon.store.DeviceIdentity
import io.yamsergey.dta.daemon.store.DirRemover
import io.yamsergey.dta.daemon.store.SessionKey
import io.yamsergey.dta.protocol.network.ArchiveScope
import io.yamsergey.dta.protocol.network.EpochCloseReason
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.NetworkQuery
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Feature 076: an app's host index keeps reading and writing across "Keep on disk" turned on and off. */
class HostIndexStorageSwitchTest {
    @TempDir
    lateinit var home: File

    private var t = 1L

    private fun add(app: FakeJournalApp, from: Int, n: Int) = repeat(n) {
        app.record(HttpEntry("r1-1:${from + it}", "r1-1", t++, "okhttp3", method = "GET", url = "https://api.example.test/${from + it}", state = HttpState.COMPLETE, status = 200))
    }

    @Test
    fun `the index goes on across both switches, and what it reads after turning off is written to the session`() = runBlocking<Unit> {
        val sw = StorageSwitch.start(home, SessionKey.generate(), keepOnDisk = false, remover = DirRemover { it.deleteRecursively() })
        try {
            val app = FakeJournalApp()
            val host = HostIndex(sw.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            add(app, 1, 20)
            assertEquals(20, host.list(NetworkQuery(archive = true)).entries.size)

            sw.on()
            add(app, 21, 5)
            assertEquals(25, host.list(NetworkQuery(archive = true)).entries.size, "after turning on: read from the app, written to disk")
            val onDisk = sw.store.listing().devices.single().apps.single().installations.single().epochs.single()
            assertEquals(25, onDisk.entries)

            assertEquals(1, sw.off())
            add(app, 26, 5)
            val all = host.list(NetworkQuery(archive = true))
            assertEquals(30, all.entries.size, "the whole history: disk, then session: ${all.entries.map { it.id }}")
            val current = host.list(NetworkQuery())
            assertEquals(5, current.entries.size, "the default view starts with the session's epoch (the boundary of 071)")

            val epochs = sw.store.epochs("dev1", "io.example", ArchiveScope(all = true))
            assertEquals(listOf(EpochCloseReason.STORAGE_SWITCHED), epochs.map { it.reason })
            assertEquals(25, sw.diskForTest().entryCount(epochs.single().id), "nothing after the switch was written to disk")
            assertTrue(File(home, "session/dta.db").isFile)
        } finally {
            sw.store.close()
        }
    }
}
