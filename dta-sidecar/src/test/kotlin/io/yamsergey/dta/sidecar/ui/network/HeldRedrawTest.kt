package io.yamsergey.dta.sidecar.ui.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-400: the periodic read of a live socket does not rebuild the rows under a finger. */
class HeldRedrawTest {
    private val ran = ArrayList<String>()
    private val posted = ArrayList<() -> Unit>()
    private fun post(r: () -> Unit) { posted += r }
    private fun settle() { posted.toList().also { posted.clear() }.forEach { it() } }

    @Test
    fun `a redraw waits until the finger is up and its click has run`() {
        val held = HeldRedraw()
        held.run { ran += "idle" }
        held.down()
        held.run { ran += "older" }
        held.run { ran += "newer" }
        assertEquals(listOf("idle"), ran, "nothing is rebuilt under the finger")
        held.up(::post)
        ran += "click"
        settle()
        assertEquals(listOf("idle", "click", "older", "newer"), ran, "all of them, in the order they came")
    }

    @Test
    fun `a finger down again before the redraw ran keeps it waiting`() {
        val held = HeldRedraw()
        held.down()
        held.run { ran += "read" }
        held.up(::post)
        held.down()
        settle()
        assertEquals(emptyList(), ran)
        held.up(::post)
        settle()
        assertEquals(listOf("read"), ran)
    }

    @Test
    fun `the screen's periodic redraw goes through it and its touches are told to it`() {
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/EntryScreen.kt").readText()
        assertTrue("held.run { if (loaded === v" in screen)
        assertTrue("held.run { taken(" in screen, "what a tap read is drawn once no finger is on the rows, too")
        assertTrue("dispatchTouchEvent" in screen && "held.touch(" in screen)
    }

    /** A touch nothing took gets no "up": the redraws waited for it until the next touch, and the page stood still. */
    @Test
    fun `a touch that nothing takes holds no redraw`() {
        val held = HeldRedraw()
        var drawn = false
        held.touch(down = true, end = false, dispatch = { false }, post = { it() })
        held.run { drawn = true }
        assertTrue(drawn)
    }
}
