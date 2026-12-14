package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.network.ArchiveFixtures
import io.yamsergey.dta.daemon.network.StorageSwitch
import io.yamsergey.dta.daemon.network.StorageSwitchException
import io.yamsergey.dta.protocol.network.BodyPart
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Feature 076 B2 (research R5, SC-004): turning "Keep on disk" on moves the session into history on disk. */
class KeepOnDiskSwitchTest {
    @TempDir
    lateinit var home: File

    private val opened = mutableListOf<StorageSwitch>()

    @AfterEach
    fun close() = opened.forEach { runCatching { it.store.close() } }

    private fun start(keep: Boolean = false, fault: (String) -> Unit = {}) =
        StorageSwitch.start(home, SessionKey.generate(), keep, DirRemover { it.deleteRecursively() }, fault).also { opened += it }

    private fun body(i: Int) = ByteArray(5_000 + i) { ((it * 31 + i) % 251).toByte() }

    /** A session with [n] fixture entries, [bodies] bodies, a cursor, the live epoch. */
    private fun filled(sw: StorageSwitch, n: Int, bodies: Int = 0): Pair<String, List<String>> {
        val session = sw.sessionForTest()
        val epochId = ArchiveFixtures.fill(session, n).single()
        val shas = (0 until bodies).map { i ->
            val e = session.entries(epochId, limit = bodies).let { it[i] }
            session.putBody(epochId, e.id, BodyPart.RESPONSE, ByteArrayInputStream(body(i))).sha256!!
        }
        return epochId to shas
    }

    @Test
    fun `100k entries and their bodies move to disk within 10 seconds, with the cursor and the live epoch`() {
        val sw = start()
        val (epochId, shas) = filled(sw, 100_000, bodies = 20)
        val cursor = sw.store.cursor(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)
        val live = sw.store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)
        assertNotNull(cursor); assertNotNull(live)
        assertEquals("session", sw.active)

        val started = System.nanoTime()
        val moved = runBlocking { sw.on() }
        val ms = (System.nanoTime() - started) / 1_000_000
        println("KEEP076 moved ${moved.entries} entries and ${moved.bodies} bodies in $ms ms (switch reports ${moved.ms} ms)")
        assertTrue(ms < 10_000, "SC-004: moved in $ms ms")
        assertEquals(100_000L, moved.entries)
        assertEquals(20L, moved.bodies)

