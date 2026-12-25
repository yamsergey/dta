package io.yamsergey.dta.sidecar.ui.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Back from a connection opened by a message's "Connection ›" returns to that message, then to the list. */
class DetailHistoryTest {
    @Test
    fun `back from a connection opened from a message returns to the message, then closes`() {
        val h = DetailHistory<String>()
        h.open("msg-1")
        h.push("conn-1")
        assertEquals("conn-1", h.current)
        assertEquals("msg-1", h.back())
        assertEquals("msg-1", h.current)
        assertNull(h.back())
        assertNull(h.current)
    }

    @Test
    fun `opening a row from the list starts over`() {
        val h = DetailHistory<String>()
        h.open("msg-1"); h.push("conn-1")
        h.open("req-2")
        assertNull(h.back())
    }

    @Test
    fun `closing forgets everything`() {
        val h = DetailHistory<String>()
        h.open("msg-1"); h.push("conn-1")
        h.clear()
        assertNull(h.current)
        assertNull(h.back())
    }
}
