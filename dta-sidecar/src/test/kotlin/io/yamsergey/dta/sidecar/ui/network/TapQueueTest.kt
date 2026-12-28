package io.yamsergey.dta.sidecar.ui.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-400: no tap on "Earlier messages" is lost to a read that is still running. */
class TapQueueTest {
    /** A window over [loaded] messages, 50 drawn a step; a tap past what is loaded starts a read of 200 more, answered by [answer]. */
    private class Screen {
        var loaded = 100
        var drawn = 50
        var reads = 0
        private var inFlight = 0
        val queue = TapQueue { _ ->
            if (drawn < loaded) { drawn += 50; false } else { reads++; inFlight++; true }
        }

        fun answer() {
            while (inFlight > 0) {
                inFlight--
                loaded += 200
                drawn += 50
                queue.done()
            }
        }
    }

    @Test
    fun `taps made during a read are each taken after it`() {
        val s = Screen()
        s.queue.tap(false) // local: 100 drawn
        repeat(8) { s.queue.tap(false) } // the first reads; seven come while it runs
        assertEquals(1, s.reads, "one read at a time")
        s.answer()
        assertEquals(100 + 8 * 50, s.drawn, "each tap moved the window")
        assertEquals(2, s.reads, "eight steps need two reads of 200")
    }

    @Test
    fun `a failed read drops what waited, and the next tap is taken at once`() {
        val asked = ArrayList<Boolean>()
        val q = TapQueue { later -> asked += later; true }
        q.tap(false)
        q.tap(true)
        q.clear()
        q.tap(true)
        assertEquals(listOf(false, true), asked)
        q.tap(false)
        q.done()
        assertEquals(listOf(false, true, false), asked)
    }

    /** The Android view has no JVM harness: its wiring is read from the source. */
    @Test
    fun `every Earlier and Later button goes through the queue`() {
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/EntryScreen.kt").readText()
        val buttons = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/MessageList.kt").readText().lines().filter { "ui.textButton(" in it }
        assertEquals(4, buttons.size)
        buttons.forEach { assertTrue("onPage(" in it, it) }
        assertTrue("onPage = { later -> taps.tap(later = later) }" in screen)
        assertTrue("taps.done()" in screen && "taps.clear()" in screen)
    }
}