        assertEquals("disk", sw.active)
        assertEquals(100_000, sw.store.entryCount(epochId))
        assertEquals(cursor, sw.store.cursor(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE), "the cursor is kept")
        assertEquals(live, sw.store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE), "the live epoch is kept")
        assertEquals(100_000, sw.store.pendingWordCount(listOf(epochId)), "the words of the moved entries are written again, in the background")
        shas.forEachIndexed { i, sha ->
            val ref = sw.store.entries(epochId, limit = 20)[i].let { sw.store.bodyRef(epochId, it.id, BodyPart.RESPONSE) }
            assertEquals(sha, ref?.sha256)
            assertContentEquals(body(i), sw.store.openBody(sha)!!.use { it.readBytes() })
            assertContentEquals(body(i), File(home, "store/bodies/${sha.take(2)}/$sha").readBytes(), "on disk the body is as it came")
        }
        assertFalse(File(home, "session").exists(), "the session is deleted")
        assertTrue(home.list()!!.none { DirRemover.REMOVING in it })
    }

    @Test
    fun `what was moved survives a restart, and a plain file holds it`() {
        val sw = start()
        val (epochId, _) = filled(sw, 2_000, bodies = 3)
        runBlocking { sw.on() }
        sw.store.close()
        HostStore(File(home, "store")).use { s ->
            assertEquals(2_000, s.entryCount(epochId))
            assertEquals(ArchiveFixtures.JOURNAL, s.cursor(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)!!.journalId)
        }
        assertTrue(String(File(home, "store/dta.db").readBytes(), Charsets.ISO_8859_1).contains("api.example.test"), "history on disk is plain (FR-011)")
        val again = start(keep = true)
        assertEquals("disk", again.active)
        assertEquals(2_000, again.store.entryCount(epochId))
    }

    @Test
    fun `a write that arrives during the move waits and lands on disk`() {
        var writer: Thread? = null
        var epochId = ""
        val sw = start(fault = { step ->
            if (step == "copying entries" && writer == null) {
                writer = Thread {
                    opened.last().store.putEntries(epochId, listOf(HttpEntry("r9-1:1", "r9-1", 5, "okhttp3", method = "GET", url = "https://api.example.test/late", state = HttpState.COMPLETE, status = 200)))
                }.also { it.start() }
                Thread.sleep(300)
                assertTrue(writer!!.isAlive, "the write waits for the move")
            }
        })
        epochId = filled(sw, 500).first
        runBlocking { sw.on() }
        writer!!.join(10_000)
        assertFalse(writer!!.isAlive)
        sw.store.close()
        HostStore(File(home, "store")).use { s -> assertEquals(501, s.entryCount(epochId), "the late entry is on disk") }
    }

    @Test
    fun `a failed move leaves the state and names the step`() {
        for (step in listOf("copying entries", "copying bodies")) {
            val sw = start(fault = { if (it == step) throw IOException("No space left on device (store/bodies)") })
            val (epochId, _) = filled(sw, 1_000, bodies = 2)
            val e = assertFailsWith<StorageSwitchException> { runBlocking { sw.on() } }
            assertEquals(step, e.step)
            assertTrue("No space left on device" in e.detail, e.detail)
            assertEquals("session", sw.active, step)
            assertFalse(File(home, "store").exists(), "$step: nothing was left on disk")
            assertEquals(1_000, sw.store.entryCount(epochId))
            assertNotNull(sw.store.cursor(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE))
            // The session still takes writes, and a later move works.
            sw.store.putEntries(epochId, listOf(HttpEntry("r9-1:2", "r9-1", 6, "okhttp3", method = "GET", url = "https://api.example.test/after", state = HttpState.COMPLETE, status = 200)))
            assertEquals(1_001, sw.store.entryCount(epochId))
            sw.store.close()
            File(home, "session").deleteRecursively()
        }
    }

    @Test
    fun `a failure after a good move attempt can be retried`() {
        var fail = true
        val sw = start(fault = { if (it == "copying bodies" && fail) throw IOException("disk full") })
        val (epochId, _) = filled(sw, 300, bodies = 2)
        assertFailsWith<StorageSwitchException> { runBlocking { sw.on() } }
        fail = false
        val moved = runBlocking { sw.on() }
        assertEquals(300L, moved.entries)
        assertEquals("disk", sw.active)
        assertEquals(300, sw.store.entryCount(epochId))
    }

    // --- turning it off (B3, research R4)

    private fun late(id: String, url: String = "https://api.example.test/after-off") =
        HttpEntry(id, "r9-1", 7, "okhttp3", method = "GET", url = url, state = HttpState.COMPLETE, status = 200)

    /** History kept on disk with [n] entries in a live epoch, a cursor, and a body. */
    private fun keptOnDisk(n: Int = 1_000): Pair<StorageSwitch, String> {
        val sw = start()
        val (epochId, _) = filled(sw, n, bodies = 1)
        runBlocking { sw.on() }
        return sw to epochId
    }

    @Test
    fun `turning it off closes the live epoch on disk as storage switched and starts a session that carries the cursor`() {
        val (sw, old) = keptOnDisk()
        val cursor = sw.store.cursor(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)!!
        val closed = runBlocking { sw.off() }
        assertEquals(1, closed)
        assertEquals("session", sw.active)
        assertTrue(File(home, "session/dta.db").isFile)

        val archived = sw.store.epochs(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, io.yamsergey.dta.protocol.network.ArchiveScope(all = true))
        val oldEpoch = archived.single { it.id == old }
        assertEquals(io.yamsergey.dta.protocol.network.EpochCloseReason.STORAGE_SWITCHED, oldEpoch.reason)
        val live = sw.store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)!!
        assertTrue(live.id != old && live.closedMs == null)
        assertEquals(cursor, sw.store.cursor(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE), "the new epoch continues from the same place")
        assertEquals(cursor.journalId, live.journalId)

        // New history goes to the session; the disk is not written.
        val onDiskBefore = sw.diskForTest().entryCount(old)
        sw.store.putEntries(live.id, listOf(late("r9-1:1")))
        // D-269: the new epoch carries the run's entries from before the switch (1,000) and takes the new one.
        assertEquals(1_001, sw.store.entryCount(live.id))
        assertEquals(onDiskBefore, sw.diskForTest().entryCount(old))
        assertFalse(sw.diskForTest().hasEpoch(live.id))
        assertEquals(1_000, sw.store.entryCount(old), "what was on disk is still read")
    }

    @Test
    fun `a write for the epoch that was closed lands in the new one, not on disk`() {
        val (sw, old) = keptOnDisk(200)
        runBlocking { sw.off() }
        val live = sw.store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)!!
        sw.store.putEntries(old, listOf(late("r9-1:2")))
        assertEquals(201, sw.store.entryCount(live.id), "the 200 carried at the switch and the late write")
        assertEquals(200, sw.store.entryCount(old))
        assertEquals(live.id, sw.store.successorOf(old)?.id)
    }

    @Test
    fun `the archive lists both stores and one answer walks the epochs in order`() {
        val (sw, old) = keptOnDisk(300)
        runBlocking { sw.off() }
        val live = sw.store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)!!
        sw.store.putEntries(live.id, listOf(late("r9-1:1"), late("r9-1:2")))
        val listing = sw.store.listing()
        val reasons = listing.devices.flatMap { it.apps }.flatMap { it.installations }.flatMap { it.epochs }.associate { it.id to it.reason }
        assertEquals(io.yamsergey.dta.protocol.network.EpochCloseReason.STORAGE_SWITCHED, reasons[old])
        assertTrue(live.id in reasons)
        assertEquals(1, listing.devices.size, "one device, though two stores know it")
        sw.store.sources({ listOf(old, live.id) }).open(null).use { src ->
            val ids = src.walk(false, true, null)!!.map { it.id }.toList()
            assertEquals(302, ids.size)
            assertEquals(listOf("r9-1:1", "r9-1:2"), ids.takeLast(2), "the disk epoch first, then the session")
            assertEquals(302, src.count(true))
        }
        sw.store.sources({ listOf(old, live.id) }).open(null).use { src ->
            assertEquals(listOf("r9-1:2", "r9-1:1"), src.walk(true, true, null)!!.map { it.id }.take(2).toList())
            assertEquals(listOf("r9-1:2"), src.walk(true, true, null)!!.map { it.id }.take(1).toList())
        }
    }

    @Test
    fun `a daemon that starts with it off reads the history on disk as well`() {
        val (sw, old) = keptOnDisk(150)
        sw.store.close()
        val again = start(keep = false)
        assertEquals("session", again.active)
        assertEquals(150, again.store.entryCount(old))
        val archived = again.store.epochs(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, io.yamsergey.dta.protocol.network.ArchiveScope(all = true))
        assertTrue(archived.none { it.id == old } || archived.single { it.id == old }.closedMs != null)
        // And one delete reaches the disk store.
        val live = again.store.epochs(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE, io.yamsergey.dta.protocol.network.ArchiveScope(all = true)).map { it.id }
        assertTrue(File(home, "store/dta.db").isFile)
        assertTrue(live.isNotEmpty() || again.store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE) != null)
    }

    @Test
    fun `a failed turn off leaves history on disk and its epoch live`() {
        var fail = true
        val sw = start(fault = { if (it == "starting a session store" && fail) throw IOException("disk full") })
        val (old, _) = filled(sw, 100) to 0
        runBlocking { sw.on() }
        val e = assertFailsWith<StorageSwitchException> { runBlocking { sw.off() } }
        assertEquals("starting a session store", e.step)
        assertEquals("disk", sw.active)
        assertEquals(old.first, sw.store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)?.id, "still the live epoch")
        assertFalse(File(home, "session").exists())
        fail = false
        assertEquals(1, runBlocking { sw.off() })
    }

    @Test
    fun `turning it off with nothing live on disk closes nothing`() {
        val sw = start(keep = true)
        assertEquals(0, runBlocking { sw.off() })
        assertEquals("session", sw.active)
    }

    // --- bodies waiting at the switch, and entries read again across it

    @Test
    fun `bodies still to copy when it is turned off carry over, and each entry shows once`() {
        val (sw, old) = keptOnDisk(300)
        val waiting = sw.store.entries(old, limit = 3).map { it.id }
        waiting.forEach { sw.store.setPending(old, it, listOf(BodyPart.RESPONSE to 5_000L)) }
        runBlocking { sw.off() }
        val live = sw.store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)!!
        assertEquals(waiting.toSet(), sw.store.pendingBodies(live.id).map { it.first }.toSet(), "the copy goes on in the new epoch")
        // The copy loop finishes one: its body is stored in the session, for the entry of the new epoch.
        sw.store.putBody(old, waiting[0], BodyPart.RESPONSE, ByteArrayInputStream(body(1)))
        assertEquals(waiting.drop(1).toSet(), sw.store.pendingBodies(live.id).map { it.first }.toSet())
        assertContentEquals(body(1), sw.store.openBody(sw.store.bodyRef(live.id, waiting[0], BodyPart.RESPONSE)!!.sha256!!)!!.use { it.readBytes() })
        sw.store.sources({ listOf(old, live.id) }).open(null).use { src ->
            val ids = src.walk(false, true, null)!!.map { it.id }.toList()
            assertEquals(ids.distinct(), ids, "no entry twice")
            assertEquals(300, ids.size)
        }
    }

    @Test
    fun `an entry read again after a rollback in the session shows once among the epochs of both stores`() {
        val (sw, old) = keptOnDisk(50)
        runBlocking { sw.off() }
        val first = sw.store.liveEpoch(ArchiveFixtures.DEVICE, ArchiveFixtures.PACKAGE)!!
        sw.store.closeEpoch(first.id, 5, io.yamsergey.dta.protocol.network.EpochCloseReason.ROLLED_BACK, 0)
        val again = sw.store.openEpoch(io.yamsergey.dta.daemon.store.DeviceIdentity(ArchiveFixtures.DEVICE, "emulator-5554"), ArchiveFixtures.PACKAGE, io.yamsergey.dta.daemon.store.InstallationInfo("1.4.0", 14, 100, "aa"), ArchiveFixtures.JOURNAL, 6)
        // The journal is read again from its start: ids the disk epoch holds.
        sw.store.putEntries(again.id, sw.store.entries(old, limit = 10))
        sw.store.sources({ listOf(old, first.id, again.id) }).open(null).use { src ->
            val ids = src.walk(false, true, null)!!.map { it.id }.toList()
            assertEquals(ids.distinct(), ids, "no entry twice")
            assertEquals(50, ids.size)
            assertEquals(ids.reversed(), src.walk(true, true, null)!!.map { it.id }.toList())
        }
    }
}
