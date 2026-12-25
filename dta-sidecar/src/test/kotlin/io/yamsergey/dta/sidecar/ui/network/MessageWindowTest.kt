package io.yamsergey.dta.sidecar.ui.network

import kotlin.test.Test
import kotlin.test.assertEquals

/** A socket's Messages tab draws a window of the messages, not all 1000 (the screen took seconds to build). */
class MessageWindowTest {
    @Test
    fun `a short list is shown whole`() {
        val w = MessageWindow(total = 30, focus = null, size = 50)
        assertEquals(0 until 30, w.range)
        assertEquals(0, w.hiddenBefore)
        assertEquals(0, w.hiddenAfter)
    }

    @Test
    fun `no focus shows the latest messages`() {
        val w = MessageWindow(total = 1000, focus = null, size = 50)
        assertEquals(950 until 1000, w.range)
        assertEquals(950, w.hiddenBefore)
        assertEquals(0, w.hiddenAfter)
    }

    @Test
    fun `a focused message sits in the middle of the window`() {
        val w = MessageWindow(total = 1000, focus = 400, size = 50)
        assertEquals(375 until 425, w.range)
        assertEquals(375, w.hiddenBefore)
        assertEquals(575, w.hiddenAfter)
    }

    @Test
    fun `a focus near the start or the end keeps the full window size`() {
        assertEquals(0 until 50, MessageWindow(1000, 3, 50).range)
        assertEquals(950 until 1000, MessageWindow(1000, 997, 50).range)
    }

    @Test
    fun `earlier and later grow the window by a page and stop at the ends`() {
        val w = MessageWindow(total = 200, focus = 100, size = 50)
        assertEquals(75 until 125, w.range)
        w.showEarlier()
        assertEquals(25 until 125, w.range)
        w.showEarlier(); w.showEarlier()
        assertEquals(0 until 125, w.range)
        w.showLater(); w.showLater(); w.showLater()
        assertEquals(0 until 200, w.range)
    }

    @Test
    fun `an empty list has an empty window`() {
        val w = MessageWindow(total = 0, focus = null, size = 50)
        assertEquals(0 until 0, w.range)
    }

    @Test
    fun `when older messages are loaded the window keeps what it showed and opens a page upwards`() {
        val w = MessageWindow(total = 100, focus = null, size = 50)   // 50 until 100
        val grown = w.loadedBefore(added = 80, newTotal = 180, size = 50)
        // The same messages are now at 130 until 180; a page more above them.
        assertEquals(80 until 180, grown.range)
        assertEquals(80, grown.hiddenBefore)
    }
}
