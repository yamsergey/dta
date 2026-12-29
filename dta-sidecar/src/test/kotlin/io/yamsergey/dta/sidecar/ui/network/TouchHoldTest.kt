package io.yamsergey.dta.sidecar.ui.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A list drawn anew under a finger drops the tap (the platform forgets a click once its data changed): it waits for the finger. */
class TouchHoldTest {
    private class Rig {
        val waiting = ArrayList<Pair<Long, () -> Unit>>()
        var redraws = 0
        val hold = TouchHold(200, { delay, task -> waiting += delay to task }) { redraws++ }
        fun fire() { val w = ArrayList(waiting); waiting.clear(); w.forEach { it.second() } }
    }

    @Test
    fun `nothing is drawn while a finger is down, and what waited is drawn once after the tap is done`() {
        val r = Rig()
        assertTrue(r.hold.admit())
        r.hold.down()
        assertFalse(r.hold.admit())
        assertFalse(r.hold.admit())
        r.hold.up()
        // The click runs a moment after the finger left: still held.
        assertFalse(r.hold.admit())
        assertEquals(200, r.waiting.single().first)
        r.fire()
        assertEquals(1, r.redraws)
        assertTrue(r.hold.admit())
    }

    @Test
    fun `a finger down again before that keeps the list still`() {
        val r = Rig()
        r.hold.down(); r.hold.admit(); r.hold.up(); r.hold.down()
        r.fire()
        assertEquals(0, r.redraws)
        assertFalse(r.hold.admit())
        r.hold.up(); r.fire()
        assertEquals(1, r.redraws)
    }

    @Test
    fun `a tap with nothing waiting draws nothing`() {
        val r = Rig()
        r.hold.down(); r.hold.up(); r.fire()
        assertEquals(0, r.redraws)
    }

    @Test
    fun `the Network list is held while touched, and a tap opens the row that was drawn`() {
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/NetworkScreen.kt").readText()
        assertTrue("if (!touch.admit()) return" in screen.substringAfter("private fun drawList(").substringBefore("snapshot.publish(items)"))
        assertTrue("MotionEvent.ACTION_DOWN -> touch.down()" in screen)
        assertTrue("MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touch.up()" in screen)
        assertTrue("open(snapshot.getOrNull(position))" in screen)
    }

    /**
     * A ListView between `notifyDataSetChanged` and its next layout ignores a finger that lands: no click (seen on a device, a
     * redraw 9 ms before the press). The rows are laid out in the same task that changes them.
     */
    @Test
    fun `the rows are laid out as they change, never left for the next frame`() {
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/NetworkScreen.kt").readText()
        assertEquals(1, Regex("adapter\\.notifyDataSetChanged\\(\\)").findAll(screen).count(), "one place tells the list its data changed")
        assertTrue("list.settle()" in screen.substringAfter("private fun redrawRows(").substringBefore("\n    }"))
        assertTrue("layoutChildren()" in screen.substringAfter("class LiveListView").substringBefore("\n}"))
        val draw = screen.substringAfter("private fun drawList(").substringBefore("\n    }")
        assertTrue(draw.lastIndexOf("list.settle()") > draw.indexOf("setSelectionFromTop"), "after the row on top is put back: $draw")
    }
}
