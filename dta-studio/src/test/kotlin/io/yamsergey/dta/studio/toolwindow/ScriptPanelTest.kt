package io.yamsergey.dta.studio.toolwindow

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptStatus
import io.yamsergey.dta.protocol.ops.ClientKind
import io.yamsergey.dta.studio.ContextController
import io.yamsergey.dta.studio.DaemonSession
import io.yamsergey.dta.studio.network.ScriptNames
import io.yamsergey.dta.testing.TestDaemon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.awt.Component
import java.awt.Container
import javax.swing.JButton
import javax.swing.JLabel

/**
 * 079 US5: the Script tab keeps its buttons and status lines and adds "Changed in this run" (up to 20
 * rows, then the rest counted, a link to Network filtered by the script) and the read-only "Source"
 * (20 lines, then "Show all N lines"; Open in Editor), against a daemon that answers canned operations.
 */
class ScriptPanelTest : BasePlatformTestCase() {
    private val daemon = TestDaemon()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = DaemonSession(connect = { daemon.connect(ClientKind.IDE) }, scope = scope)
    private val context = ContextController(session.state, scope)
    private val shown = mutableListOf<String>()

    override fun tearDown() {
        try { scope.cancel(); daemon.close() } finally { super.tearDown() }
    }

    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())

    private fun texts(p: Component) = all(p).mapNotNull { (it as? JLabel)?.text ?: (it as? JButton)?.text }.filter { it.isNotEmpty() }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!check()) { check(System.currentTimeMillis() < end) { "timed out: $what" }; UIUtil.dispatchAllInvocationEvents(); Thread.sleep(20) }
    }

    private fun touched(n: Int) = (1..n).map {
        HttpEntry("r1-1:$it", "r1-1", 1_700_000_000_000 + it * 1000L, "okhttp3", method = "GET", url = "http://127.0.0.1:8090/weather/places?q=o$it", state = HttpState.COMPLETE, status = 200,
            intervention = InterventionRecord("ab12cd34ef56", delayMs = 1500, description = "delay the answer to ?q=o$it by 1.5 s"))
    }

    private fun panel(status: ScriptStatus, entries: Int = 3): ScriptPanel {
        daemon.ops.scriptStatus = status
        daemon.ops.listed = { touched(entries) }
        val p = ScriptPanel(project, context, scope, showInNetwork = { shown += it })
        runBlocking { session.start() }
        until("device and app") { context.state.value.device != null && context.state.value.app != null }
        p.show(context.state.value)
        return p
    }

    private val source = (1..25).joinToString("\n") { "// line $it" }

    fun testKeepsTodaysButtonsAndStatusLinesAndAddsChangesAndSource() {
        val p = panel(ScriptStatus(active = true, id = "ab12cd34ef56", source = source, handlers = listOf(ScriptHandler.RESPONSE), invocations = 4, changes = 3,
            notApplied = listOf("not applied to ktor-client (CIO engine) traffic")))
        until("rows") { texts(p).any { it.startsWith("GET /weather/places") } }
        val t = texts(p)
        listOf("Install from File…", "Install Current Editor", "Clear", "Refresh").forEach { assertTrue("$it in $t", it in t) }
        assertTrue(t.toString(), t.any { it == "not applied to ktor-client (CIO engine) traffic" })
        assertTrue(t.any { it.startsWith("Script ab12cd34ef56 active") })
        assertTrue("Changed in this run" in t)
        assertTrue(t.toString(), "GET /weather/places?q=o1" in t || "GET /weather/places?q=o3" in t)
        assertTrue(t.any { it == "✎ delay the answer to ?q=o1 by 1.5 s" } || t.any { it.startsWith("✎ delay the answer") })
        assertTrue("Source" in t)
        assertTrue(t.toString(), "25 lines · read-only" in t)
        val q = daemon.ops.queries.last().second.q
        assertEquals("script:ab12cd34ef56 run:current", q)
    }

    fun testMoreThanTwentyChangesAreCountedAndShowInNetworkSetsTheQuery() {
        val p = panel(ScriptStatus(active = true, id = "ab12cd34ef56", source = "a"), entries = 25)
        until("more") { texts(p).any { it.endsWith("more — Show in Network →") } }
        assertTrue(texts(p).toString(), "5 more — Show in Network →" in texts(p))
        assertEquals(20, texts(p).count { it.startsWith("GET /weather/places") })
        all(p).filterIsInstance<ActionLink>().first { it.text == "5 more — Show in Network →" }.doClick()
        assertEquals(listOf("script:ab12cd34ef56 run:current"), shown)
        all(p).filterIsInstance<ActionLink>().first { it.text == "Show in Network →" }.doClick()
        assertEquals(2, shown.size)
    }

    fun testNothingChangedYetIsOneLine() {
        val p = panel(ScriptStatus(active = true, id = "ab12cd34ef56", source = "a"), entries = 0)
        until("empty") { "Nothing changed yet in this run." in texts(p) }
        assertTrue(texts(p).none { it.startsWith("GET ") })
    }

    fun testSourceIsCutAtTwentyLinesAndShowAllOpensTheRest() {
        val p = panel(ScriptStatus(active = true, id = "ab12cd34ef56", source = source))
        until("link") { texts(p).any { it == "Show all 25 lines" } }
        all(p).filterIsInstance<ActionLink>().first { it.text == "Show all 25 lines" }.doClick()
        assertTrue(texts(p).none { it == "Show all 25 lines" })
    }

    fun testOpenInEditorOpensTheRememberedFileElseAReadOnlyCopy() {
        val p = panel(ScriptStatus(active = true, id = "ab12cd34ef56", source = source))
        until("link") { texts(p).any { it == "Open in Editor" } }
        val link = { all(p).filterIsInstance<ActionLink>().first { it.text == "Open in Editor" } }
        link().doClick()
        val copy = FileEditorManager.getInstance(project).selectedFiles.single()
        assertEquals("script ab12cd34ef56.js", copy.name)
        assertFalse(copy.isWritable)
        assertEquals(source, String(copy.contentsToByteArray()))
        val file = java.io.File.createTempFile("auth", ".js").apply { writeText("var remembered;"); deleteOnExit() }.also { com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, it.canonicalPath) }
        ScriptNames.remember("ab12cd34ef56", file.path)
        link().doClick()
        assertTrue(FileEditorManager.getInstance(project).selectedFiles.single().name.endsWith(".js") && !FileEditorManager.getInstance(project).selectedFiles.single().name.startsWith("script "))
    }
}
