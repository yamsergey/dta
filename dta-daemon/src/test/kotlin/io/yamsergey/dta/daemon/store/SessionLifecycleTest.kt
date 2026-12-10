package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.DtaDaemon
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Feature 076 A3: the daemon's session store: a new key and a new folder each run, leftovers deleted first. */
class SessionLifecycleTest {
    @TempDir
    lateinit var home: File

    private fun daemon() = DtaDaemon.withoutAdb("no adb in this test", home)

    private fun waitUntil(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!check()) { check(System.currentTimeMillis() < until) { "timed out: $what" }; Thread.sleep(20) }
    }

    private fun write(d: DtaDaemon, url: String) {
        val s = d.hostStoreForTest()
        val e = s.openEpoch(DeviceIdentity("dev1", "emulator-5554"), "io.example", InstallationInfo("1.0", 1, 1, "aa"), "j1", 1)
        s.putEntries(e.id, listOf(HttpEntry("r1-1:1", "r1-1", 1, "okhttp3", method = "GET", url = url, state = HttpState.COMPLETE, status = 200)))
    }

    @Test
    fun `a session folder left behind is deleted before anything is written`() {
        val old = File(home, "session")
        File(old, "bodies/ab").mkdirs()
        File(old, "dta.db").writeText("left from an earlier run")
        File(old, "bodies/ab/old-body").writeText("old body")
        val d = daemon()
        assertFalse(File(old, "dta.db").exists() && File(old, "dta.db").readText().startsWith("left from"), "the old database is not served")
        assertFalse(File(old, "bodies/ab/old-body").exists())
        write(d, "https://api.example.test/new")
        assertEquals(1, d.hostStoreForTest().entries(d.hostStoreForTest().liveEpoch("dev1", "io.example")!!.id).size)
        waitUntil("the removal of the old folder") { home.list()!!.none { DirRemover.REMOVING in it } }
        assertTrue(home.walkTopDown().none { it.isFile && it.name == "old-body" })
        d.closeStore()
    }

    @Test
    fun `a copy of the home cannot read the session`() {
        val d = daemon()
        write(d, "https://api.example.test/seen")
        val copy = File(home.parentFile, "${home.name}-copy").also { it.deleteRecursively() }
        try {
            home.copyRecursively(copy)
            // The daemon's own key is not on disk: another key (all a copy has) opens nothing.
            assertFailsWith<SQLException> { HostStore(SessionMedium(File(copy, "session"), SessionKey.generate())) }
            assertFailsWith<SQLException> { HostStore(File(copy, "session")) }
        } finally {
            copy.deleteRecursively()
            d.closeStore()
        }
    }

    @Test
    fun `each run has its own key, so a store of the run before is unreadable`() {
        val first = daemon()
        write(first, "https://api.example.test/first")
        // Not closed, as after a crash: its files stay, and the next start deletes them.
        val second = daemon()
        assertEquals(null, second.hostStoreForTest().liveEpoch("dev1", "io.example"), "nothing of the run before")
        first.closeStore()
        second.closeStore()
    }
}
