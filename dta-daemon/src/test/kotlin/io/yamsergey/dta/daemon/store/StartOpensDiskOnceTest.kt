package io.yamsergey.dta.daemon.store

import io.yamsergey.dta.daemon.DtaDaemon
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** 076 fix: a start with history on disk opens `store/` once (to clear an old format and to read it), not twice. */
class StartOpensDiskOnceTest {
    @TempDir
    lateinit var home: File

    @Test
    fun `the daemon opens the history on disk once at start`() {
        HostStore(File(home, "store")).use { }
        val before = hostStoresOpened.get()
        val d = DtaDaemon.withoutAdb("no adb in this test", home)
        d.hostStoreForTest()
        d.closeStore()
        // The session store and history on disk: two stores, each opened once.
        assertEquals(2, hostStoresOpened.get() - before)
    }
}
