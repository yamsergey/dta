package io.yamsergey.dta.studio.script

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.DaemonSession
import io.yamsergey.dta.studio.toolwindow.ScriptPanel
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.awt.Component
import java.awt.Container
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JLabel
import javax.swing.text.JTextComponent

/**
 * Spec 081 T007: the Script tab as a list, against a daemon that answers canned operations: a row per script in run order with
 * its name, origin, switch and hits this run; a rule's row shows its target and action; "Turn all rules off" turns off the rules only.
 */
class ScriptTabListTest : BasePlatformTestCase() {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)
    private val shown = mutableListOf<String>()

    override fun tearDown() {
        try { scope.cancel(); daemon.close() } finally { super.tearDown() }
    }

    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())

    private fun texts(p: Component) = all(p).flatMap { c ->
        when (c) {
            is JLabel -> listOf(c.text)
            is JButton -> listOf(c.text)
            is JTextComponent -> listOf(c.text)
            else -> emptyList()
        }
    }.filterNotNull().filter { it.isNotEmpty() }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!check()) { check(System.currentTimeMillis() < end) { "timed out: $what" }; UIUtil.dispatchAllInvocationEvents(); Thread.sleep(20) }
    }

    private fun rule(kind: String, value: String, action: String, duration: String = "untilOff") =
        """// dta-rule {"v":1,"target":{"kind":"$kind","method":"GET","value":"$value"},"action":$action,"duration":"$duration"}
function onRequest(req){ if(!match(req)) return; }"""

    private val user = ScriptInfo("u1u1u1u1u1u1", "auth.js", ScriptOrigin.USER, enabled = true, installedAtMs = 1_700_000_000_000, persisted = true, changes = 1, invocations = 4)
    private val delay = ScriptInfo("r1r1r1r1r1r1", "Delay 1.5 s · /weather/places", ScriptOrigin.RULE, enabled = true, installedAtMs = 1_700_000_001_000, persisted = true, changes = 3)
    private val error = ScriptInfo("r2r2r2r2r2r2", "Error 503 · /weather/alerts", ScriptOrigin.RULE, enabled = true, installedAtMs = 1_700_000_002_000, persisted = true)

    private fun touched(scriptId: String, n: Int) = (1..n).map {
        HttpEntry("r1-1:$it", "r1-1", 1_700_000_000_000 + it * 1000L, "okhttp3", method = "GET", url = "http://127.0.0.1:8090/weather/places?q=o$it", state = HttpState.COMPLETE, status = 200,
            interventions = listOf(InterventionRecord(scriptId, "n", delayMs = 1500, description = "delay the answer to ?q=o$it by 1.5 s")))
    }

    /** A user script and two rules, in that order. */
    private fun panel(): ScriptPanel {
        daemon.ops.scripts = listOf(user, delay, error)
        daemon.ops.scriptSources[user.id] = "function onRequest(r) {}"
        daemon.ops.scriptSources[delay.id] = rule("pathAnyQuery", "http://127.0.0.1:8090/weather/places", """{"kind":"delay","ms":1500}""")
        daemon.ops.scriptSources[error.id] = rule("exactUrl", "http://127.0.0.1:8090/weather/alerts", """{"kind":"error","status":503}""", "nextRequest")
        daemon.ops.listed = { touched(user.id, 1) }
        val p = ScriptPanel(project, context, scope, showInNetwork = { shown += it }, refreshMs = 60_000)
        runBlocking { session.start() }
        until("device and app") { context.state.value.device != null && context.state.value.app != null }
        p.show(context.state.value)
        until("rows") { texts(p).any { it == "3 hits" } }
        return p
    }

    private fun switchOf(p: Component, id: String) = all(p).filterIsInstance<JCheckBox>().single { it.name == "script-switch-$id" }

    private fun button(p: Component, text: String) = all(p).filterIsInstance<JButton>().single { it.text == text }

    fun testARowPerScriptInRunOrderWithNameOriginSwitchAndHits() {
        val p = panel()
        val t = texts(p)
        assertTrue(t.toString(), "3 scripts · 3 on" in t)
        val names = all(p).filterIsInstance<JLabel>().filter { it.name?.startsWith("script-name-") == true }.map { it.text }
        assertEquals(listOf("auth.js", "Delay 1.5 s · /weather/places", "Error 503 · /weather/alerts"), names)
        assertEquals(listOf("user", "rule", "rule"), all(p).filterIsInstance<JLabel>().filter { it.name?.startsWith("script-origin-") == true }.map { it.text })
        assertEquals(listOf("1 hit", "3 hits", "no hits"), all(p).filterIsInstance<JLabel>().filter { it.name?.startsWith("script-hits-") == true }.map { it.text })
        assertTrue(listOf(user, delay, error).all { switchOf(p, it.id).isSelected })
    }

    fun testARulesRowShowsItsTargetAndAction() {
        val p = panel()
        until("rule lines") { all(p).any { it.name == "script-rule-${error.id}" } }
        fun line(id: String) = (all(p).single { it.name == "script-rule-$id" } as JTextComponent).text
        assertEquals("GET /weather/places → delay 1.5 s · until turned off", line(delay.id))
        assertEquals("GET /weather/alerts → error 503 · next request", line(error.id))
        assertTrue("a user script has no rule line", all(p).none { it.name == "script-rule-${user.id}" })
    }

    fun testTheSwitchTurnsOneScriptOffAndOn() {
        val p = panel()
        switchOf(p, delay.id).doClick()
        until("off at the app") { daemon.ops.scripts.single { it.id == delay.id }.enabled.not() }
        assertTrue(daemon.ops.scripts.single { it.id == user.id }.enabled)
        until("the row follows") { !switchOf(p, delay.id).isSelected && "3 scripts · 2 on" in texts(p) }
        switchOf(p, delay.id).doClick()
        until("on again") { daemon.ops.scripts.single { it.id == delay.id }.enabled }
    }

    fun testTurnAllRulesOffTurnsOffTheRulesAndLeavesTheUserScript() {
        val p = panel()
        assertTrue(button(p, "Turn all rules off").isEnabled)
        button(p, "Turn all rules off").doClick()
        until("rules off") { daemon.ops.scripts.filter { it.origin == ScriptOrigin.RULE }.none { it.enabled } }
        assertTrue("the user script stays on", daemon.ops.scripts.single { it.id == user.id }.enabled)
        until("the button rests") { !button(p, "Turn all rules off").isEnabled }
        assertTrue(switchOf(p, user.id).isSelected)
        assertFalse(switchOf(p, delay.id).isSelected)
        assertEquals("3 scripts · 1 on", texts(p).first { it.endsWith(" on") })
    }

    fun testAFailedActionIsStatedAndTheNextOneThatWorksClearsIt() {
        val p = panel()
        val before = daemon.ops.scripts
        daemon.ops.scripts = emptyList()
        // The script is gone at the app: turning it on fails and says so.
        switchOf(p, delay.id).doClick()
        until("the failure is stated") { all(p).filterIsInstance<JLabel>().any { it.foreground == io.yamsergey.dta.studio.ui.DtaColors.of("status-server") && it.text.orEmpty().contains(delay.id.take(4)) || (it.foreground == io.yamsergey.dta.studio.ui.DtaColors.of("status-server") && !it.text.isNullOrEmpty()) } }
        daemon.ops.scripts = before
        button(p, "Turn all rules off").doClick()
        until("the next action that works clears it") { all(p).filterIsInstance<JLabel>().none { it.foreground == io.yamsergey.dta.studio.ui.DtaColors.of("status-server") && !it.text.isNullOrEmpty() } }
    }

    fun testSelectingARowShowsWhatThatScriptChanged() {
        val p = panel()
        until("first script's changes") { daemon.ops.queries.any { it.second.q == "script:${user.id} run:current" } }
        daemon.ops.listed = { touched(delay.id, 2) }
        val row = all(p).single { it.name == "script-row-${delay.id}" }
        row.dispatchEvent(java.awt.event.MouseEvent(row, java.awt.event.MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(), 0, 5, 5, 1, false))
        until("the rule's changes") { daemon.ops.queries.any { it.second.q == "script:${delay.id} run:current" } }
        until("its count") { "2 entries" in texts(p) }
    }

    fun testClearRemovesTheSelectedScript() {
        val p = panel()
        button(p, "Clear").doClick()
        until("removed") { daemon.ops.scripts.map { it.id } == listOf(delay.id, error.id) }
        until("the row goes") { all(p).none { it.name == "script-row-${user.id}" } }
    }

    fun testInstallingTheSameFileAgainReplacesItsScript() {
        val p = panel()
        myFixture.configureByText("mine.js", "function onRequest(r) {}")
        button(p, "Install Current Editor").doClick()
        until("added") { daemon.ops.scriptSetCalls.size == 1 }
        assertEquals(Triple("mine.js", "USER", null), daemon.ops.scriptSetCalls.single())
        val id = daemon.ops.scripts.last().id
        until("remembered and listed") { all(p).any { it.name == "script-row-$id" } }
        button(p, "Install Current Editor").doClick()
        until("replaced") { daemon.ops.scriptSetCalls.size == 2 }
        assertEquals("the same file replaces its script, in place", Triple("mine.js", "USER", id), daemon.ops.scriptSetCalls.last())
        assertEquals(4, daemon.ops.scripts.size)
    }

    fun testALongRuleNameEndsInDotsOnItsRowWithTheWholeNameInTheTooltip() {
        val long = "Delay one and a half seconds on every echo request of the channel fixture, whatever its query says, until it is turned off by hand"
        val p = panel()
        daemon.ops.scripts = listOf(user, delay.copy(name = long), error)
        button(p, "Refresh").doClick()
        until("renamed") { all(p).filterIsInstance<JLabel>().any { it.text == long } }
        fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }
        for (width in listOf(420, 900, 420)) {
            p.setSize(width, 900)
            repeat(4) { layout(p) }
            val name = all(p).filterIsInstance<JLabel>().single { it.name == "script-name-${delay.id}" }
            assertEquals(long, name.toolTipText)
            val parts = listOf(switchOf(p, delay.id), name) + listOf("origin", "hits").map { part -> all(p).single { it.name == "script-$part-${delay.id}" } }
            val rects = parts.map { javax.swing.SwingUtilities.convertRectangle(it.parent, it.bounds, p) }
            val line = rects.first()
            rects.forEach { r -> assertTrue("$width px: one line, $rects", r.y < line.y + line.height && r.y + r.height > line.y && r.x + r.width <= width) }
            assertTrue("$width px: the name keeps a readable part, ${name.width}", name.width > 100)
        }
    }

    fun testTheRowsFitAt420PxWithoutOverlap() {
        val p = panel()
        until("rule lines") { all(p).any { it.name == "script-rule-${error.id}" } }
        for (width in listOf(420, 900, 420)) {
            p.setSize(width, 900)
            fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }
            repeat(4) { layout(p) }
            val rows = listOf(user, delay, error).map { r -> all(p).single { it.name == "script-row-${r.id}" } }
            val rects = rows.map { javax.swing.SwingUtilities.convertRectangle(it.parent, it.bounds, p) }
            val visible = java.awt.Rectangle(0, 0, width, 900)
            rects.forEachIndexed { i, r ->
                assertTrue("$width px: row $i $r inside $visible", visible.contains(r.x, r.y, 1, 1) && r.x + r.width <= width)
                if (i > 0) assertFalse("$width px: row $i $r overlaps the row above ${rects[i - 1]}", r.intersects(rects[i - 1]))
            }
        }
    }
}
