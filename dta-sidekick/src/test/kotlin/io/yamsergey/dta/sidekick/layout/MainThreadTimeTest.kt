package io.yamsergey.dta.sidekick.layout

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Feature 057: the capture's main-thread block is timed where it runs, not with the wait for it. */
class MainThreadTimeTest {
    @Test
    fun `times the block and keeps its result`() {
        val (value, ms) = MainThreadTime.timed { Thread.sleep(30); "tree" }
        assertEquals("tree", value)
        assertTrue(ms in 30..1_000, "$ms")
    }

    @Test
    fun `a block that throws still throws`() {
        val failure = runCatching { MainThreadTime.timed { error("boom") } }.exceptionOrNull()
        assertEquals("boom", failure?.message)
    }

    // D-307: the answer says when the device last looked at the screen: the device's clock, read where the block ends (on the main thread).
    @Test
    fun `the look is stamped when the block ends`() {
        var now = 1_000L
        val (value, ms, looked) = MainThreadTime.timedLooked({ now }) { now = 1_250L; "tree" }
        assertEquals("tree", value)
        assertEquals(1_250L, looked)
        assertTrue(ms >= 0)
    }
}
