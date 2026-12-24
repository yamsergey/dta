package io.yamsergey.dta.studio.toolwindow

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.DaemonSession
import io.yamsergey.dta.studio.timeline.TimelineController
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Feature 080: the Timeline tab shows the off card while the switch is off, the Timeline once it is on, and the click on Turn On asks for the switch. */
class TimelineTabCardTest : BasePlatformTestCase() {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun tearDown() {
        try { scope.cancel(); daemon.close() } finally { super.tearDown() }
    }

    private fun panel(on: Boolean, turnOn: () -> Unit = {}): TimelinePanel {
        val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
        val timeline = TimelineController(ContextController(session.state, scope), scope, enabled = on)
        return TimelinePanel(timeline, scope, {}, {}, {}, { _, _, _ -> }, turnOn = turnOn, switchOn = on)
    }

    fun `test off shows the off card, on shows the timeline, off again shows the off card`() {
        val p = panel(on = false)
        assertEquals("off", p.card)
        p.showSwitch(true)
        assertEquals("body", p.card) // no app chosen: the tab's own "Choose an app" line, not the wait
        p.showSwitch(false)
        assertEquals("off", p.card)
    }

    fun `test Turn On in the off card asks for the switch`() {
        var asked = 0
        val p = panel(on = false) { asked++ }
        fun find(c: java.awt.Component): javax.swing.AbstractButton? =
            (c as? javax.swing.AbstractButton)?.takeIf { it.name == "turn-on" } ?: (c as? java.awt.Container)?.components?.firstNotNullOfOrNull { find(it) }
        find(p)!!.doClick()
        assertEquals(1, asked)
    }
}
