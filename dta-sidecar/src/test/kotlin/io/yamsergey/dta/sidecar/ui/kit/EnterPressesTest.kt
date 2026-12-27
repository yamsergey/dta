package io.yamsergey.dta.sidecar.ui.kit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A hardware Enter goes to the keyboard app first, which can keep its press back or hand it over after its release: the
 * window then sees a release alone, or before its press. Each press acts once, on whichever half comes first.
 */
class EnterPressesTest {
    /** How often the events, each named by the time its key went down, act. */
    private fun acted(vararg downTimes: Long): Int = EnterPresses().let { e -> downTimes.count { e.first(it) } }

    @Test
    fun `a press and its release act once`() = assertEquals(1, acted(10, 10))

    @Test
    fun `a release whose press never came still acts`() {
        // Seen on emulator-5556: an Enter refused (press, release), then of the next one only the release.
        assertEquals(2, acted(10, 10, 20))
    }

    @Test
    fun `a release that comes before its press acts once`() = assertEquals(2, acted(10, 10, 20, 20))

    @Test
    fun `the address field takes Enter from the key itself, and the keyboard's button as before`() {
        val field = File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/rules/AddRuleSheet.kt").readText()
            .substringAfter("addressField = this").substringBefore("}, ui.matchWidth())")
        val key = field.substringAfter("setOnKeyListener")
        assertTrue("enter.first(event.downTime)" in key && "KEYCODE_NUMPAD_ENTER" in key && "enterTurnsOn()" in key, field)
        assertTrue("enterTurnsOn()" in field.substringAfter("setOnEditorActionListener").substringBefore("\n"), field)
    }
}
