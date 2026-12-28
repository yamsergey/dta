package io.yamsergey.dta.studio.toolwindow

import kotlin.test.Test
import kotlin.test.assertEquals

class NetworkEmptyHintTest {
    @Test fun `loading is said only while there is nothing to show`() {
        assertEquals("Loading…", NetworkEmptyHint.of(true, true, loading = true, rowsEmpty = true, noSaved = true, noFilter = true, allKinds = true))
        assertEquals("", NetworkEmptyHint.of(true, true, loading = true, rowsEmpty = false, noSaved = true, noFilter = true, allKinds = true), "a row is shown: no Loading…")
    }

    @Test fun `empty words`() {
        assertEquals("No traffic yet. Requests appear here as the app makes them.", NetworkEmptyHint.of(true, true, false, true, true, true, true))
        assertEquals("Nothing matches these filters.", NetworkEmptyHint.of(true, true, false, true, false, true, true))
        assertEquals("", NetworkEmptyHint.of(true, false, true, true, true, true, true))
    }

    /** D-426: an empty list whose app's recorded history was not read never says there was no traffic, or nothing that matches. */
    @Test
    fun `an empty list of a stopped app says the recorded history was not read`() {
        val none = NetworkEmptyHint.of(true, true, false, true, true, true, true, notRead = true)
        assertEquals("The app is not running: what it recorded on the device was not read. Start it, or read it with DTA on the device.", none)
        val filtered = NetworkEmptyHint.of(true, true, false, true, true, noFilter = false, allKinds = true, notRead = true)
        assertEquals("Nothing on this computer matches; what the app recorded on the device was not read. Start it, or read it with DTA on the device.", filtered)
    }

    /** D-429: the list's statement and its search's are one and the same: one mark. */
    @Test
    fun `the not running mark is shown once after a search`() {
        val scope = io.yamsergey.dta.protocol.network.HistoryScope(false, 1, deviceNotRead = true, notRead = "the app is not running: this is the copy")
        val list = io.yamsergey.dta.present.Statements.forScope(scope)
        val search = io.yamsergey.dta.present.Statements.forScope(scope.copy(notRead = "the app is not running: this is the copy, asked later"))
        assertEquals(list, networkMarks(list, search))
        assertEquals(list, networkMarks(emptyList(), list), "a search alone still says it")
    }
}
