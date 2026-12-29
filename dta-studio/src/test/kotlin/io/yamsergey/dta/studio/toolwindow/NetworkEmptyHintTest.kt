package io.yamsergey.dta.studio.toolwindow

import kotlin.test.assertTrue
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
        assertEquals("Not running: its device history was not read. Start it, or read it with DTA on the device.", none)
        val filtered = NetworkEmptyHint.of(true, true, false, true, true, noFilter = false, allKinds = true, notRead = true)
        assertEquals("No match here; the device history was not read. Start the app, or read it with DTA there.", filtered)
        // The footer of a 900 px tool window holds about 93 characters before it cuts the way to read the rest.
        assertTrue(none.length <= 93 && filtered.length <= 93, "${none.length}, ${filtered.length}")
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

    /** D-441: at a narrow width the footer ends the hint with an ellipsis: the whole words are on hover, as the caption's are. */
    @Test
    fun `the whole hint is the label's tooltip, and no hint has none`() {
        val label = javax.swing.JLabel()
        val text = NetworkEmptyHint.of(hasApp = true, online = true, loading = false, rowsEmpty = true, noSaved = true, noFilter = true, allKinds = true, notRead = true)
        NetworkEmptyHint.show(label, text)
        assertEquals(text, label.text)
        assertEquals(text, label.toolTipText)
        NetworkEmptyHint.show(label, "")
        assertEquals(null, label.toolTipText)
    }
}
