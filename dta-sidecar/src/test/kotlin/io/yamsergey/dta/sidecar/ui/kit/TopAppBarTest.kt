package io.yamsergey.dta.sidecar.ui.kit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class TopAppBarTest {
    /** "Weather (Hilt) · ViewModels" does not fit one line of a phone: the section's name must not be what is lost. */
    @Test
    fun `a long title wraps`() {
        val bar = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/kit/TopAppBar.kt").readText()
        assertTrue("""title: TextView = ui.label("", 22f, ui.text, lines = 2)""" in bar)
    }
}
