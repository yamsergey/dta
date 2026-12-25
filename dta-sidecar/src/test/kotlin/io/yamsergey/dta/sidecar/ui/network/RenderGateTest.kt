package io.yamsergey.dta.sidecar.ui.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A busy socket changes the list ten times a second; the screen redraws at most every [gap] (the main thread built chips and views per record). */
class RenderGateTest {
    private class Rig(val gap: Long = 250) {
        var now = 1_000_000L
        val waiting = ArrayList<Pair<Long, () -> Unit>>()
        var runs = 0
        val gate = RenderGate(gap, { now }, { delay, task -> waiting += delay to task }) { runs++ }
        fun fire() { val w = ArrayList(waiting); waiting.clear(); w.forEach { it.second() } }
    }

    @Test
    fun `a change after a quiet time is drawn at once`() {
        val r = Rig()
        r.gate.request()
        assertEquals(1, r.waiting.size)
        assertEquals(0L, r.waiting.single().first)
        r.fire()
        assertEquals(1, r.runs)
    }

    @Test
    fun `fifty changes in a burst are one draw, waiting for the gap since the last`() {
        val r = Rig()
        r.gate.request(); r.fire()
        repeat(50) { r.gate.request(); r.now += 5 }
        assertEquals(1, r.waiting.size, "one draw is waiting; the other 49 only mark it")
        assertTrue(r.waiting.single().first in 1..250L, "not sooner than the gap: ${r.waiting.single().first}")
        r.now += 300
        r.fire()
        assertEquals(2, r.runs)
    }

    @Test
    fun `after a draw the next change arms the next one`() {
        val r = Rig()
        r.gate.request(); r.fire()
        r.now += 1000
        r.gate.request()
        assertEquals(0L, r.waiting.single().first)
        r.fire()
        assertEquals(2, r.runs)
    }
}
