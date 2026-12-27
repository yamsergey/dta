package io.yamsergey.dta.sidecar.bridge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The notification (feature 081, bridge contract): counts and the last request, at most every 2 s, never ongoing. */
class NotifierTest {
    private var now = 10_000L
    private var systemOn = true
    private var settingOn = true
    private val posted = ArrayList<Notifier.Content>()
    private var cancels = 0
    private val notifier = Notifier(systemEnabled = { systemOn }, settingOn = { settingOn }, clock = { now }, post = { posted += it }, cancel = { cancels++ })

    private val state = Notifier.State(requests = 12, errors = 2, last = Notifier.Last("GET", "/weather/places?q=osl", "200", 31))

    @Test
    fun `says the counts and the last request`() {
        notifier.update(state)
        val c = posted.single()
        assertEquals("12 requests · 2 errors", c.title)
        assertEquals("Last: GET /weather/places?q=osl · 200 · 31 ms", c.text)
    }

    @Test
    fun `one request and one error are singular, no last request says nothing about it`() {
        notifier.update(Notifier.State(1, 1, null))
        assertEquals("1 request · 1 error", posted.single().title)
        assertNull(posted.single().text)
    }

    @Test
    fun `a failed call has no time`() {
        notifier.update(Notifier.State(3, 1, Notifier.Last("POST", "/x", "failed", null)))
        assertEquals("Last: POST /x · failed", posted.single().text)
    }

    @Test
    fun `shown only when the system lets the app notify and the setting is on`() {
        systemOn = false
        notifier.update(state)
        assertTrue(posted.isEmpty())
        systemOn = true; settingOn = false
        now += 5_000
        notifier.update(state)
        assertTrue(posted.isEmpty())
    }

    @Test
    fun `turning it off removes what was shown`() {
        notifier.update(state)
        settingOn = false
        now += 5_000
        notifier.update(state)
        assertEquals(1, posted.size)
        assertEquals(1, cancels)
    }

    @Test
    fun `updates at most every 2 s, the newest state wins when the time has come`() {
        notifier.update(state)
        now += 1_999
        notifier.update(Notifier.State(13, 2, null))
        assertEquals(1, posted.size)
        assertTrue(notifier.dirty)
        now += 1
        notifier.flush()
        assertEquals(2, posted.size)
        assertEquals("13 requests · 2 errors", posted.last().title)
        assertFalse(notifier.dirty)
    }

    @Test
    fun `never ongoing and the actions are Open, Capture screen, Rules`() {
        notifier.update(state)
        val c = posted.single()
        assertFalse(c.ongoing)
        assertEquals(listOf(Notifier.Action.OPEN, Notifier.Action.CAPTURE_SCREEN, Notifier.Action.RULES), c.actions)
    }

    @Test
    fun `after a capture it says so at once and the counts return with the next update`() {
        notifier.update(state)
        notifier.captured("c1")
        assertEquals("Screen captured · Open", posted.last().title)
        assertEquals("c1", posted.last().captureId)
        assertEquals(listOf(Notifier.Action.OPEN), posted.last().actions)
        now += 2_000
        notifier.update(state)
        assertEquals("Screen captured · Open", posted.last().title, "held for 10 s")
        now += 8_000
        notifier.flush()
        assertEquals("12 requests · 2 errors", posted.last().title)
    }

    @Test
    fun `the process ending removes it`() {
        notifier.update(state)
        notifier.clear()
        assertEquals(1, cancels)
    }

    @Test
    fun `the reason of a failed capture stays as long as a capture does before the counts come back`() {
        notifier.failed("no window", "7")
        now += Notifier.MIN_GAP_MS
        notifier.update(Notifier.State(3, 0, null))
        assertEquals(listOf("Screen not captured"), posted.map { it.title })
        now += Notifier.HOLD_MS
        notifier.flush()
        assertEquals("3 requests · 0 errors", posted.last().title)
    }

    @Test
    fun `the counts and the actions come back after the hold without new traffic`() {
        notifier.update(Notifier.State(3, 0, null))
        for (hold in listOf<() -> Unit>({ notifier.captured("1") }, { notifier.failed("no window", "2") })) {
            now += Notifier.HOLD_MS
            hold()
            val held = posted.size
            now += Notifier.MIN_GAP_MS
            notifier.flush()
            assertEquals(held, posted.size, "still held")
            now += Notifier.HOLD_MS
            notifier.flush()
            assertEquals("3 requests · 0 errors", posted.last().title)
            assertEquals(listOf(Notifier.Action.OPEN, Notifier.Action.CAPTURE_SCREEN, Notifier.Action.RULES), posted.last().actions)
        }
    }

    @Test
    fun `a capture that failed says why`() {
        notifier.failed("no window", "7")
        assertEquals("Screen not captured", posted.single().title)
        assertEquals("no window", posted.single().text)
        assertEquals("7", posted.single().captureId, "Open shows Layout, where the reason is")
    }
}
