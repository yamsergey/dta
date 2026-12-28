package io.yamsergey.dta.sidecar.ui.rules

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** D-400: a rule arriving while the list is shown rebuilds its rows; a tap before the next frame found none of them. */
class RulesLaidOutTest {
    /** The Android views have no JVM harness: read from the source. */
    @Test
    fun `rows built again are laid out at once`() {
        val screen = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/rules/RulesScreen.kt").readText()
        val built = screen.substringAfter("list.removeAllViews()").substringBefore("private fun change(")
        assertTrue("view.layOutNow()" in built)
    }
}
