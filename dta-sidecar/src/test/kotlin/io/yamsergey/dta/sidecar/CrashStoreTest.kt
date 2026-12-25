package io.yamsergey.dta.sidecar

import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the sidecar's process died of, kept (the last five) so the next crash on a phone with no adb gives a trace. */
class CrashStoreTest {
    @TempDir
    lateinit var dir: File

    private fun store(now: () -> Long = { 1_000L }) = CrashStore(File(dir, "crashes"), keep = 5, now = now)

    @Test
    fun `nothing recorded is no last crash`() {
        assertNull(store().last())
        assertTrue(store().all().isEmpty())
    }

    @Test
    fun `a crash is written with its time, thread and full stack and read back newest first`() {
        var t = 1_000L
        val s = store { t }
        s.record("main", IllegalStateException("The content of the adapter has changed", RuntimeException("cause")))
        t = 2_000
        s.record("dta-sidecar-io", IndexOutOfBoundsException("Index 4 out of bounds for length 3"))
        val all = s.all()
        assertEquals(2, all.size)
        assertEquals(2_000L, all[0].timeMs)
        assertTrue(all[0].text.contains("IndexOutOfBoundsException"), all[0].text)
        assertTrue(all[0].text.contains("dta-sidecar-io"))
        assertTrue(all[1].text.contains("Caused by: java.lang.RuntimeException: cause"), all[1].text)
        assertEquals(all[0].timeMs, s.last()!!.timeMs)
    }

    @Test
    fun `only the last five are kept`() {
        var t = 0L
        val s = store { t }
        repeat(8) { n -> t = 1_000L + n; s.record("main", RuntimeException("crash $n")) }
        val all = s.all()
        assertEquals(5, all.size)
        assertTrue(all.first().text.contains("crash 7"))
        assertTrue(all.last().text.contains("crash 3"))
    }

    @Test
    fun `two crashes in the same millisecond are both kept`() {
        val s = store { 5_000L }
        s.record("main", RuntimeException("one"))
        s.record("main", RuntimeException("two"))
        assertEquals(2, s.all().size)
    }

    @Test
    fun `a failure to write never throws into the crash handler`() {
        val blocker = File(dir, "crashes").also { it.writeText("a file where the directory should be") }
        CrashStore(blocker, 5, { 1L }).record("main", RuntimeException("x"))   // must not throw
    }

    @Test
    fun `only the sidecar's process installs the guard`() {
        assertTrue(CrashLog.isSidecarProcess("io.yamsergey.dta.demo.markets:dta"))
        assertEquals(false, CrashLog.isSidecarProcess("io.yamsergey.dta.demo.markets"))
        assertEquals(false, CrashLog.isSidecarProcess(null))
    }
}
