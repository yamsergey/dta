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
            // D-269: the run goes on: what it had before the switch is carried into its session epoch, so its list is the same before and after.
            assertEquals(30, current.entries.size, "the default view holds the run's entries from before the switch too: ${current.entries.map { it.id }}")

            val epochs = sw.store.epochs("dev1", "io.example", ArchiveScope(all = true))
            assertEquals(listOf(EpochCloseReason.STORAGE_SWITCHED), epochs.map { it.reason })
            assertEquals(25, sw.diskForTest().entryCount(epochs.single().id), "nothing after the switch was written to disk")
            assertTrue(File(home, "session/dta.db").isFile)
        } finally {
            sw.store.close()
        }
    }

    /**
     * D-269 (011 FR-018, 076 contract): "Delete history on disk" never changes the live list. The run's entries persisted while Keep on disk was on are
     * in its current-run view after Keep on disk is turned off, and still are after the disk is deleted; no byte of them is left in a file under store/.
     */
    @Test
    fun `the run's entries persisted on disk stay in its current list when the disk is deleted, and no byte of them stays under store`() = runBlocking<Unit> {
        val seed = "SEED-D269-token"
        val sw = StorageSwitch.start(home, SessionKey.generate(), keepOnDisk = false, remover = DirRemover { it.deleteRecursively() })
        try {
            val app = FakeJournalApp()
            val host = HostIndex(sw.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            sw.on()
            app.record(HttpEntry("r1-1:1", "r1-1", t++, "okhttp3", method = "POST", url = "https://api.example.test/echo?form=$seed", state = HttpState.COMPLETE, status = 200))
            add(app, 2, 3)
            suspend fun live() = host.list(NetworkQuery()).entries.map { it.id }.sorted()
            val whileOn = live()
            assertEquals(4, whileOn.size, whileOn.toString())
            fun scan() = java.io.File(home, "store").walkTopDown().filter { it.isFile }.filter { String(it.readBytes(), Charsets.ISO_8859_1).contains(seed) }.map { it.name }.toList()
            assertTrue(scan().isNotEmpty(), "precondition: the seed is on disk while Keep on disk is on")

            assertEquals(1, sw.off())
            add(app, 5, 2)
            val before = live()
            assertEquals(6, before.size, "the run's list after turning off: ${before}")
            val whole = host.list(NetworkQuery(archive = true))
            assertEquals(6, whole.entries.size, "the whole history gives each entry once")
            assertEquals(0L, (whole.scope?.outside ?: 0L), "nothing of the run is counted as outside it: ${whole.scope}")

            val removed = sw.store.delete(io.yamsergey.dta.daemon.store.DeleteTarget.ClosedBefore(Long.MAX_VALUE, diskOnly = true), dryRun = false)
            assertEquals(1, removed.epochs)
            assertEquals(before, live(), "the live list is the same after the delete")
            assertEquals(emptyList(), scan(), "no file under store/ holds the seed")
            assertEquals(6, host.list(NetworkQuery(archive = true)).entries.size)
        } finally {
            sw.store.close()
        }
    }

    /** With Keep on disk still on, the run's epoch is open on disk: a delete leaves it, and says so. */
    @Test
    fun `a delete with Keep on disk on leaves the open epoch and says it`() = runBlocking<Unit> {
        val sw = StorageSwitch.start(home, SessionKey.generate(), keepOnDisk = false, remover = DirRemover { it.deleteRecursively() })
        try {
            val app = FakeJournalApp()
            val host = HostIndex(sw.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            sw.on()
            add(app, 1, 4)
            assertEquals(4, host.list(NetworkQuery()).entries.size)
            val target = io.yamsergey.dta.daemon.store.DeleteTarget.ClosedBefore(Long.MAX_VALUE, diskOnly = true)
            assertEquals(1, sw.store.delete(target, dryRun = true).keptLive, "the preview says the open epoch stays")
            val done = sw.store.delete(target, dryRun = false)
            assertEquals(0, done.epochs)
            assertEquals(1, done.keptLive)
            assertEquals(4, host.list(NetworkQuery()).entries.size, "the live list is the same")
        } finally {
            sw.store.close()
        }
    }

    /** D-431: "This computer N entries" counts each record once, with the run's records both on disk and in the session. */
    @Test
    fun `this computer counts each record once after Keep on disk is turned off, also in a daemon started after that`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        fun switch() = StorageSwitch.start(home, SessionKey.generate(), keepOnDisk = false, remover = DirRemover { it.deleteRecursively() })
        val first = switch()
        try {
            val host = HostIndex(first.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            first.on()
            add(app, 1, 20)
            host.list(NetworkQuery())
            first.off()
            add(app, 21, 5)
            host.list(NetworkQuery())
            assertEquals(25L, host.history().archive.entries, "the same daemon")
        } finally {
            first.store.close()
        }
        // The next daemon reads the device into a new session; history on disk stays readable beside it.
        val next = switch()
        try {
            val host = HostIndex(next.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            val whole = host.list(NetworkQuery(archive = true))
            assertEquals(25, whole.entries.size, "each entry listed once: ${whole.entries.map { it.id }}")
            assertEquals(25L, whole.scope!!.entries + (whole.scope!!.outside ?: 0L), "and counted once: ${whole.scope}")
            assertEquals(25L, host.history().archive.entries, "a daemon started after")
        } finally {
            next.store.close()
        }
    }

    /** D-443: the bodies are counted as the entries are, each once, with a run's records both on disk and in the session. */
    @Test
    fun `this computer counts each stored body once after Keep on disk is turned off`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        fun withBody(n: Int) {
            val body = "x".repeat(100)
            val id = "r1-1:$n"
            app.record(HttpEntry(id, "r1-1", t++, "okhttp3", method = "GET", url = "https://api.example.test/$n", state = HttpState.COMPLETE, status = 200,
                responseBody = io.yamsergey.dta.protocol.network.BodyInfo(io.yamsergey.dta.protocol.network.BodyPart.RESPONSE, 100, completeness = io.yamsergey.dta.protocol.network.Completeness.COMPLETE, contentType = "text/plain")))
            app.bodies[id to io.yamsergey.dta.protocol.network.BodyPart.RESPONSE] = body.toByteArray()
        }
        val sw = StorageSwitch.start(home, SessionKey.generate(), keepOnDisk = false, remover = DirRemover { it.deleteRecursively() })
        try {
            val host = HostIndex(sw.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            sw.on()
            (1..20).forEach(::withBody)
            host.list(NetworkQuery())
            host.copyBeforeClear()
            assertEquals(2000L, host.history().archive.bytes, "on disk")
            sw.off()
            (21..25).forEach(::withBody)
            host.list(NetworkQuery())
            host.copyBeforeClear()
            assertEquals(25L, host.history().archive.entries)
            assertEquals(2500L, host.history().archive.bytes, "each body once")
        } finally {
            sw.store.close()
        }
    }

    /**
     * D-444: a daemon that died between moving the history to disk and writing the setting down (or a settings file that is
     * lost) starts with "Keep on disk" off and an epoch on disk still open.
     */
    @Test
    fun `an epoch left open on disk is closed as switched off, and its records are counted once`() = runBlocking<Unit> {
        val app = FakeJournalApp()
        fun switch() = StorageSwitch.start(home, SessionKey.generate(), keepOnDisk = false, remover = DirRemover { it.deleteRecursively() })
        val first = switch()
        try {
            val host = HostIndex(first.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            first.on()
            add(app, 1, 20)
            host.list(NetworkQuery())
        } finally {
            first.store.close()
        }
        val next = switch()
        try {
            val host = HostIndex(next.store, DeviceIdentity("dev1", "emulator-5554"), "io.example") { app }
            assertEquals(20, host.list(NetworkQuery(archive = true)).entries.size)
            val history = host.history().archive
            assertEquals(20L, history.entries, "counted once: ${history.installations.flatMap { it.epochs }}")
            assertEquals(listOf(io.yamsergey.dta.protocol.network.EpochCloseReason.STORAGE_SWITCHED),
                history.installations.flatMap { it.epochs }.filter { it.closedMs != null }.map { it.reason })
        } finally {
            next.store.close()
        }
    }
}
