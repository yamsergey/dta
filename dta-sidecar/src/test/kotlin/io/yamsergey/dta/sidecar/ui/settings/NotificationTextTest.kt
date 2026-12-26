package io.yamsergey.dta.sidecar.ui.settings

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** With notifications off in the system, the switch beside the text says nothing about what shows: the text does. */
class NotificationTextTest {
    @Test
    fun `it says the switch is kept and nothing shows`() {
        val source = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/settings/SettingsScreen.kt").readText()
        assertTrue("so no notification shows now; the switch is kept for when it is allowed there" in source)
    }
}
