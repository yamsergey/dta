package io.yamsergey.dta.sidecar.ui.rules

import io.yamsergey.dta.present.core.rules.FailMode
import io.yamsergey.dta.present.core.rules.Rule
import io.yamsergey.dta.present.core.rules.RuleAction
import io.yamsergey.dta.present.core.rules.RuleDuration
import io.yamsergey.dta.present.core.rules.RuleScripts
import io.yamsergey.dta.present.core.rules.RuleTarget
import io.yamsergey.dta.present.core.rules.TargetKind
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import io.yamsergey.dta.sidecar.link.LinkState
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The rules list and its actions (feature 081, US3), over canned scripts. */
class RulesModelTest {

    private val api = FakeScriptsApi()
    private val note = "Weather isn't running. This is what was recorded; rules apply when it runs again."
    private val pausedNote = "Weather is paused by Android. This is what was recorded; rules apply when it runs again."
    private val model = RulesModel(api, note, pausedNote)
    private val places = RuleTarget(TargetKind.PATH_ANY_QUERY, "http://127.0.0.1:8090/weather/places", "GET")
    private val forecast = RuleTarget(TargetKind.EXACT_URL, "http://127.0.0.1:8090/weather/forecast/oslo", "GET")

    private fun add(id: String, rule: Rule, enabled: Boolean = true, changes: Long = 0) = api.put(
        ScriptInfo(id = id, name = RuleScripts.name(rule), origin = ScriptOrigin.RULE, enabled = enabled, persisted = true, changes = changes),
        RuleScripts.generate(rule),
    )

    @Test
    fun `rule rows say the action, the target, the duration and the hits`() {
        add("a", Rule(places, RuleAction.Delay(1500)), changes = 3)
        add("b", Rule(forecast, RuleAction.Error(503), RuleDuration.NEXT_REQUEST), changes = 1)
        add("c", Rule(RuleTarget(TargetKind.HOST, "http://127.0.0.1:8090/"), RuleAction.Slow(51_200)), enabled = false)
        model.refresh()
        val rows = model.state.rows
        assertEquals(listOf("Delay 1.5 s", "Error 503", "Slow network 50 KB/s"), rows.map { it.title })
        assertEquals("GET /weather/places · until turned off · 3 hits", rows[0].detail)
        assertEquals("GET /weather/forecast/oslo · next request · 1 hit", rows[1].detail)
        assertEquals("host 127.0.0.1:8090 · until turned off · 0 hits", rows[2].detail)
        assertEquals(listOf(true, false, false), rows.map { it.enabled }, "the next-request rule that acted is already off")
    }

    @Test
    fun `every script of the app is listed, one that is not a rule as a script with its name and hits`() {
        add("a", Rule(places, RuleAction.Delay(1500)))
        api.put(ScriptInfo(id = "u", name = "mine", origin = ScriptOrigin.USER, changes = 2), "function onRequest(r){}")
        api.put(ScriptInfo(id = "h", name = "hand edited", origin = ScriptOrigin.RULE, enabled = false), "function onRequest(r){}")
        model.refresh()
        val rows = model.state.rows
        assertEquals(listOf("a", "u", "h"), rows.map { it.id })
        assertEquals(listOf("Delay 1.5 s", "mine", "hand edited"), rows.map { it.title })
        assertEquals(listOf("user script · 2 hits", "user script · 0 hits"), rows.drop(1).map { it.detail })
        assertEquals(listOf(false, true, true), rows.map { it.isScript })
        assertEquals("1 rule on · delay · 1 script on", model.state.bar)
    }

    @Test
    fun `a script switches as a rule does, is not removed from here, and Turn all off leaves it`() {
        api.put(ScriptInfo(id = "u", name = "mine", origin = ScriptOrigin.USER), "function onRequest(r){}")
        model.refresh()
        assertEquals("1 script on", model.state.bar)
        assertNull(model.setEnabled("u", false))
        assertNull(model.state.bar)
        assertNull(model.remove("u"))
        assertEquals(listOf("enable u false"), api.calls)
    }

