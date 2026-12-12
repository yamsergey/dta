package io.yamsergey.dta.sidekick.input

import io.yamsergey.dta.protocol.timeline.InputAction
import io.yamsergey.dta.protocol.timeline.Kinds
import io.yamsergey.dta.protocol.timeline.Sources
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 077 R7 (T019): a finger lift DTA saw that no hooked click handler took is a touch without a recorded handler.
 * Deviceless: times and the scheduler are given; the hook only feeds [TouchCorrelator.up] on ACTION_UP.
 */
class TouchCorrelationTest {
    private val touches = ArrayList<TouchCorrelator.Touch>()
    private val tasks = ArrayList<Pair<Long, () -> Unit>>()
    private var now = 0L
    private var scrolling: (Long, Long) -> Boolean = { _, _ -> false }

    private val correlator = TouchCorrelator(
        schedule = { delay, task -> tasks += (now + delay) to task },
        scrolling = { down, up -> scrolling(down, up) },
        emit = { touches += it },
    )

    private fun advanceTo(t: Long) {
        now = t
        tasks.filter { it.first <= t }.also { tasks.removeAll(it) }.sortedBy { it.first }.forEach { it.second() }
    }

    private fun up(at: Long, window: String? = "w1", x: Int = 100, y: Int = 200, secure: Boolean = false, down: Long = at - 80) {
        now = at
        correlator.up(window, x, y, down, at, wallMs = 1_000_000 + at, secure = secure)
    }

    @Test
    fun `a lone up becomes a touch after 150 ms, at the lift point, marked as without a handler`() {
        up(1_000, x = 340, y = 910)
        advanceTo(1_149)
        assertTrue(touches.isEmpty(), "not before the delay: a click may still come")
        advanceTo(1_150)
        val t = touches.single()
        assertEquals("w1", t.window)
        assertEquals(340, t.x)
        assertEquals(910, t.y)
        assertEquals(1_000, t.mono)
        assertEquals(1_001_000, t.wallMs, "the time of the lift, not of the record")
    }

    @Test
    fun `an up followed by a click within 100 ms is consumed, no touch is recorded`() {
        up(1_000)
        advanceTo(1_030)
        correlator.clicked("w1", 1_030)
        advanceTo(2_000)
        assertTrue(touches.isEmpty(), "$touches")
    }

    @Test
    fun `a click comes in the same instant the up does, the usual order`() {
        up(1_000)
        correlator.clicked("w1", 1_000)
        advanceTo(2_000)
        assertTrue(touches.isEmpty())
    }

    @Test
    fun `a click more than 100 ms after the up does not consume it`() {
        up(1_000)
        advanceTo(1_101)
        correlator.clicked("w1", 1_101)
        advanceTo(2_000)
        assertEquals(1, touches.size)
    }

    @Test
    fun `a click of another window does not consume the up, one that names no window does`() {
        up(1_000, window = "w1")
        correlator.clicked("w2", 1_010)
        advanceTo(2_000)
        assertEquals(1, touches.size)
        touches.clear()
        up(3_000, window = "w1")
        correlator.clicked(null, 3_010)
        advanceTo(4_000)
        assertTrue(touches.isEmpty())
    }

    @Test
    fun `one click consumes one up, the next lone up is still a touch`() {
        up(1_000)
        correlator.clicked("w1", 1_005)
        up(1_050, x = 5)
        advanceTo(2_000)
        assertEquals(listOf(5), touches.map { it.x })
    }

    @Test
    fun `a click before any up consumes nothing`() {
        correlator.clicked("w1", 900)
        up(1_000)
        advanceTo(2_000)
        assertEquals(1, touches.size)
    }

    @Test
    fun `a touch that stops a fling is skipped, asked about its down and its up`() {
        var asked: Pair<Long, Long>? = null
        scrolling = { down, up -> asked = down to up; true }
        up(1_000, down = 900)
        advanceTo(2_000)
        assertTrue(touches.isEmpty())
        assertEquals(900L to 1_000L, asked)
    }

    @Test
    fun `a scroll that began after the fling-stop check is still seen, the question is asked when the touch would be recorded`() {
        up(1_000)
        scrolling = { _, _ -> true }
        advanceTo(1_150)
        assertTrue(touches.isEmpty())
    }

    @Test
    fun `a touch on a secure window is only counted, never located`() {
        up(1_000, secure = true)
        up(2_000, secure = true)
        advanceTo(5_000)
        assertTrue(touches.isEmpty())
        assertEquals(2, correlator.touchesSecure)
    }

    @Test
    fun `a secure touch is not asked about scrolling and a click does not matter`() {
        scrolling = { _, _ -> error("not asked") }
        up(1_000, secure = true)
        correlator.clicked("w1", 1_010)
        advanceTo(5_000)
        assertEquals(1, correlator.touchesSecure)
    }

    @Test
    fun `a touch without a known window is still a touch and names the window as unknown`() {
        up(1_000, window = null)
        advanceTo(1_150)
        assertEquals(TouchCorrelator.UNKNOWN_WINDOW, touches.single().window)
    }

    @Test
    fun `the touch event is an input event of kind touch with its position and no handler`() {
        val e = InputEvents.touch("7:3", 3, 1_000, 5_000, TouchCorrelator.Touch("w1", 12, 34, 1_000, 5_000))
        assertEquals(Kinds.TOUCH, e.kind)
        assertEquals(Sources.INPUT, e.source)
        assertEquals(InputAction.TOUCH, e.input!!.action)
        assertEquals(12, e.input!!.x)
        assertEquals(34, e.input!!.y)
        assertEquals("w1", e.input!!.windowId)
        assertEquals(false, e.input!!.handled)
        assertNull(e.input!!.element)
        assertEquals("touch 12,34", e.title)
        val json = io.yamsergey.dta.protocol.rpc.DtaJson.encodeToString(io.yamsergey.dta.protocol.timeline.TimelineEvent.serializer(), e)
        assertTrue("\"handled\":false" in json && "\"window\":\"w1\"" in json && "\"x\":12" in json, json)
    }

    @Test
    fun `the input source status states the secure touches counted`() {
        assertFalse(TouchCorrelator.statusDetail(0).contains("secure"))
        assertTrue(TouchCorrelator.statusDetail(3).contains("3"))
    }
}
