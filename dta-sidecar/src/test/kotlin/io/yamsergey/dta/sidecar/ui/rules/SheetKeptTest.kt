package io.yamsergey.dta.sidecar.ui.rules

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A theme or window size change keeps the Add rule sheet open with its choices. */
class SheetKeptTest {
    private fun read(path: String) = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/$path").readText()
    private val sheet = read("rules/AddRuleSheet.kt")
    private val network = read("network/NetworkScreen.kt")
    private val rulesScreen = read("rules/RulesScreen.kt")
    private val activity = read("MainActivity.kt")

    @Test
    fun `the model gives back the value that was typed`() {
        val m = AddRuleModel.forHttp("GET", "http://a.test/x")
        assertNull(m.customValue)
        m.custom(" 2.5 ")
        assertEquals("2.5", m.customValue)
    }

    @Test
    fun `the sheet hands over its choices and takes them back`() {
        assertTrue("class Kept(val model: AddRuleModel, val from: String?, val customOpen: Boolean, val problem: String, val typingIn: Field? = null, val keyboard: Boolean = false)" in sheet)
        assertTrue("setText(model.customValue.orEmpty())" in sheet)
    }

    @Test
    fun `the Network screen keeps the sheet, of an entry or of the Rules screen`() {
        assertTrue("sheet?.keep()" in network.substringAfter("fun keep()").substringBefore("\n"))
        assertTrue("restore?.sheet?.let" in network)
        assertTrue("AddRuleSheet(" !in rulesScreen, "the Rules screen asks its owner for the sheet")
    }

    @Test
    fun `the old screen's sheet is taken down with its window`() {
        assertTrue("network?.closeSheet()" in activity.substringAfter("private fun show(").substringBefore("network = null"))
        assertTrue("network?.closeSheet()" in activity.substringAfter("override fun onConfigurationChanged").substringBefore("network = null"))
        assertTrue("network?.closeSheet()" in activity.substringAfter("override fun onDestroy").substringBefore("\n    }"))
    }

    @Test
    fun `Enter in the address does what Turn on does`() {
        val field = sheet.substringAfter("addressField = this").substringBefore("}, ui.matchWidth())")
        val enter = field.substringAfter("setOnEditorActionListener").substringBefore("\n")
        assertTrue("enterTurnsOn()" in enter, enter)
        assertTrue("turnOn()" in sheet.substringAfter("private fun enterTurnsOn").substringBefore("\n    }"))
    }
}
