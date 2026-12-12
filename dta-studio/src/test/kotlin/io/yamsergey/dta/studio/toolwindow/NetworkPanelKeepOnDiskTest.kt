package io.yamsergey.dta.studio.toolwindow

import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.DaemonSession
import io.yamsergey.dta.studio.network.KeepOnDiskToggle
import io.yamsergey.dta.studio.network.NetworkController
import io.yamsergey.dta.studio.network.NetworkStorageController
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.awt.Component
import java.awt.Container
import javax.swing.JScrollPane

/** 076 (fix): the Network tab has the "Keep on disk" switch after Export HAR, it follows the daemon's setting, and the strip is reachable at a short height. */
class NetworkPanelKeepOnDiskTest : BasePlatformTestCase() {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)
    private val network = NetworkController(context, scope)
    private val ide by lazy { runBlocking { daemon.connect(ClientKind.IDE).client } }
    private val storage = NetworkStorageController({ ide }, scope)

    override fun tearDown() {
        try { scope.cancel(); daemon.close() } finally { super.tearDown() }
    }

    private fun panel() = NetworkPanel(project, network, context, scope, storage = storage)

    private fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }

    private fun strip(p: NetworkPanel): ActionToolbar = p.strip

    private fun until(check: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!check()) { check(System.currentTimeMillis() < end) { "timed out" }; UIUtil.dispatchAllInvocationEvents(); Thread.sleep(20) }
    }

    fun testTheSwitchIsInTheStripAfterExport() {
        val actions = panel().stripActions.getChildren(null).toList()
        val keep = actions.indexOfFirst { it is KeepOnDiskToggle }
        val export = actions.indexOfFirst { it.javaClass.simpleName == "ExportMenu" }
        assertTrue("export=$export keep=$keep", export >= 0 && keep == export + 1)
        assertEquals("Keep on disk", actions[keep].templatePresentation.text)
    }

    fun testItFollowsTheDaemonsSetting() {
        val p = panel()
        val toggle = p.stripActions.getChildren(null).filterIsInstance<KeepOnDiskToggle>().single()
        storage.follow()
        until { storage.state.value.watching }
        assertFalse(toggle.isSelected(TestActionEvent.createTestEvent(toggle)))
        runBlocking { daemon.connect(ClientKind.IDE).client.call("network.storage.set", buildJsonObject { put("keepOnDisk", true) }) }
        until { toggle.isSelected(TestActionEvent.createTestEvent(toggle)) }
        runBlocking { daemon.connect(ClientKind.IDE).client.call("network.storage.set", buildJsonObject { put("keepOnDisk", false) }) }
        until { !toggle.isSelected(TestActionEvent.createTestEvent(toggle)) }
    }

    // D-192: what does not fit at a short height is behind the toolbar's own overflow button, not behind a scroll pane that shows no bar.
    fun testTheStripKeepsAnOverflowButtonAtAShortHeight() {
        val p = panel()
        p.setSize(900, 260)
        layout(p)
        val bar = strip(p).component
        assertNull("no scroll pane around the strip", UIUtil.getParentOfType(JScrollPane::class.java, bar))
        assertNotSame("the strip does not use the no-wrap layout", com.intellij.openapi.actionSystem.toolbarLayout.ToolbarLayoutStrategy.NOWRAP_STRATEGY, strip(p).layoutStrategy)
        assertTrue("the strip is laid out within its parent: height ${bar.height} of ${bar.parent.height}", bar.height <= bar.parent.height)
    }
}