    @Test
    fun `a rule whose script was replaced by hand is read again`() {
        add("a", Rule(places, RuleAction.Delay(1500)))
        model.refresh()
        api.put(api.scripts.getValue("a").copy(installedAtMs = 5, name = "by hand"), "function onRequest(r){}")
        model.refresh()
        assertEquals("by hand", model.state.rows.single().title)
    }

    @Test
    fun `the bar counts the rules that are on and names their kinds`() {
        assertNull(model.state.bar, "no rule on: no bar")
        add("a", Rule(places, RuleAction.Delay(1500)))
        add("b", Rule(forecast, RuleAction.Error(503)))
        add("c", Rule(places, RuleAction.Delay(3000)), enabled = false)
        model.refresh()
        assertEquals("2 rules on · delay, error", model.state.bar)
        api.enable("b", false)
        model.refresh()
        assertEquals("1 rule on · delay", model.state.bar)
    }

    @Test
    fun `a switch enables or disables the script`() {
        add("a", Rule(places, RuleAction.Delay(1500)), enabled = false)
        model.refresh()
        assertNull(model.setEnabled("a", true))
        assertEquals("enable a true", api.calls.last())
        assertTrue(model.state.rows.single().enabled)
        assertNull(model.setEnabled("a", false))
        assertEquals("enable a false", api.calls.last())
    }

    @Test
    fun `turn all off disables every rule that is on and nothing else`() {
        add("a", Rule(places, RuleAction.Delay(1500)))
        add("b", Rule(forecast, RuleAction.Error(503)))
        add("c", Rule(places, RuleAction.Delay(3000)), enabled = false)
        api.put(ScriptInfo(id = "u", name = "mine", origin = ScriptOrigin.USER), "function onRequest(r){}")
        model.refresh()
        api.calls.clear()
        assertNull(model.turnAllOff())
        assertEquals(listOf("enable a false", "enable b false"), api.calls)
        assertTrue(api.scripts.getValue("u").enabled, "a script of the user is not a rule")
        assertEquals("1 script on", model.state.bar)
    }

    @Test
    fun `a rule for the next request is turned off after its first hit`() {
        add("b", Rule(forecast, RuleAction.Error(503), RuleDuration.NEXT_REQUEST))
        model.start()
        assertTrue(model.state.rows.single().enabled)
        api.hit("b")
        assertFalse(api.scripts.getValue("b").enabled, "the sidecar turns it off")
        assertEquals("enable b false", api.calls.last())
        assertFalse(model.state.rows.single().enabled)
    }

    @Test
    fun `a next request rule that already acted while the screen was closed is turned off when it is seen`() {
        add("b", Rule(forecast, RuleAction.Error(503), RuleDuration.NEXT_REQUEST), changes = 1)
        model.refresh()
        assertFalse(api.scripts.getValue("b").enabled)
    }

    @Test
    fun `turning a used next request rule on again lets it act once more`() {
        add("b", Rule(forecast, RuleAction.Error(503), RuleDuration.NEXT_REQUEST), enabled = false, changes = 1)
        model.start()
        assertNull(model.setEnabled("b", true))
        assertTrue(api.scripts.getValue("b").enabled, "its old hit does not turn it off at once")
        api.hit("b")
        assertFalse(api.scripts.getValue("b").enabled)
    }

    @Test
    fun `the list follows the changes the app pushes`() {
        model.start()
        assertTrue(model.state.rows.isEmpty())
        val info = api.set("Delay 1.5 s · /weather/places", RuleScripts.generate(Rule(places, RuleAction.Delay(1500))), ScriptOrigin.RULE)
        assertEquals(listOf(info.id), model.state.rows.map { it.id })
        assertEquals("1 rule on · delay", model.state.bar)
        model.stop()
        assertNull(api.listener, "the screen stopped following")
    }

    @Test
    fun `adding a rule installs a script of origin rule with the preset's source and name`() {
        val rule = Rule(places, RuleAction.Fail(FailMode.DROPPED))
        assertNull(model.add(rule))
        assertEquals("set ${RuleScripts.name(rule)}", api.calls.last())
        val stored = api.scripts.values.single()
        assertEquals(ScriptOrigin.RULE, stored.origin)
        assertEquals(rule, RuleScripts.parse(api.sources.getValue(stored.id)))
    }

