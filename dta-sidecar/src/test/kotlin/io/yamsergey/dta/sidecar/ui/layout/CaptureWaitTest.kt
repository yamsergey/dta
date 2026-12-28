package io.yamsergey.dta.sidecar.ui.layout

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Capture ends in the sidecar's own time: an app that cannot run (frozen) never says its own timeout. */
class CaptureWaitTest {
    private var task: Runnable? = null
    private var delay = 0L
    private var cancelled = 0
    private val said = ArrayList<String>()
    private val wait = CaptureWait("Shop", { ms, r -> delay = ms; task = r; AutoCloseable { cancelled++; task = null } }) { said += it }

    @Test
    fun `an app that never answers is stated after 12 s`() {
        wait.begin()
        assertEquals(12_000L, delay)
        task!!.run()
        assertEquals(listOf("Shop did not answer within 12 s, so nothing was captured. It may be stalled: a debugger breakpoint, a blocked or suspended process."), said)
    }

    @Test
    fun `an answer ends the wait, and a new one starts over`() {
        wait.begin()
        val first = task!!
        wait.answered()
        assertEquals(1, cancelled)
        first.run()
        assertTrue(said.isEmpty(), "a timer that was already on its way says nothing")
        wait.begin()
        wait.begin()
        assertEquals(2, cancelled, "the timer before is dropped")
    }

    @Test
    fun `the screen waits from the tap, apart from the call that may not come back`() {
        val source = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/layout/LayoutScreen.kt").readText()
        val capture = source.substringAfter("fun capture()").substringBefore("\n    }\n")
        assertTrue("wait.begin()" in capture)
        assertTrue("session.worker" !in capture, "a call held by a frozen app must not hold the sidecar's one worker")
        assertTrue("wait.answered()" in source.substringAfter("fun load(").substringBefore("\n    }\n"))
    }

    @Test
    fun `a screen that was replaced waits for nothing and says nothing`() {
        // The capture comes back to a new screen (onNewIntent builds one): the old one's timer must not set the top bar's line.
        val source = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/layout/LayoutScreen.kt").readText()
        assertTrue("wait.answered()" in source.substringAfter("onViewDetachedFromWindow", "").substringBefore('\n'))
    }
}
