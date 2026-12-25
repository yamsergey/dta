package io.yamsergey.dta.sidecar.ui.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** New live rows must not push a list the person has scrolled: the row on top of the view stays, and the new ones are counted. */
class LiveAnchorTest {
    @Test
    fun `new rows above the visible row move its index and are counted`() {
        val old = listOf("c", "b", "a")
        val new = listOf("e", "d", "c", "b", "a")
        val a = LiveAnchor.keep(old, new, firstVisibleId = "b")!!
        assertEquals(3, a.index, "b is now at 3")
        assertEquals(2, a.added, "d and e are new")
    }

    @Test
    fun `nothing new above is no new rows and the same place`() {
        val a = LiveAnchor.keep(listOf("c", "b", "a"), listOf("c", "b", "a", "z"), firstVisibleId = "b")!!
        assertEquals(1, a.index)
        assertEquals(0, a.added)
    }

    @Test
    fun `rows that were above and are still above are not counted again`() {
        // 'e' was above the view before and is still there: only 'f' is new.
        val a = LiveAnchor.keep(listOf("e", "c", "b"), listOf("f", "e", "c", "b"), firstVisibleId = "c")!!
        assertEquals(2, a.index)
        assertEquals(1, a.added)
    }

    @Test
    fun `an updated row in place is not new`() {
        val a = LiveAnchor.keep(listOf("c", "b", "a"), listOf("c", "b", "a"), firstVisibleId = "a")!!
        assertEquals(2, a.index)
        assertEquals(0, a.added)
    }

    @Test
    fun `the visible row gone from the list gives no anchor`() {
        assertNull(LiveAnchor.keep(listOf("c", "b"), listOf("x", "y"), firstVisibleId = "b"))
    }
}
