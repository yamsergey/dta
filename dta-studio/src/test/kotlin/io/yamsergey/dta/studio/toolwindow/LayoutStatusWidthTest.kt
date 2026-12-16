package io.yamsergey.dta.studio.toolwindow

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.DaemonSession
import io.yamsergey.dta.studio.layout.LayoutController
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** D-309 (3): a long "Capture failed: ..." line asks no width of the Layout panes: it ends in an ellipsis with the whole text as its tooltip. */
class LayoutStatusWidthTest : BasePlatformTestCase() {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)

    override fun tearDown() {
        try { scope.cancel(); daemon.close() } finally { super.tearDown() }
    }

    fun testTheStatusLineAsksNoWidthAndKeepsItsWholeTextAsTheTooltip() {
        val panel = LayoutPanel(project, LayoutController(context, scope), scope)
        val text = "Capture failed: " + "the app did not answer in time; ".repeat(12)
        (panel.statusLabel as? io.yamsergey.dta.studio.ui.FitLabel)?.show(text) ?: panel.statusLabel.setText(text)
        assertEquals(0, panel.statusLabel.minimumSize.width)
        assertEquals(text, panel.statusLabel.toolTipText)
    }
}
