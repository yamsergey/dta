package io.yamsergey.dta.sidecar.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Coming back from Settings and tapping the current bottom-bar item build the section's screen again: it takes over what the
 * replaced one had (the Network query, chips and selection), and the replaced one stops following the app.
 */
class SameSectionTest {
    private val show = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()
        .substringAfter("private fun show(s: Section").substringBefore("private fun renderNotices")

    @Test
    fun `the same section built again takes over the replaced screen's state`() {
        val take = show.indexOf("val carried = kept ?: keep().takeIf { s == section }")
        assertTrue(take >= 0, show)
        assertTrue(take < show.indexOf("network = null"), "taken before the old screen is dropped")
        assertTrue("NetworkScreen(this, session, widthDp, carried as? NetworkScreen.Kept" in show)
    }

    @Test
    fun `the replaced screen is hidden first, whichever section comes`() {
        assertTrue(show.indexOf("network?.onHidden()") in 0 until show.indexOf("network = null"))
        assertTrue("if (s != section) {" !in show, "the old screen is dropped also when the section stays")
    }

    @Test
    fun `the Network query and chips are kept while another section is shown`() {
        val stash = show.indexOf("network?.keep()?.let { networkList = it.listOnly() }")
        assertTrue(stash in 0 until show.indexOf("network = null"), show)
        assertTrue("?: networkList.takeIf { s == Section.NETWORK }" in show)
        // And through a day and night change made while another section is shown.
        val activity = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()
        assertTrue("Retained(keep(), networkList)" in activity)
        assertTrue("networkList = retained?.networkList" in activity)
    }
}
