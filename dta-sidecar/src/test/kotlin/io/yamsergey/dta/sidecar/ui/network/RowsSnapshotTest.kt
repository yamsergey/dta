package io.yamsergey.dta.sidecar.ui.network

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The list's adapter read the model's live rows: a feed record on the worker thread changed the count between two calls of the ListView and
 * Android threw "The content of the adapter has changed but ListView did not receive a notification" (or an index out of bounds when the list
 * shrank), seen as a crash on a phone right after tapping a socket message. The adapter now reads a copy that only the main thread replaces.
 */
class RowsSnapshotTest {
    @Test
    fun `the count and the rows do not change until the screen publishes a new list`() {
        val live = mutableListOf("a", "b", "c")
        val snap = RowsSnapshot<String>()
        snap.publish(live.toList())
        live += "d"; live.removeAt(0)       // the worker changes its list meanwhile
        assertEquals(3, snap.count)
        assertEquals(listOf("a", "b", "c"), (0 until snap.count).map { snap.get(it) })
        snap.publish(live.toList())
        assertEquals(listOf("b", "c", "d"), (0 until snap.count).map { snap.get(it) })
    }

    @Test
    fun `a position past the end after the list shrank is nothing, not a crash`() {
        val snap = RowsSnapshot<String>()
        snap.publish(listOf("a", "b", "c"))
        snap.publish(listOf("a"))
        assertEquals(null, snap.getOrNull(2))
        assertEquals("a", snap.getOrNull(0))
    }
}
