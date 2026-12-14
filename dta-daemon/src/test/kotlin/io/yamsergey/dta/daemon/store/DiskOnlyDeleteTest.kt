package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.DtaDaemon
import io.yamsergey.dta.daemon.network.ArchiveFixtures
import io.yamsergey.dta.protocol.network.EpochCloseReason
import io.yamsergey.dta.protocol.ops.Catalog
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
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

    /** D-269 (011 FR-018, 076): what the current run wrote to disk while Keep on disk was on is the live history's, whatever the disk epoch's state; a delete leaves it. */
    @Test
    fun `a delete leaves the disk epoch of the run that is still going`() {
        val d = DtaDaemon.withoutAdb("no adb in this test", home)
        try {
            val s = d.hostStoreForTest()
            s.openEpoch(DeviceIdentity(ArchiveFixtures.DEVICE, "emulator-5554"), ArchiveFixtures.PACKAGE, InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
            ArchiveFixtures.fill(s, 50)
            runBlocking { d.storage.set(true) }
            runBlocking { d.storage.set(false) }
            val all = io.yamsergey.dta.protocol.network.ArchiveScope(all = true)
            val before = s.epochs(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, all)
            assertTrue(s.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE) != null, "the run goes on in the session store")
            val target = DeleteTarget.ClosedBefore(Long.MAX_VALUE, diskOnly = true)
            assertEquals(0, d.archiveDelete(target, confirm = false).removed.epochs, "the preview does not count the run's own epoch")
            assertEquals(0, d.archiveDelete(target, confirm = true).removed.epochs)
            assertEquals(before.map { it.id }, s.epochs(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, all).map { it.id }, "every epoch of the run is still there")
            assertEquals(0, d.archiveDelete(DeleteTarget.ClosedBefore(Long.MAX_VALUE), confirm = true).removed.epochs, "also with no scope: the live history is not deleted")
        } finally {
            d.closeStore()
        }
    }

    /** D-269 (011 FR-018): every way to name the run's own disk epoch is refused the same: it is kept, and the preview and the answer say so. */
    @Test
    fun `no target deletes the disk epoch of the run that is still going, and the answer says it was kept`() {
        val d = DtaDaemon.withoutAdb("no adb in this test", home)
        try {
            val s = d.hostStoreForTest()
            s.openEpoch(DeviceIdentity(ArchiveFixtures.DEVICE, "emulator-5554"), ArchiveFixtures.PACKAGE, InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
            ArchiveFixtures.fill(s, 50)
            runBlocking { d.storage.set(true) }
            runBlocking { d.storage.set(false) }
            val all = io.yamsergey.dta.protocol.network.ArchiveScope(all = true)
            val diskEpoch = s.epochs(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, all).single { it.closedMs != null }.id
            val installation = s.listing().devices.flatMap { it.apps }.flatMap { it.installations }.first { i -> i.epochs.any { it.id == diskEpoch } }.id
            val targets = listOf(
                DeleteTarget.Epoch(diskEpoch), DeleteTarget.Installation(installation),
                DeleteTarget.App(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE), DeleteTarget.Package(ArchiveFixtures.PACKAGE),
                DeleteTarget.ClosedBefore(Long.MAX_VALUE), DeleteTarget.ClosedBefore(Long.MAX_VALUE, diskOnly = true),
            )
            for (t in targets) {
                for (confirm in listOf(false, true)) {
                    val removed = d.archiveDelete(t, confirm).removed
                    assertEquals(0, removed.epochs, "$t confirm=$confirm deleted an epoch of the live run")
                    assertEquals(0, removed.entries, "$t confirm=$confirm")
                    assertEquals(1, removed.keptLive, "$t confirm=$confirm says the epoch was kept")
                }
                assertEquals(true, s.epochs(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, all).any { it.id == diskEpoch }, "$t: the epoch is still there")
            }
        } finally {
            d.closeStore()
        }
    }
}
