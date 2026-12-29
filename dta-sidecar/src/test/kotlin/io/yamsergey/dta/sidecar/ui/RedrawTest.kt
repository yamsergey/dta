package io.yamsergey.dta.sidecar.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D-400 beyond the Messages page: what else a screen rebuilds while it is shown. */
class RedrawTest {
    @Test
    fun `the same content is left alone, new content is drawn and laid out at once`() {
        val done = ArrayList<String>()
        val redraw = Redraw { done += "laid out" }
        redraw.of(listOf("a")) { done += "drawn a" }
        redraw.of(listOf("a")) { done += "drawn a again" }
        redraw.of(listOf("b")) { done += "drawn b" }
        assertEquals(listOf("drawn a", "laid out", "drawn b", "laid out"), done)
    }

    private fun source(path: String) = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/$path").readText()

    /** The Android views have no JVM harness: how the entry's tabs and bottom buttons are drawn is read from the sources. */
    @Test
    fun `an entry's tabs and bottom buttons stay through a re-read`() {
        val tabs = source("kit/Tabs.kt").substringAfter("fun set(").substringBefore("fun select(")
        assertTrue("redraw.of(names)" in tabs, tabs)
        val actions = source("network/EntryScreen.kt").substringAfter("private fun renderActions(").substringBefore("private fun copy(")
        assertTrue("actionsDrawn.of(" in actions, actions)
    }
}
