package io.yamsergey.dta.sidecar.ui.rules

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** While nothing can be changed, "Turn all off" is off as the switches are. */
class TurnAllOffAwayTest {
    @Test
    fun `the button is disabled and faded while the list is read only`() {
        val button = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/rules/RulesScreen.kt").readText()
            .substringAfter("ui.button(\"Turn all off\"").substringBefore("private fun change")
        assertTrue("isEnabled = !s.readOnly" in button)
        assertTrue("alpha = if (s.readOnly) 0.5f else 1f" in button)
    }
}
