package io.yamsergey.dta.sidecar.bridge

import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertEquals

/** The labels on a long press of the app's icon (FR-070, US7): "DTA · …", and Rules with the number on. */
class SidecarShortcutsTest {
    private val strings = File(System.getProperty("dta.sidecar.res"), "values/strings.xml").readText()

    private fun string(name: String): String =
        Regex("""<string name="$name">([^<]*)</string>""").find(strings)!!.groupValues[1]

    @Test
    fun `the four labels name DTA`() {
        assertEquals("DTA · Network", string("dta_sidecar_shortcut_network"))
        assertEquals("DTA · Data", string("dta_sidecar_shortcut_data"))
        assertEquals("DTA · Capture screen", string("dta_sidecar_shortcut_capture"))
        assertEquals("DTA · Rules", string("dta_sidecar_shortcut_rules"))
        assertEquals("DTA · Rules (%1\$d on)", string("dta_sidecar_shortcut_rules_on"))
    }

    @Test
    fun `the number is of what is on, rules and scripts, as the Rules screen counts`() {
        fun script(id: String, origin: ScriptOrigin, enabled: Boolean) = ScriptInfo(id = id, name = id, origin = origin, enabled = enabled)
        val scripts = listOf(
            script("a", ScriptOrigin.RULE, true),
            script("b", ScriptOrigin.RULE, false),
            script("c", ScriptOrigin.USER, true),
            script("d", ScriptOrigin.RULE, true),
        )
        assertEquals(3, SidecarShortcuts.rulesOn(scripts))
    }

    @Test
    fun `only the Rules shortcut carries the number, and none when no rule is on`() {
        val rules = SidecarShortcuts.all.single { it.id == "rules" }
        val network = SidecarShortcuts.all.single { it.id == "network" }
        val text = { id: Int, on: Int? -> "$id:${on ?: ""}" }
        assertEquals("${rules.label}:", SidecarShortcuts.label(rules, 0, text))
        assertEquals("${io.yamsergey.dta.sidecar.R.string.dta_sidecar_shortcut_rules_on}:2", SidecarShortcuts.label(rules, 2, text))
        assertEquals("${network.label}:", SidecarShortcuts.label(network, 2, text))
    }

    @Test
    fun `Capture screen on the app's icon captures, once`() {
        assertTrue(io.yamsergey.dta.sidecar.ui.asksForCapture("capture", restored = false, fromRecents = false))
        assertFalse(io.yamsergey.dta.sidecar.ui.asksForCapture("capture", restored = true, fromRecents = false), "a recreate does not capture again")
        assertFalse(io.yamsergey.dta.sidecar.ui.asksForCapture("capture", restored = false, fromRecents = true), "nor does coming back from Recents")
        assertFalse(io.yamsergey.dta.sidecar.ui.asksForCapture("layout", restored = false, fromRecents = false))
        val activity = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/MainActivity.kt").readText()
        assertEquals(2, Regex("""asksForCapture\(""").findAll(activity).count(), "a new task and a shown one")
        assertEquals(2, Regex("""layout\?\.capture\(\)""").findAll(activity).count())
    }

    @Test
    fun `the Rules shortcut has the rules icon`() {
        assertEquals(io.yamsergey.dta.sidecar.R.drawable.dta_sidecar_ic_schedule, SidecarShortcuts.all.single { it.id == "rules" }.icon)
    }
}
