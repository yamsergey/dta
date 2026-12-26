package io.yamsergey.dta.sidecar.ui.rules

import io.yamsergey.dta.present.core.rules.Rule
import io.yamsergey.dta.present.core.rules.RuleAction
import io.yamsergey.dta.present.core.rules.RuleDuration
import io.yamsergey.dta.present.core.rules.RuleTarget
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A rule that cannot reach some of the app's traffic says so wherever it is shown, in the plugin's words (feature 034). */
class RulesDegradedTest {
    private val gap = "not applied to ktor-client (CIO engine) traffic"
    private val line = "\u25b2 degraded \u00b7 $gap"
    private val rule = Rule(RuleTarget(io.yamsergey.dta.present.core.rules.TargetKind.HOST, "api.example.test"), RuleAction.Delay(3_000), RuleDuration.UNTIL_OFF)

    @Test
    fun `a rule that cannot reach an engine says it on its row, on the screen and when it is added`() {
        val api = FakeScriptsApi().apply { notReached = listOf(gap) }
        val model = RulesModel(api, "not running", "paused")
        val added = ArrayList<String>()
        assertEquals(null, model.add(rule) { added += it })
        assertEquals(listOf(line), added)
        assertEquals(listOf(line), model.state.rows.single().degraded)
        assertEquals(listOf(line), model.state.degraded)
        model.add(rule)
        assertEquals(listOf(line), model.state.degraded, "once, whatever the number of rules")
        model.turnAllOff()
        assertTrue(model.state.degraded.isEmpty())
        assertTrue(model.state.rows.all { it.degraded.isEmpty() })
    }

    @Test
    fun `nothing is said when every library is reached`() {
        val model = RulesModel(FakeScriptsApi(), "not running", "paused")
        val added = ArrayList<String>()
        model.add(rule) { added += it }
        assertTrue(added.isEmpty())
        assertTrue(model.state.degraded.isEmpty())
    }

    @Test
    fun `the screen and the sheet draw it`() {
        val ui = "src/main/kotlin/io/yamsergey/dta/sidecar/ui/rules/"
        val screen = File(ui + "RulesScreen.kt").readText()
        assertTrue("s.degraded" in screen && "row.degraded" in screen)
        assertTrue("Toast" in File(ui + "AddRuleSheet.kt").readText().substringAfter("private fun turnOn()"))
    }
}
