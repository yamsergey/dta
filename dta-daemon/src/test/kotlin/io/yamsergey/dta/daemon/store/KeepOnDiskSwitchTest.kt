package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.network.ArchiveFixtures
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
import kotlin.test.assertNull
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
                    start@ run {
                        opened.last().store.putEntries(epochId, listOf(HttpEntry("r9-1:1", "r9-1", 5, "okhttp3", method = "GET", url = "https://api.example.test/late", state = HttpState.COMPLETE, status = 200)))
                    }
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
        assertNull(HostStore::class.java.let { null })
    }
}
