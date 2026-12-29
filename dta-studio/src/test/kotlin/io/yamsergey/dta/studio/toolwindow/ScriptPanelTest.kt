package io.yamsergey.dta.studio.toolwindow

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.UIUtil
import io.yamsergey.dta.protocol.network.HttpEntry
import io.yamsergey.dta.protocol.network.HttpState
import io.yamsergey.dta.protocol.network.InterventionRecord
import io.yamsergey.dta.protocol.network.ScriptHandler
import io.yamsergey.dta.protocol.network.ScriptInfo
import io.yamsergey.dta.protocol.network.ScriptOrigin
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

    private fun texts(p: Component) = all(p).flatMap { c ->
        when (c) {
            is JLabel -> listOf(c.text)
            is JButton -> listOf(c.text)
            is javax.swing.JTable -> (0 until c.rowCount).flatMap { r -> (0 until c.columnCount).map { k -> c.getValueAt(r, k)?.toString() } }
            else -> emptyList()
        }
    }.filterNotNull().filter { it.isNotEmpty() }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!check()) { check(System.currentTimeMillis() < end) { "timed out: $what" }; UIUtil.dispatchAllInvocationEvents(); Thread.sleep(20) }
    }

    private fun touched(n: Int) = (1..n).map {
        HttpEntry("r1-1:$it", "r1-1", 1_700_000_000_000 + it * 1000L, "okhttp3", method = "GET", url = "http://127.0.0.1:8090/weather/places?q=o$it", state = HttpState.COMPLETE, status = 200,
            interventions = listOf(InterventionRecord("ab12cd34ef56", delayMs = 1500, description = "delay the answer to ?q=o$it by 1.5 s")))
    }

    private fun info(id: String = "ab12cd34ef56", name: String = "auth.js", origin: ScriptOrigin = ScriptOrigin.USER, enabled: Boolean = true, handlers: List<ScriptHandler> = emptyList(),
                     invocations: Long = 0, changes: Long = 0, notApplied: List<String> = emptyList()) =
        ScriptInfo(id = id, name = name, origin = origin, enabled = enabled, installedAtMs = 1_700_000_000_000, persisted = true, handlers = handlers, invocations = invocations, changes = changes, notApplied = notApplied)

    /** The tab on one script (as before 081, the list has one row); [source] is what network.script.status answers for it. */
    private fun panel(script: ScriptInfo, source: String = "a", entries: Int = 3, refreshMs: Long = 5_000): ScriptPanel = panelOf(listOf(script to source), entries, refreshMs)

    private fun panelOf(scripts: List<Pair<ScriptInfo, String>>, entries: Int = 3, refreshMs: Long = 5_000): ScriptPanel {
        daemon.ops.scripts = scripts.map { it.first }
        scripts.forEach { (s, src) -> daemon.ops.scriptSources[s.id] = src }
        daemon.ops.listed = { touched(entries) }
        val p = ScriptPanel(project, context, scope, showInNetwork = { shown += it }, refreshMs = refreshMs)
        runBlocking { session.start() }
        until("device and app") { context.state.value.device != null && context.state.value.app != null }
        p.show(context.state.value)
        return p
    }

    private val source = (1..25).joinToString("\n") { "// line $it" }

    /** D-416: why the list could not be read was one line cut with "…", with nothing to read it whole by. */
    fun testAFailedListsStatementIsWrappedAndReadWholeOnHover() {
        val why = "Cannot reach DTA inside io.yamsergey.dta.fixture.channel: the app did not answer at ws://127.0.0.1:51937/ (no answer within 10s) — it may be stalled or suspended"
        daemon.ops.scriptListFails = why
        val p = ScriptPanel(project, context, scope, showInNetwork = { shown += it }, refreshMs = 5_000)
        runBlocking { session.start() }
        until("device and app") { context.state.value.device != null && context.state.value.app != null }
        p.show(context.state.value)
        fun said() = all(p).filterIsInstance<JLabel>().firstOrNull { "Cannot reach" in it.text.orEmpty() }
        until("said") { said() != null }
        assertTrue("wraps to the width it has: ${said()!!.javaClass.simpleName}", said() is WrappedLabel)
        assertTrue("tooltip: ${said()!!.toolTipText}", said()!!.toolTipText.orEmpty().contains("may be stalled or suspended"))
    }

    fun testKeepsTodaysButtonsAndStatusLinesAndAddsChangesAndSource() {
        val p = panel(info(handlers = listOf(ScriptHandler.RESPONSE), invocations = 4, changes = 3,
            notApplied = listOf("not applied to ktor-client (CIO engine) traffic")), source = source)
        until("rows") { texts(p).any { it.startsWith("GET /weather/places") } }
        val t = texts(p)
        listOf("Install from File…", "Install Current Editor", "Clear", "Turn all rules off", "Refresh").forEach { assertTrue("$it in $t", it in t) }
        assertTrue(t.toString(), t.any { it == "not applied to ktor-client (CIO engine) traffic" })
        assertTrue(t.toString(), "1 script · 1 on" in t && "auth.js" in t && "user" in t && "3 hits" in t)
        assertTrue("Changed in this run" in t)
        assertTrue(t.toString(), "GET /weather/places?q=o1" in t || "GET /weather/places?q=o3" in t)
        assertTrue(t.any { it == "✎ delay the answer to ?q=o1 by 1.5 s" } || t.any { it.startsWith("✎ delay the answer") })
        assertTrue("Source" in t)
        assertTrue(t.toString(), "25 lines · read-only" in t)
        val q = daemon.ops.queries.last().second.q
        assertEquals("script:ab12cd34ef56 run:current", q)
    }

    fun testMoreThanTwentyChangesAreCountedAndShowInNetworkSetsTheQuery() {
        val p = panel(info(), entries = 25)
        until("more") { texts(p).any { it.endsWith("more — Show in Network →") } }
        assertTrue(texts(p).toString(), "5 more — Show in Network →" in texts(p))
        assertEquals(20, texts(p).count { it.startsWith("GET /weather/places") })
        all(p).filterIsInstance<ActionLink>().first { it.text == "5 more — Show in Network →" }.doClick()
        assertEquals(listOf("script:ab12cd34ef56 run:current"), shown)
        all(p).filterIsInstance<ActionLink>().first { it.text == "Show in Network →" }.doClick()
        assertEquals(2, shown.size)
    }

    fun testNothingChangedYetIsOneLine() {
        val p = panel(info(), entries = 0)
        until("empty") { "none" in texts(p) }
        assertTrue(texts(p).none { it.startsWith("GET ") })
        assertTrue(texts(p).toString(), texts(p).none { it.startsWith("Nothing changed") })
        assertTrue("no table when nothing changed", all(p).none { it is javax.swing.JTable && it.name == "script-changes" })
    }

    fun testSourceIsCutAtTwentyLinesAndShowAllOpensTheRest() {
        val p = panel(info(), source = source)
        until("link") { texts(p).any { it == "Show all 25 lines" } }
        all(p).filterIsInstance<ActionLink>().first { it.text == "Show all 25 lines" }.doClick()
        assertTrue(texts(p).none { it == "Show all 25 lines" })
    }

    fun testOpenInEditorOpensTheRememberedFileElseAReadOnlyCopy() {
        val p = panel(info(), source = source)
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

    /** S1: the tab reads again when it is shown and every few seconds while it is, and stops when it is hidden. */
    fun testRefreshesItselfWhileVisibleAndStopsWhenHidden() {
        val p = panel(info(invocations = 3, changes = 3), entries = 3, refreshMs = 100)
        p.shownNow(true)
        until("3 entries") { "3 entries" in texts(p) && "3 hits" in texts(p) }
        daemon.ops.scripts = listOf(info(invocations = 6, changes = 5))
        daemon.ops.listed = { touched(5) }
        until("it follows the daemon without Refresh") { "5 entries" in texts(p) && "5 hits" in texts(p) }
        p.shownNow(false)
        Thread.sleep(150)
        val reads = daemon.ops.queries.size
        daemon.ops.listed = { touched(7) }
        Thread.sleep(500)
        UIUtil.dispatchAllInvocationEvents()
        assertEquals("a hidden tab reads nothing", reads, daemon.ops.queries.size)
        assertTrue("5 entries" in texts(p))
        // Shown again: read at once.
        p.shownNow(true)
        until("shown again") { "7 entries" in texts(p) }
        p.shownNow(false)
    }

    /** CI 2026-12-29: a read slower than the clock was dropped by the next tick's read, so the tab never showed anything new. */
    fun testAReadSlowerThanTheClockIsStillShown() {
        val p = panel(info(invocations = 3, changes = 3), entries = 3, refreshMs = 100)
        daemon.ops.scriptListDelayMs = 400
        p.shownNow(true)
        until("first read shown") { "3 hits" in texts(p) }
        daemon.ops.scripts = listOf(info(invocations = 6, changes = 5))
        until("the slow read is shown") { "5 hits" in texts(p) }
        p.shownNow(false)
    }

    /** PLUGIN-105 (spec 081, push over poll): a pushed change is shown at once, not at the next read of the clock. */
    fun testAPushedChangeIsReadAtOnce() {
        val p = panel(info(invocations = 3, changes = 3), refreshMs = 600_000)
        p.shownNow(true)
        until("first read") { "3 hits" in texts(p) }
        until("subscribed") { daemon.ops.scriptPushes.subscriptionCount.value == 1 }
        daemon.ops.scripts = listOf(info(invocations = 6, changes = 5))
        daemon.ops.scriptPushes.tryEmit(io.yamsergey.dta.protocol.network.ScriptsChanged(daemon.ops.scripts))
        until("shows the push") { "5 hits" in texts(p) }
        p.shownNow(false)
        until("a hidden tab watches nothing") { daemon.ops.scriptPushes.subscriptionCount.value == 0 }
    }

    fun testAnUnchangedReadLeavesTheOpenedSourceAlone() {
        val p = panel(info(), source = source, refreshMs = 100)
        until("link") { texts(p).any { it == "Show all 25 lines" } }
        all(p).filterIsInstance<ActionLink>().first { it.text == "Show all 25 lines" }.doClick()
        p.shownNow(true)
        val before = daemon.ops.queries.size
        until("more reads") { daemon.ops.queries.size >= before + 2 }
        UIUtil.dispatchAllInvocationEvents()
        assertTrue("the source stays open: ${texts(p)}", texts(p).none { it == "Show all 25 lines" })
        p.shownNow(false)
    }

    /** PLUGIN-103: at 420 px the heading with a script's name wraps, and "Show in Network →" keeps a height on its row. */
    fun testTheChangesHeadingWrapsWithRealHeightAt420() {
        val p = panelOf(listOf(info(name = "Delay 1.5 s · /weather/places") to "a", info(id = "r2r2r2r2r2r2", name = "Error 503 · /weather/alerts") to "a"))
        until("link") { texts(p).any { it == "Show in Network →" } }
        p.setSize(900, 800)
        repeat(4) { layoutAll(p) }
        for (width in listOf(420, 900, 420)) {
            p.setSize(width, 800)
            // Twice, as a resize and the revalidation after it.
            repeat(2) { layoutAll(p) }
            val link = all(p).filterIsInstance<ActionLink>().first { it.text == "Show in Network →" }
            val row = link.parent
            assertTrue("$width: the link ${link.bounds} is whole inside its row ${row.size}", link.height > 0 && link.y >= 0 && link.y + link.height <= row.height && link.x + link.width <= row.width)
            val inP = javax.swing.SwingUtilities.convertRectangle(row, link.bounds, p)
            assertTrue("$width: $inP is visible", java.awt.Rectangle(0, 0, width, 800).contains(inP))
        }
    }

    /** A rule's long name in the heading ends in "…" inside the row, and the tooltip says it whole; so does a change in the table. */
    fun testALongNameInTheChangesHeadingFitsAndIsSaidWhole() {
        val long = "Delay 1.5 s · /echo?access_token=qaFakeSecret123456&and=a-much-longer-tail-than-the-tab-is-wide-at-420"
        val p = panelOf(listOf(info(name = long) to "a", info(id = "r2r2r2r2r2r2", name = "Error 503 · /weather/alerts") to "a"))
        until("link") { texts(p).any { it == "Show in Network →" } }
        for (width in listOf(900, 420, 900, 420)) {
            p.setSize(width, 800)
            repeat(3) { layoutAll(p) }
            val name = all(p).filterIsInstance<javax.swing.JLabel>().first { it.text.startsWith("Changed in this run") }
            val inP = javax.swing.SwingUtilities.convertRectangle(name.parent, name.bounds, p)
            assertTrue("$width: $inP inside the tab", inP.x >= 0 && inP.x + inP.width <= width && inP.height > 0)
            assertEquals("Changed in this run · $long", name.toolTipText)
        }
        val table = all(p).filterIsInstance<javax.swing.JTable>().first { it.name == "script-changes" }
        val cell = table.prepareRenderer(table.getCellRenderer(0, 2), 0, 2) as javax.swing.JComponent
        assertEquals(table.getValueAt(0, 2), cell.toolTipText)
    }

    /** S2: five buttons need about 700 px; at 420 px the row wraps instead of clipping Clear and Refresh. */
    fun testTheButtonsWrapAtNarrowWidth() {
        val p = panel(info())
        for (width in listOf(420, 520, 900)) {
            p.setSize(width, 800)
            repeat(4) { layoutAll(p) }
            val buttons = all(p).filterIsInstance<JButton>().filter { it.text in listOf("Install from File…", "Install Current Editor", "Clear", "Turn all rules off", "Refresh") }
            assertEquals(5, buttons.size)
            val host = buttons.first().parent
            for (b in buttons) assertTrue("$width px: ${b.text} at x=${b.x} w=${b.width} in ${host.width}", b.x >= 0 && b.x + b.width <= host.width)
            if (width == 420) assertTrue("wrapped: ${buttons.map { it.y }}", buttons.map { it.y }.distinct().size >= 2)
            if (width == 900) assertEquals(1, buttons.map { it.y }.distinct().size)
        }
    }

    /** 420 px: the wrapped button row must not cover the status lines; they stay visible below the buttons, whatever the wrap. */
    fun testTheStatusLinesStayBelowTheWrappedButtonsAt420() {
        val p = panel(info(handlers = listOf(ScriptHandler.RESPONSE), invocations = 4, changes = 3))
        until("status") { texts(p).any { it == "3 hits" } }
        p.setSize(900, 800)
        repeat(4) { layoutAll(p) }
        // As in the window: a resize lays out once, with the sizes the panels had before (the preferred heights cached at the old width).
        for (width in listOf(420, 900, 420, 520)) {
            p.setSize(width, 800)
            layoutAll(p)
            fun inP(c: Component) = javax.swing.SwingUtilities.convertRectangle(c.parent, c.bounds, p)
            val names = listOf("Install from File…", "Install Current Editor", "Clear", "Turn all rules off", "Refresh")
            val buttons = all(p).filterIsInstance<JButton>().filter { it.text in names }.map { it.text to inP(it) }
            val lines = all(p).filterIsInstance<JLabel>().filter { l -> l.text.orEmpty().let { it == "auth.js" || it == "3 hits" || it == "1 script · 1 on" } }
            assertTrue("$width: status lines found: ${texts(p)}", lines.size >= 2)
            val visible = java.awt.Rectangle(0, 0, width, 800)
            for (l in lines) {
                val r = inP(l)
                assertTrue("$width: '${l.text}' $r is inside the visible area", visible.contains(r))
                for ((name, b) in buttons) assertFalse("$width: '${l.text}' $r overlaps $name $b", r.intersects(b))
            }
        }
    }

    /** 2026-12-24: the "This run" tooltip wraps at about 400 px (it was one 837 px line, wider than the panel); its text stays. */
    fun testTheCounterTooltipWrapsAtAbout400Px() {
        val tip = ScriptPanel.counterTip()
        val width = javax.swing.JToolTip().apply { tipText = tip }.preferredSize.width
        assertTrue("the tooltip is $width px wide", width <= 420)
        val text = javax.swing.text.html.HTMLEditorKit().let { kit ->
            val doc = kit.createDefaultDocument(); kit.read(java.io.StringReader(tip), doc, 0); doc.getText(0, doc.length).trim()
        }
        assertEquals(io.yamsergey.dta.present.script.ScriptView.COUNTERS_TIP, text)
    }

    private fun layoutAll(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layoutAll) }

    /** S2: the source viewer scrolls sideways: room for its scrollbar under the lines. */
    fun testTheSourceBoxHasRoomForASidewaysScrollbar() {
        val p = panel(info(), source = "var s = '" + "x".repeat(400) + "';\n")
        until("source") { texts(p).any { it.endsWith("· read-only") } }
        val box = all(p).filterIsInstance<io.yamsergey.dta.studio.network.BodyEditor>().single().parent
        val oneLine = box.preferredSize.height
        assertTrue("height $oneLine holds a line and a scrollbar", oneLine >= ScriptPanel.sourceHeight(1))
        assertEquals("no lines: only the padding and the scrollbar", com.intellij.util.ui.JBUI.scale(10) + com.intellij.util.ui.JBUI.scale(14), ScriptPanel.sourceHeight(0))
        assertTrue(ScriptPanel.sourceHeight(1) - ScriptPanel.sourceHeight(0) > 0)
        assertEquals(ScriptPanel.sourceHeight(2) - ScriptPanel.sourceHeight(1), ScriptPanel.sourceHeight(9) - ScriptPanel.sourceHeight(8))
    }

    fun testChangesAreABorderedTableWithAHeaderAndPlainText() {
        val p = panel(info(), entries = 3)
        until("table") { all(p).any { it is javax.swing.JTable && it.name == "script-changes" } }
        val table = all(p).filterIsInstance<javax.swing.JTable>().single { it.name == "script-changes" }
        assertEquals(listOf("Time", "Request", "Change"), (0 until table.columnCount).map { table.getColumnName(it) })
        assertEquals(3, table.rowCount)
        assertTrue("the header is drawn", table.tableHeader.parent != null)
        val cell = table.prepareRenderer(table.getCellRenderer(0, 2), 0, 2) as JLabel
        assertTrue(cell.text, cell.text.startsWith("✎ delay"))
        assertEquals("plain text, not the script's magenta", table.foreground, cell.foreground)
        assertTrue("a divider above the section", all(p).any { it.name == "script-divider" })
    }

    fun testShowAllLinesSitsInsideTheSourceFrame() {
        val p = panel(info(), source = source)
        until("link") { texts(p).any { it == "Show all 25 lines" } }
        val link = all(p).filterIsInstance<ActionLink>().first { it.text == "Show all 25 lines" }
        var parent: Component? = link
        while (parent != null && parent.name != "script-source-frame") parent = parent.parent
        assertNotNull("the link is inside the source frame", parent)
    }

    fun `test a second script added names the selected one in the changes heading at once`() {
        val p = panel(info(), refreshMs = 200)
        until("the changes") { "Changed in this run" in texts(p) }
        daemon.ops.scriptSources["ffff00001111"] = "b"
        daemon.ops.scripts = listOf(info(), info(id = "ffff00001111", name = "second.js"))
        p.refresh()
        until("the heading names the selected script: ${texts(p)}") { "Changed in this run · auth.js" in texts(p) }
    }
}
