package io.yamsergey.dta.studio.toolwindow

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.DaemonSession
import io.yamsergey.dta.studio.layout.LayoutController
import io.yamsergey.dta.studio.layout.LayoutViewState
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** 079 US6: the Layout view of a paused app is the paused empty state (screen and views), not "Capture failed". */
class LayoutPausedTest : BasePlatformTestCase() {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)

    override fun tearDown() {
        try { scope.cancel(); daemon.close() } finally { super.tearDown() }
    }

    fun testAPausedAppIsOneEmptyStateWithTheMascotAndNoCaptureError() {
        val panel = LayoutPanel(project, LayoutController(context, scope), scope)
        panel.show(LayoutViewState(device = "emulator-5554", app = "com.example.shop", paused = true))
        assertTrue(panel.pausedShown)
        assertEquals("The app is paused by Android in the background. Its screen and views come back when you open the app.", panel.pausedState.text)
        assertEquals("Network history stays readable meanwhile.", panel.pausedState.hint)
        assertTrue(panel.pausedState.mascotShown)
        assertFalse(panel.statusLabel.text.orEmpty().contains("Capture failed"))
        panel.show(LayoutViewState(device = "emulator-5554", app = "com.example.shop", paused = false))
        assertFalse(panel.pausedShown)
    }
}
