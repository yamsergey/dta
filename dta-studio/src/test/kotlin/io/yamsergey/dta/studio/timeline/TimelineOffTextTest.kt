package io.yamsergey.dta.studio.timeline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Feature 080: the words of the Timeline tab while it is off, and of the wait after Turn On; the Settings comment. */
class TimelineOffTextTest {
    @Test
    fun `the off state says what it is, what it costs and how to turn it off again`() {
        assertEquals("Timeline is off", TimelineOffText.TITLE)
        assertEquals("It puts the app's taps, screens, requests and ViewModel changes on one time axis, with what caused what.", TimelineOffText.WHAT)
        assertEquals("Turn On", TimelineOffText.BUTTON)
        assertEquals("Off by default: it adds a little work to the app on every tap.", TimelineOffText.COST)
        assertEquals("Off again in Settings › Tools › DTA. In the terminal: ", TimelineOffText.OFF_AGAIN)
        assertEquals("dta timeline enabled on", TimelineOffText.COMMAND)
    }

    @Test
    fun `what recording does depends on an app being connected`() {
        assertEquals("Recording starts now and at every start of the app.", TimelineOffText.recording(connected = true))
        assertEquals("Recording starts when an app with DTA connects, and at every start of the app.", TimelineOffText.recording(connected = false))
    }

    @Test
    fun `the waiting state after Turn On`() {
        assertEquals("Timeline is on. Nothing recorded yet", TimelineOffText.WAITING_TITLE)
        assertEquals("Use the app: taps, screens and requests show here as they happen.", TimelineOffText.WAITING_HINT)
    }

    @Test
    fun `the Settings comment`() {
        assertEquals(
            "Off: the Timeline tab shows how to turn it on and the app records nothing for it. On: recording starts now and at every start of the app; turning it off stops recording from the app's next start.",
            TimelineOffText.SETTINGS_COMMENT,
        )
        assertFalse("hidden" in TimelineOffText.SETTINGS_COMMENT)
    }

    @Test
    fun `waiting is no app yet, or an app with nothing read or recorded, without a filter or an error`() {
        fun w(app: String? = "x.y", total: Int? = 0, events: Int = 0, query: String = "", startMs: Long? = null, loading: Boolean = false, error: Boolean = false) =
            TimelineOffText.waiting(app, total, events, query, startMs, loading, error)
        assertTrue(w())
        assertTrue(w(app = null, total = null))
        assertFalse(w(app = null, error = true))
        assertTrue(w(total = null)) // nothing read yet is nothing recorded
        assertFalse(w(total = 3))
        assertFalse(w(events = 1))
        assertFalse(w(query = "status:5xx"))
        assertFalse(w(startMs = 5L))
        assertFalse(w(loading = true))
        assertFalse(w(error = true))
    }
}