    @Test
    fun `a removed rule leaves the list`() {
        add("a", Rule(places, RuleAction.Delay(1500)))
        model.refresh()
        assertNull(model.remove("a"))
        assertTrue(model.state.rows.isEmpty())
    }

    @Test
    fun `when the app is not running the rules are shown, read only, and every change is refused with the note`() {
        add("a", Rule(places, RuleAction.Delay(1500)))
        api.recorded = true
        val model = RulesModel(api, note, pausedNote)
        model.refresh()
        assertTrue(model.state.readOnly)
        assertEquals(note, model.state.note)
        assertEquals(note, model.setEnabled("a", false))
        assertEquals(note, model.turnAllOff())
        assertEquals(note, model.add(Rule(places, RuleAction.Delay(1500))))
        assertEquals(note, model.remove("a"))
        assertTrue(api.calls.isEmpty(), "nothing was asked of a stopped app: ${api.calls}")
        assertNotNull(model.state.rows.singleOrNull())
    }

    @Test
    fun `a paused app is said to be paused, not stopped`() {
        add("a", Rule(places, RuleAction.Delay(1500)))
        api.recorded = true
        api.paused = true
        model.refresh()
        assertEquals(pausedNote, model.state.note)
        assertEquals(pausedNote, model.setEnabled("a", false))
    }

    @Test
    fun `a stalled app is said not to have answered`() {
        val model = RulesModel(api, note, pausedNote, "did not answer")
        assertEquals("not answering", rulesAppState(LinkState.PAUSED, silent = true))
        assertEquals("did not answer", model.awayNote(LinkState.PAUSED, silent = true))
        assertEquals(true to "did not answer", model.shown(LinkState.PAUSED, silent = true))
        api.recorded = true; api.paused = true; api.silent = true
        model.refresh()
        assertEquals("did not answer", model.state.note)
    }

    @Test
    fun `the Rules title says paused for a paused app`() {
        assertEquals("running", rulesAppState(LinkState.RUNNING))
        assertEquals("paused by Android", rulesAppState(LinkState.PAUSED))
        assertEquals("not running", rulesAppState(LinkState.NOT_RUNNING))
    }

    @Test
    fun `a failing call is told in words`() {
        add("a", Rule(places, RuleAction.Delay(1500)))
        model.refresh()
        api.failure = IllegalStateException("the app did not answer")
        assertEquals("the app did not answer", model.setEnabled("a", false))
    }

    @Test
    fun `the away note is what the app's live state says, on open and after every change`() {
        assertEquals(pausedNote, model.awayNote(LinkState.PAUSED), "opened while paused")
        assertEquals(null, model.awayNote(LinkState.RUNNING))
        assertEquals(note, model.awayNote(LinkState.NOT_RUNNING), "killed again")
        assertEquals(null, model.awayNote(LinkState.RUNNING))
        assertEquals(null, model.awayNote(LinkState.CONNECTING), "not known yet: nothing is said")
    }


    @Test
    fun `the rules screen is read only as soon as the app is away, before the list is read again`() {
        model.refresh()
        assertEquals(false to null, model.shown(LinkState.RUNNING))
        assertEquals(true to pausedNote, model.shown(LinkState.PAUSED))
        assertEquals(true to note, model.shown(LinkState.NOT_RUNNING))
    }

    @Test
    fun `a switch shows what the model holds until the app answered, as the title does`() {
        val screen = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/rules/RulesScreen.kt").readText()
        assertTrue("onChange { on -> set(row.enabled); change { rules.setEnabled(row.id, on) } }" in screen)
        assertTrue("rules.shown(appState(), session.link.status.silent)" in screen)
        val network = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/network/NetworkScreen.kt").readText()
        assertTrue("rulesScreen?.render()" in network.substringAfter("fun onStatus(").substringBefore("fun onBack"))
    }

    @Test
    fun `putting a switch back stops the movement the tap started`() {
        val kit = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/kit/M3Switch.kt").readText()
        assertTrue("moving?.cancel()" in kit.substringAfter("fun set(checked: Boolean)").substringBefore("override fun onMeasure"))
    }
}
