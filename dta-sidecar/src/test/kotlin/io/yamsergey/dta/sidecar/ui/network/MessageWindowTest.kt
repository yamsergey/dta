package io.yamsergey.dta.sidecar.ui.network

import kotlin.test.assertTrue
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
        val grown = w.reloaded((80 until 180).map { "m$it" }, (0 until 180).map { "m$it" }, earlier = true)
        // The same messages are now at 130 until 180; a page more above them.
        assertEquals(80 until 180, grown.range)
        assertEquals(80, grown.hiddenBefore)
    }

    /** The app answers 1000 messages at most: reading on moves the window over them, and what is drawn stays inside it. */
    @Test
    fun `earlier and later reach both ends of a connection of 10800, 1000 at a time`() {
        var loaded = 9800 until 10800
        var window = MessageWindow(loaded.count(), null)
        fun read(around: Int) { val start = (around - 500).coerceIn(0, 9800); val wider = start until start + 1000
            window = window.reloaded(loaded.map { "m$it" }, wider.map { "m$it" }, earlier = around == loaded.first); loaded = wider }
        fun drawn() = loaded.toList().slice(window.range)
        var taps = 0
        while (drawn().first() > 0) {
            val top = drawn().first()
            if (window.hiddenBefore > 0) window.showEarlier() else read(loaded.first)
            assertEquals(top - MessageWindow.PAGE, drawn().first(), "one page more above, from $top")
            assertTrue(++taps < 500)
        }
        assertEquals(0 until 1000, loaded)
        assertTrue(window.hiddenAfter == 0 || window.range.last < 1000)
        while (drawn().last() < 10799) {
            val bottom = drawn().last()
            if (window.hiddenAfter > 0) window.showLater() else read(loaded.last)
            // The app's window has one message less after the anchor than before it: a page may end at the edge of what was read.
            assertEquals(minOf(loaded.last, bottom + MessageWindow.PAGE), drawn().last(), "one page more below, from $bottom")
            assertTrue(drawn().last() > bottom)
            assertTrue(++taps < 1000)
        }
        assertEquals(9800 until 10800, loaded)
    }

    @Test
    fun `a window over messages that are all gone starts at the latest`() {
        val w = MessageWindow(1000, null).reloaded(listOf("a", "b"), (0 until 1000).map { "m$it" }, earlier = true)
        assertEquals(950 until 1000, w.range)
    }

    @Test
    fun `an open socket read again where the reader is keeps the drawn messages`() {
        val w = MessageWindow(1000, null).also { it.showEarlier() } // 900 until 1000
        val same = w.reloaded((0 until 1000).map { "m$it" }, (0 until 1000).map { "m$it" }, earlier = null)
        assertEquals(900 until 1000, same.range)
    }

    @Test
    fun `a window is put back where it was`() {
        assertEquals(400 until 500, MessageWindow(1000, null).at(400 until 500).range)
        // Not of this list: the window it would have anyway.
        assertEquals(MessageWindow(10, null).range, MessageWindow(10, null).at(400 until 500).range)
    }
}
