package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.DtaDaemon
import io.yamsergey.dta.daemon.network.ArchiveFixtures
import io.yamsergey.dta.protocol.network.EpochCloseReason
import io.yamsergey.dta.protocol.ops.Catalog
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 076 fix: "Delete history on disk…" removes history on disk only, not the closed epochs of this run's session store. */
class DiskOnlyDeleteTest {
    @TempDir
    lateinit var home: File

    @Test
    fun `deleting with the disk scope leaves the session store's closed epochs`() {
        val d = DtaDaemon.withoutAdb("no adb in this test", home)
        try {
            val s = d.hostStoreForTest()
            val e = s.openEpoch(DeviceIdentity(ArchiveFixtures.DEVICE, "emulator-5554"), ArchiveFixtures.PACKAGE, InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
            ArchiveFixtures.fill(s, 50)
            runBlocking { d.storage.set(true) }
            runBlocking { d.storage.set(false) }
            // The epoch on disk is closed (storage switched); the session now holds a closed epoch of its own.
            val live = s.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)!!
            s.putEntries(live.id, listOf(ArchiveFixtures.entry(0, kotlin.random.Random(1))))
            s.closeEpoch(live.id, 10, EpochCloseReason.CLEARED, 0)
            val onDisk = s.epochs(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, io.yamsergey.dta.protocol.network.ArchiveScope(all = true))
            assertEquals(2, onDisk.size, "one closed epoch in each store")

            val target = DeleteTarget.ClosedBefore(Long.MAX_VALUE, diskOnly = true)
            val would = d.archiveDelete(target, confirm = false).removed
            assertEquals(1, would.epochs, "the preview counts the disk only")
            assertEquals(50, would.entries)
            val done = d.archiveDelete(target, confirm = true).removed
            assertEquals(1, done.epochs)
            val left = s.epochs(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, io.yamsergey.dta.protocol.network.ArchiveScope(all = true))
            assertEquals(listOf(live.id), left.map { it.id }, "the session's closed epoch stays")
            // Without the scope it is as before: everything closed.
            assertEquals(1, d.archiveDelete(DeleteTarget.ClosedBefore(Long.MAX_VALUE), confirm = true).removed.epochs)
            assertTrue(e.id.isNotEmpty())
        } finally {
            d.closeStore()
        }
    }

    @Test
    fun `the catalog names the scope`() {
        val p = Catalog["archive.delete"].params.single { it.name == "store" }
        assertTrue("disk" in p.description)
    }

    private fun totalEntries(s: HistoryStore) = s.listing().devices.flatMap { it.apps }.flatMap { it.installations }.flatMap { it.epochs }.sumOf { it.entries }

    /**
     * D-269 (011 FR-018, 076 FR-005 the other way): a closed disk epoch that a live epoch of the run continues is the live history's. Every way to
     * name it carries it into the session store first, then deletes it from disk with the wipe: the live list is the same, no file under store/
     * holds a byte of it, and the answer says it was moved.
     */
    @Test
    fun `every delete target moves the run's own disk epoch to the session and wipes it from disk`() {
        val seed = "SEED-D269-secret-token"
        for (which in 0 until 6) {
            val dir = File(home, "t$which").also { it.mkdirs() }
            val d = DtaDaemon.withoutAdb("no adb in this test", dir)
            try {
                val s = d.hostStoreForTest()
                val e = s.openEpoch(DeviceIdentity(ArchiveFixtures.DEVICE, "emulator-5554"), ArchiveFixtures.PACKAGE, InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
                ArchiveFixtures.fill(s, 20)
                s.putEntries(e.id, listOf(HttpEntry("r1-1:seed", "r1-1", 99, "okhttp3", method = "GET", url = "https://api.example.test/$seed", state = HttpState.COMPLETE, status = 200)))
                runBlocking { d.storage.set(true) }
                runBlocking { d.storage.set(false) }
                val all = io.yamsergey.dta.protocol.network.ArchiveScope(all = true)
                val diskEpoch = s.epochs(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, all).single { it.closedMs != null }.id
                val installation = s.listing().devices.flatMap { it.apps }.flatMap { it.installations }.first { i -> i.epochs.any { it.id == diskEpoch } }.id
                val target = listOf(
                    DeleteTarget.Epoch(diskEpoch), DeleteTarget.Installation(installation),
                    DeleteTarget.App(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE), DeleteTarget.Package(ArchiveFixtures.PACKAGE),
                    DeleteTarget.ClosedBefore(Long.MAX_VALUE), DeleteTarget.ClosedBefore(Long.MAX_VALUE, diskOnly = true),
                )[which]
                fun scan() = File(dir, "store").walkTopDown().filter { it.isFile }.filter { String(it.readBytes(), Charsets.ISO_8859_1).contains(seed) }.map { it.name }.toList()
                val before = s.entry(diskEpoch, "r1-1:seed")
                assertTrue(before != null && scan().isNotEmpty(), "precondition: the seeded entry is in the disk epoch and in a file under store/")
                val entriesBefore = totalEntries(s)

                val preview = d.archiveDelete(target, confirm = false).removed
                assertEquals(1, preview.epochs, "$target: the preview names the epoch")
                assertEquals(1, preview.movedToSession, "$target: and says it is the run's, carried to the session first")
                assertEquals(scan().isNotEmpty(), true, "a preview deletes nothing")

                val done = d.archiveDelete(target, confirm = true).removed
                assertEquals(1, done.epochs, "$target")
                assertEquals(1, done.movedToSession, "$target")
                assertEquals(emptyList(), scan(), "$target: no file under store/ holds the seed")
                assertEquals(before, s.entry(diskEpoch, "r1-1:seed"), "$target: the live list still answers the entry, from the session")
                assertEquals(entriesBefore, totalEntries(s), "$target: the live history has the same entries")
                assertEquals(false, d.storage.status().onDisk.exists, "$target: nothing is on disk")
                assertEquals(0L, d.storage.status().onDisk.entries)
            } finally {
                d.closeStore()
            }
        }
    }
}
