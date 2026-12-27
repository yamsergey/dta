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
    fun `a field acts on Enter only through onEnter, which takes the keyboard's button and the key once per press`() {
        val sources = File("src/main").walk().filter { it.extension == "kt" || it.extension == "java" }.toList()
        val helper = sources.single { it.name == "EnterPresses.kt" }.readText().substringAfter("fun EditText.onEnter(")
        assertTrue("setOnEditorActionListener { _, _, _ -> act(); true }" in helper, helper)
        assertTrue("presses.first(event.downTime)" in helper && "KEYCODE_NUMPAD_ENTER" in helper && "setOnKeyListener" in helper, helper)
        // A field that listens on its own would miss or repeat a hardware Enter.
        val own = sources.filter { it.name != "EnterPresses.kt" && Regex("setOnEditorActionListener|setOnKeyListener|KEYCODE_(NUMPAD_)?ENTER").containsMatchIn(it.readText()) }
        assertEquals(emptyList(), own.map { it.name })
        val field = sources.single { it.name == "AddRuleSheet.kt" }.readText().substringAfter("addressField = this").substringBefore("}, ui.matchWidth())")
        assertTrue("onEnter(enter) { enterTurnsOn() }" in field, field)
    }
}
