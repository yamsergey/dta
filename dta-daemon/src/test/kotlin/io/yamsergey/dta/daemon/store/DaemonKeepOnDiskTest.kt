package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.DtaDaemon
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Feature 076 B2: the daemon's own wiring: the setting moves the session, and the next start follows it. */
class DaemonKeepOnDiskTest {
    @TempDir
    lateinit var home: File

    @Test
    fun `turning it on moves the daemon's history, and the next start opens history on disk`() {
        val d = DtaDaemon.withoutAdb("no adb in this test", home)
        val s = d.hostStoreForTest()
        val e = s.openEpoch(DeviceIdentity("dev1", "emulator-5554"), "io.example", InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
        s.putEntries(e.id, listOf(HttpEntry("r1-1:1", "r1-1", 1, "okhttp3", method = "GET", url = "https://api.example.test/kept", state = HttpState.COMPLETE, status = 200)))
        assertEquals("session", d.storage.status().active)

        val on = runBlocking { d.storage.set(true) }
        assertEquals("disk", on.active)
        assertEquals(1L, on.moved!!.entries)
        assertTrue(on.onDisk.exists)
        assertEquals(1, on.onDisk.entries)
        assertEquals(1, d.hostStoreForTest().entryCount(e.id))
        d.closeStore()

        val again = DtaDaemon.withoutAdb("no adb in this test", home)
        assertEquals("disk", again.storage.status().active)
        assertEquals(1, again.hostStoreForTest().entryCount(e.id))
        assertFalse(File(home, "session").exists(), "no session store while history is kept on disk")
        again.closeStore()
    }

    @Test
    fun `turning it off through the daemon closes the live epoch and goes back to a session`() {
        val d = DtaDaemon.withoutAdb("no adb in this test", home)
        val s = d.hostStoreForTest()
        val e = s.openEpoch(DeviceIdentity("dev1", "emulator-5554"), "io.example", InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
        s.putEntries(e.id, listOf(HttpEntry("r1-1:1", "r1-1", 1, "okhttp3", method = "GET", url = "https://api.example.test/kept", state = HttpState.COMPLETE, status = 200)))
        runBlocking { d.storage.set(true) }
        val off = runBlocking { d.storage.set(false) }
        assertEquals("session", off.active)
        assertEquals(1, off.closedEpochs)
        assertEquals(false, off.keepOnDisk)
        assertTrue(off.onDisk.exists, "what was on disk stays")
        assertTrue("readable in Archive" in off.statement, off.statement)
        assertEquals(1, d.hostStoreForTest().entryCount(e.id))
        d.closeStore()

        val again = DtaDaemon.withoutAdb("no adb in this test", home)
        assertEquals("session", again.storage.status().active)
        assertEquals(1, again.hostStoreForTest().entryCount(e.id), "history on disk is read after a start with it off")
        again.closeStore()
    }
}
