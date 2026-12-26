package io.yamsergey.dta.sidecar.ui.network

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A screen under another takes no focus and is not in the accessibility tree: it is made invisible. */
class CoveredScreensTest {
    @Test
    fun `what the rules and a phone's entry detail cover`() {
        fun shown(rules: Boolean, detail: Boolean, twoPane: Boolean) = Layers.of(rules, detail, twoPane).let { it.screen to it.list }
        assertEquals(true to true, shown(rules = false, detail = false, twoPane = false))
        assertEquals(true to false, shown(rules = false, detail = true, twoPane = false))
        assertEquals(true to true, shown(rules = false, detail = true, twoPane = true))
        assertEquals(false to false, shown(rules = true, detail = true, twoPane = false))
        assertEquals(false to true, shown(rules = true, detail = false, twoPane = true))
        assertEquals(false to false, shown(rules = true, detail = false, twoPane = false))
    }

    @Test
    fun `every way to open and close a level applies it`() {
        val source = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/NetworkScreen.kt").readText()
        for (function in listOf("private fun show(", "fun openRules()", "private fun closeRules()", "private fun closeDetail()")) {
            val body = source.substringAfter(function).substringBefore("\n    }\n")
            assertTrue("cover()" in body, function)
        }
        val cover = source.substringAfter("private fun cover()").substringBefore("\n    }\n")
        assertTrue("View.INVISIBLE" in cover)
        assertTrue("hideSoftInputFromWindow" in cover, "the keyboard of a covered field goes")
    }

    @Test
    fun `the layer that takes the focus instead does not grey itself on a key press`() {
        val ui = "src/main/kotlin/io/yamsergey/dta/sidecar/ui/"
        assertTrue("defaultFocusHighlightEnabled = false" in File(ui + "rules/RulesScreen.kt").readText())
        assertTrue("detailHost.defaultFocusHighlightEnabled = false" in File(ui + "network/NetworkScreen.kt").readText())
    }
}
