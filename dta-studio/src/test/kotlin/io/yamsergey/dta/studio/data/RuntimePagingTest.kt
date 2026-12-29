package io.yamsergey.dta.studio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.studio.ui.JsonValueView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

/** D-270 (mockup approved 2026-12-14): the Runtime tab reads a list the sidekick cut at 200 items on, page by page. */
class RuntimePagingTest : BasePlatformTestCase() {
    private val calls = mutableListOf<Pair<String, JsonObject>>()
    private var failNext: String? = null
    private var vmId = "67c4cd9"

    /** A list inside a property, cut: `state.groups`. */
    private var nested = false

    /** Set when the app's values change: every item read from then on carries it. */
    private var changed = ""

    private fun items(from: Int, to: Int) = (from until to).joinToString(",") { """{"id":$it$changed}""" }

    private fun answer(op: String, params: JsonObject): JsonObject {
        calls += op to params
        if (nested && op == "runtime.viewmodels") return Json.parseToJsonElement(
            """{"viewModels":[{"id":"$vmId","className":"com.example.shop.CatalogViewModel","properties":[
            {"path":"state","kind":"stateflow","type":"Shapes","value":{"groups":[${items(0, 200)}]},"editable":false,"name":"state",
             "omitted":[{"kind":"items","count":50,"next":"200","part":"$vmId/state/groups","list":"groups"}]}]}]}""",
        ).jsonObject
        if (nested && op == "runtime.viewmodel") failNext?.let { failNext = null; throw RuntimeException(it) }
        if (nested && op == "runtime.viewmodel") return Json.parseToJsonElement(
            """{"part":"$vmId/state/groups","name":"groups","type":"ArrayList","kind":"field","short":"[250]","value":[${items(200, 250)}],"offset":200,"total":250}""",
        ).jsonObject
        return Json.parseToJsonElement(
            when (op) {
                "runtime.navigation" -> """{"hosts":[]}"""
                "runtime.functions" -> """{"functions":[]}"""
                "runtime.viewmodels" -> """{"viewModels":[{"id":"$vmId","className":"com.example.shop.CatalogViewModel","properties":[
                    {"path":"products","kind":"stateflow","type":"ArrayList","value":[${items(0, 200)}],"editable":false,"name":"products",
                     "omitted":[{"kind":"items","count":300,"next":"200","part":"$vmId/products","list":"products"}],
                     "how":"runtime.viewmodel part=67c4cd9/products offset=200 limit=200 reads the next page of products (300 left)"},
                    {"path":"selected","kind":"stateflow","type":"String","value":null,"editable":true}]}]}"""
                "runtime.viewmodel" -> {
                    failNext?.let { failNext = null; throw RuntimeException(it) }
                    val offset = params["offset"]!!.jsonPrimitive.content.toInt()
                    val limit = params["limit"]!!.jsonPrimitive.content.toInt()
                    """{"part":"67c4cd9/products","name":"products","type":"ArrayList","kind":"field","short":"[500]","value":[${items(offset, offset + limit)}],"offset":$offset,"total":500}"""
                }
                else -> "{}"
            },
        ).jsonObject
    }

    /** Holds the next page's answer back, so the read stays running. */
    private var gate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    private fun panel(): RuntimePanel {
        val p = RuntimePanel(project, CoroutineScope(Dispatchers.Unconfined), ui = { it.run() }) { op, params -> if (op == "runtime.viewmodel") gate?.await(); answer(op, params) }
        p.load()
        val root = p.tree.model.root as DefaultMutableTreeNode
        val node = root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.first { it.userObject.toString().contains("CatalogViewModel") }
        p.tree.selectionPath = TreePath(node.path)
        p.propsTable.setRowSelectionInterval(0, 0)
        return p
    }

    fun `test the table gives the real size and the header the counts`() {
        val p = panel()
        assertTrue(p.propsTable.getValueAt(0, 2).toString(), p.propsTable.getValueAt(0, 2).toString().startsWith("[500] "))
        assertTrue(p.valueView.header, p.valueView.header.startsWith("products · 500 items, 200 read · stateflow · ArrayList"))
    }

    fun `test the tree ends with a row that reads the next page, and when all is read the row goes`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        assertEquals(listOf("300 more · Show next 200"), p.valueView.moreRows)
        p.valueView.pressMore(0)
        val read = calls.last { it.first == "runtime.viewmodel" }.second
        assertEquals("67c4cd9/products", read["part"]!!.jsonPrimitive.content)
        assertEquals("200", read["offset"]!!.jsonPrimitive.content)
        assertEquals("200", read["limit"]!!.jsonPrimitive.content)
        assertEquals(listOf("100 more · Show next 100"), p.valueView.moreRows)
        assertTrue(p.valueView.header, p.valueView.header.startsWith("products · 500 items, 400 read"))
        p.valueView.pressMore(0)
        assertEquals(emptyList<String>(), p.valueView.moreRows)
        assertTrue(p.valueView.header, p.valueView.header.startsWith("products · 500 items · "))
        assertTrue(p.valueView.shownText.contains("\"id\": 499"))
    }

    fun `test a failed read keeps the items and says why in the row, with Try again`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        failNext = "the app did not answer in 10 s"
        p.valueView.pressMore(0)
        assertEquals(listOf("Not read: the app did not answer in 10 s · Try again"), p.valueView.moreRows)
        assertTrue(p.valueView.header, p.valueView.header.contains("200 read"))
        p.valueView.pressMore(0)
        assertEquals(listOf("100 more · Show next 100"), p.valueView.moreRows)
    }

    /** Constitution X: a card never ends as if the list were whole. */
    fun `test the graph gives the real size and says what is read, with a way to read on`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.GRAPH)
        assertEquals(listOf("+180 more", "200 of 500 read · Show next 200"), p.valueView.graphRows.takeLast(2))
        p.valueView.pressGraphRow("+180 more")
        assertEquals(201, p.valueView.graphRows.size)
        p.valueView.pressGraphRow("200 of 500 read · Show next 200")
        assertEquals("200", calls.last { it.first == "runtime.viewmodel" }.second["offset"]!!.jsonPrimitive.content)
        // The card stays with all its rows open.
        assertEquals(401, p.valueView.graphRows.size)
        assertEquals("400 of 500 read · Show next 100", p.valueView.graphRows.last())
        p.valueView.pressGraphRow("400 of 500 read · Show next 100")
        assertEquals(500, p.valueView.graphRows.size)
        assertFalse(p.valueView.graphRows.last(), p.valueView.graphRows.last().contains("read"))
    }

    fun `test the graph's cut row says a running read and why one failed`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.GRAPH)
        failNext = "the app did not answer in 10 s"
        p.valueView.pressGraphRow("200 of 500 read · Show next 200")
        assertEquals("Not read: the app did not answer in 10 s · Try again", p.valueView.graphRows.last())
        gate = kotlinx.coroutines.CompletableDeferred()
        p.valueView.pressGraphRow("Not read: the app did not answer in 10 s · Try again")
        assertEquals("Reading items 200–399…", p.valueView.graphRows.last())
        gate!!.complete(Unit)
    }

    /** D-401: a long reason is cut, the way to try again is not. */
    fun `test the graph draws Try again whatever the reason's length`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.GRAPH)
        failNext = "Cannot reach DTA inside io.yamsergey.dta.fixture.channel: the app did not answer at ws://127.0.0.1:53116/ in 10 s"
        p.valueView.pressGraphRow("200 of 500 read · Show next 200")
        val drawn = p.valueView.graphDrawnCutRow!!
        assertTrue(drawn, drawn.startsWith("Not read: Cannot") && drawn.endsWith("… · Try again"))
    }

    /** D-402: the cards beside a cut list's do not move while it is read on. */
    fun `test the graph's card keeps its width through reading, failing and the next page`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.GRAPH)
        val width = p.valueView.graphCardWidth!!
        failNext = "the app did not answer in 10 s"
        p.valueView.pressGraphRow("200 of 500 read · Show next 200")
        assertEquals("not read", width, p.valueView.graphCardWidth)
        gate = kotlinx.coroutines.CompletableDeferred()
        p.valueView.pressGraphRow("Not read: the app did not answer in 10 s · Try again")
        assertEquals("reading", width, p.valueView.graphCardWidth)
        gate!!.complete(Unit)
        assertEquals("next page", width, p.valueView.graphCardWidth)
        p.valueView.pressGraphRow("400 of 500 read · Show next 100")
        assertEquals("all read", width, p.valueView.graphCardWidth)
    }

    /** D-402: a list inside the value, read to its end: its card stays as wide, so the cards beside it do not move. */
    fun `test the graph's card of a list inside the value keeps its width once all is read`() {
        nested = true
        val p = panel()
        p.valueView.select(JsonValueView.Mode.GRAPH)
        if ("$.groups" !in p.valueView.graphCards) p.valueView.pressGraphRow(p.valueView.graphRows.first { it.startsWith("groups") })
        val width = p.valueView.graphCardWidthAt("$.groups")
        p.valueView.pressGraphRow("200 of 250 read · Show next 50")
        assertEquals("one page was read", 1, calls.count { it.first == "runtime.viewmodel" })
        assertEquals("all read", width, p.valueView.graphCardWidthAt("$.groups"))
    }

    /** D-408: the class-name line over the table is cut in a narrow tool window: it is read whole on hover. */
    fun `test the line naming the ViewModel has its whole text as tooltip`() {
        val p = panel()
        assertTrue(p.statusLine, p.statusLine.startsWith("com.example.shop.CatalogViewModel"))
        assertEquals(p.statusLine, p.statusTooltip)
    }

    private fun sized(view: java.awt.Component, width: Int, height: Int) {
        fun layout(c: java.awt.Component) { c.doLayout(); (c as? java.awt.Container)?.components?.forEach(::layout) }
        view.setSize(width, height)
        repeat(4) { layout(view) }
    }

    /** D-403: the failed or running read stays on the screen, also when the view gets less height (the "connection lost" banner). */
    fun `test the graph keeps a running or failed cut row in view as the view shrinks`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.GRAPH)
        sized(p.valueView, 420, 700)
        failNext = "the app did not answer in 10 s"
        p.valueView.pressGraphRow("200 of 500 read · Show next 200")
        assertTrue("failed", p.valueView.graphCutRowInView)
        sized(p.valueView, 420, 300)
        assertTrue("shrunk", p.valueView.graphCutRowInView)
        gate = kotlinx.coroutines.CompletableDeferred()
        p.valueView.pressGraphRow("Not read: the app did not answer in 10 s · Try again")
        sized(p.valueView, 420, 220)
        assertTrue("reading", p.valueView.graphCutRowInView)
        gate!!.complete(Unit)
    }

    /** D-417: the view moved only to keep the failed or running row on the screen; once the row is read it goes back. */
    fun `test the graph goes back where it stood once the kept row is read`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.GRAPH)
        sized(p.valueView, 420, 700)
        val before = p.valueView.graphViewOffset
        failNext = "the app did not answer in 10 s"
        p.valueView.pressGraphRow("200 of 500 read · Show next 200")
        sized(p.valueView, 420, 300)
        assertTrue("moved to keep the row", p.valueView.graphViewOffset != before)
        p.valueView.pressGraphRow("Not read: the app did not answer in 10 s · Try again")
        assertEquals(before, p.valueView.graphViewOffset)
    }

    /** D-401/D-403: on a graph opened narrow the card with the cut row is partly off to the right, and "Try again" with it. */
    fun `test the graph pans sideways to keep a failed row and its action on a narrow canvas`() {
        nested = true
        val p = panel()
        sized(p.valueView, 378, 700)
        p.valueView.select(JsonValueView.Mode.GRAPH)
        sized(p.valueView, 378, 700)
        if ("$.groups" !in p.valueView.graphCards) p.valueView.pressGraphRow(p.valueView.graphRows.first { it.startsWith("groups") })
        failNext = "the app did not answer in 10 s"
        p.valueView.pressGraphRow("200 of 250 read · Show next 50")
        assertTrue("the whole row is on the canvas: ${p.valueView.graphCutRow}", p.valueView.graphCutRowInView)
    }

    fun `test the graph of all properties counts a cut list by its real size`() {
        val p = panel()
        p.propsTable.clearSelection()
        p.valueView.select(JsonValueView.Mode.GRAPH)
        assertEquals("products: [500]", p.valueView.graphRows.first())
    }

    fun `test formatted mode names what is shown of the whole at the right of the actions`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.FORMATTED)
        assertEquals("200 of 500 · Show next 200", p.valueView.asideLine)
        p.valueView.pressMore(0)
        assertEquals("400 of 500 · Show next 100", p.valueView.asideLine)
        assertTrue(p.valueView.shownText.startsWith("[") && p.valueView.shownText.trimEnd().endsWith("]"))
        Json.parseToJsonElement(p.valueView.shownText)
        p.valueView.pressMore(0)
        assertEquals("", p.valueView.asideLine)
    }

    private fun layout(c: java.awt.Component) { c.doLayout(); (c as? java.awt.Container)?.components?.forEach(::layout) }

    // The tree after "Show next 200" keeps its open nodes and where the person had scrolled to.
    fun `test the tree keeps its scroll position when a page is read on`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        p.setSize(900, 700); layout(p)
        p.valueView.scrollTreeTo(300)
        assertEquals(300, p.valueView.treeScrollY)
        p.valueView.pressMore(0)
        com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
        layout(p)
        assertEquals(300, p.valueView.treeScrollY)
    }

    private val longReason = "Cannot reach DTA inside io.yamsergey.dta.fixture.channel: cannot reach sidekick at ws://127.0.0.1:49513/ (request timed out) — restart the app and retry. Is the app running and built with DTA?"

    // D-292 (mockup: the error row sits at the list's depth, the reason and Try again visible): at 420 px the Formatted aside's
    // reason shrinks and Try again stays inside the view.
    fun `test the formatted error aside fits the view and keeps Try again`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.FORMATTED)
        p.setSize(420, 700); layout(p)
        failNext = longReason
        p.valueView.pressMore(0)
        layout(p)
        assertTrue(p.valueView.asideLine, p.valueView.asideLine.endsWith("Try again"))
        val parts = p.valueView.asideRects()
        assertTrue(parts.isNotEmpty())
        parts.forEach { assertTrue("$it in ${p.valueView.width} px", it.x >= 0 && it.x + it.width <= p.valueView.width) }
        assertEquals(1, p.valueView.asideLine.count { it == '\n' } + 1)
    }

    fun `test the tree error row fits the view with Try again visible`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        p.setSize(420, 700); layout(p)
        p.valueView.scrollTreeTo(100000)
        failNext = longReason
        p.valueView.pressMore(0)
        layout(p)
        assertEquals(1, p.valueView.moreRows.size)
        assertTrue(p.valueView.moreRows.single(), p.valueView.moreRows.single().endsWith("Try again"))
        assertTrue("${p.valueView.moreRowRight()} of ${p.valueView.treeViewWidth}", p.valueView.moreRowRight() <= p.valueView.treeViewWidth)
        assertFalse(p.valueView.moreRows.single().contains('\n'))
    }

    // D-293: the header of a cut value asks no width of its own, so it cannot push the splitter.
    fun `test the header asks no width`() {
        val p = panel()
        assertTrue(p.valueView.headerMinWidth <= com.intellij.util.ui.JBUI.scale(40))
    }

    // D-292 (robot): painting the tree with the error row showing must work (the renderer asked the tree for row bounds, which asks the renderer).
    fun `test the tree paints with the error row showing`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        p.setSize(420, 700); layout(p)
        p.valueView.scrollTreeTo(100000)
        failNext = longReason
        p.valueView.pressMore(0)
        layout(p)
        val image = java.awt.image.BufferedImage(420, 700, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try { p.valueView.paint(g) } finally { g.dispose() }
        p.valueView.remeasureTree()
    }

    // D-296: the panel reads its ViewModels again; the same ViewModel and property stay chosen. The pages and the failed read of
    // the read before go: the app's current values always win.
    fun `test a reload keeps the chosen property and reads fresh`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        failNext = longReason
        p.valueView.pressMore(0)
        assertEquals(1, p.valueView.moreRows.size)
        p.load()
        assertEquals("com.example.shop.CatalogViewModel", p.currentViewModelClass)
        assertEquals(0, p.propsTable.selectedRow)
        assertTrue(p.valueView.header, p.valueView.header.startsWith("products · 500 items, 200 read"))
        p.valueView.select(JsonValueView.Mode.TREE)
        assertEquals(listOf("300 more · Show next 200"), p.valueView.moreRows)
    }

    /** Round 66: after the app is reached again the tab is read again; the graph of the same property is where it was. */
    fun `test a reload keeps the graph's open cards, zoom and position`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.GRAPH)
        sized(p.valueView, 900, 700)
        val closed = p.valueView.graphCards.size
        p.valueView.pressGraphRow(p.valueView.graphRows.first())
        val cards = p.valueView.graphCards
        assertTrue("$cards", cards.size != closed)
        p.valueView.zoomGraph(0.5)
        val at = p.valueView.graphView
        p.load()
        assertEquals(cards, p.valueView.graphCards)
        assertEquals(at, p.valueView.graphView)
        assertEquals("200 of 500 read · Show next 200", p.valueView.graphRows.last())
        // Another property has its own; coming back, the first one is where it was left.
        p.propsTable.setRowSelectionInterval(1, 1)
        p.propsTable.setRowSelectionInterval(0, 0)
        p.valueView.select(JsonValueView.Mode.GRAPH)
        assertEquals(cards, p.valueView.graphCards)
        assertEquals(at, p.valueView.graphView)
    }

    fun `test a ViewModel that is gone after a reload is said so`() {
        val p = panel()
        vmId = "other"
        p.load()
        assertTrue(p.statusLine, p.statusLine.contains("CatalogViewModel") && p.statusLine.contains("no longer"))
    }

    // D-292: the Formatted error reads whole on a line of its own when it does not fit beside the actions. The width is derived from the
    // label's own preferred width, so the test holds for any font (the CI's Linux fonts are wider than macOS's).
    fun `test the formatted error reads whole on its own line whatever the font`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.FORMATTED)
        p.setSize(900, 700); layout(p)
        failNext = longReason
        p.valueView.pressMore(0)
        layout(p)
        assertTrue(p.valueView.asideLine, p.valueView.asideLine.startsWith("Not read: the app did not answer in "))
        // wide enough for the aside alone, too narrow for the aside beside the actions: the stacked case
        val viewer = p.valueView.asideNeededPx() + 8
        assertTrue(viewer < p.valueView.asideNeededPx() + p.valueView.actionsPreferredPx())
        p.setSize(p.width - p.valueView.width + viewer, 700); layout(p); layout(p)
        com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents(); layout(p)
        assertEquals(0, p.valueView.asideClippedPx())
        assertEquals(0, p.valueView.asideVerticalClippedPx())
    }

    // D-292 (CI, Linux): with a font wider than the viewer has room for, the reason is elided (the whole text is its tooltip) and Try again stays whole.
    fun `test with a wider font the reason is elided and Try again stays whole`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.FORMATTED)
        p.setSize(445, 700); layout(p)
        failNext = longReason
        p.valueView.pressMore(0)
        p.valueView.scaleAsideFont(1.8f)
        layout(p); layout(p)
        com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents(); layout(p)
        p.valueView.asideRects().forEach { assertTrue("$it in ${p.valueView.width}", it.x >= 0 && it.x + it.width <= p.valueView.width) }
        assertEquals(0, p.valueView.asideLinkClippedPx())
        assertTrue(p.valueView.asideLine, p.valueView.asideLine.endsWith("Try again"))
        assertTrue(p.valueView.asideLabelTooltip().orEmpty(), p.valueView.asideLabelTooltip().orEmpty().startsWith("Not read: the app did not answer in "))
        assertEquals(0, p.valueView.asideVerticalClippedPx())
    }

    // D-293 (077l): the header is whole: beside the switch when it fits, else on a line of its own above it (wrapped), never cut mid-phrase.
    fun `test the header is whole at the width of the 420 px tab`() {
        val p = panel()
        p.setSize(445, 700); layout(p)
        assertEquals(0, p.valueView.headerClippedPx())
        assertTrue(p.valueView.header, p.valueView.header.startsWith("products · 500 items, 200 read"))
    }

    fun `test the header is whole at 900 px too`() {
        val p = panel()
        p.setSize(900, 700); layout(p)
        assertEquals(0, p.valueView.headerClippedPx())
    }

    // D-293 (077l): the Tree's hint is shown only when it fits whole beside Expand all / Collapse all; a narrow viewer drops it.
    fun `test the tree hint is shown only when it fits`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        p.setSize(900, 700); layout(p)
        assertTrue(p.valueView.treeHintShown)
        // Whether it fits at 445 px depends on the machine's font (it fit on one Mac and not on another): either way it is never cut.
        p.setSize(445, 700); layout(p)
        assertEquals(0, p.valueView.actionsClippedPx())
        // Too narrow for the hint beside Expand all / Collapse all on any font: dropped.
        p.setSize(300, 700); layout(p)
        assertFalse(p.valueView.treeHintShown)
    }

    // D-292 (077l): the aside on its own line has the height for it (it was sized for one line before its width was known).
    fun `test the stacked error line is as tall as its text`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.FORMATTED)
        p.setSize(445, 700); layout(p)
        failNext = longReason
        p.valueView.pressMore(0)
        layout(p)
        com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
        layout(p)
        assertEquals(0, p.valueView.asideVerticalClippedPx())
    }

    // D-293 (robot): after a theme change the header kept the text area's monospaced font; it is a label's.
    fun `test the header keeps the label font after the look and feel is applied again`() {
        val p = panel()
        p.valueView.updateUI()
        javax.swing.SwingUtilities.updateComponentTreeUI(p)
        assertEquals(com.intellij.util.ui.UIUtil.getLabelFont().family, p.valueView.headerFontFamily)
    }

    // D-300 V2: the tree's root says the app's true size, whatever is read.
    fun `test the tree root says the true size while pages are read`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        assertEquals("$ [500]", p.valueView.treeRowTexts().first())
        p.valueView.pressMore(0)
        assertEquals("$ [500]", p.valueView.treeRowTexts().first())
        p.valueView.pressMore(0)
        assertEquals("$ [500]", p.valueView.treeRowTexts().first())
    }

    // D-300 V4: "All properties" shows the pages read, and the true size of the cut list.
    fun `test all properties shows the pages read and the true size`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        p.valueView.pressMore(0); p.valueView.pressMore(0)
        p.propsTable.clearSelection()
        assertTrue(p.valueView.header, p.valueView.header.startsWith("All properties of CatalogViewModel"))
        p.valueView.select(JsonValueView.Mode.TREE)
        assertTrue(p.valueView.treeRowTexts().toString(), p.valueView.treeRowTexts().any { it == "products [500]" })
    }

    // D-296 V1: the left list keeps the chosen ViewModel and the status its line, through every read of a settling reload.
    fun `test the list selection and the status survive two reads in a row`() {
        val p = panel()
        val before = (p.tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject.toString()
        p.load()
        p.load()
        assertEquals(before, (p.tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject?.toString())
        assertTrue(p.statusLine, p.statusLine.startsWith("com.example.shop.CatalogViewModel · 67c4cd9"))
        assertEquals(0, p.propsTable.selectedRow)
    }

    // D-300 V7: the ViewModels section summary is the plugin's, with no agent how text.
    fun `test the ViewModels summary has no how text`() {
        val p = panel()
        val root = p.tree.model.root as DefaultMutableTreeNode
        val section = root.children().asSequence().map { it as DefaultMutableTreeNode }.first { it.userObject.toString().contains("ViewModels", ignoreCase = true) }
        p.tree.selectionPath = TreePath(section.path)
        val text = p.textShown()
        assertTrue(text, "products: 500 items, 200 read" in text)
        assertFalse(text, "runtime.viewmodel" in text || "offset" in text)
    }

    // D-300 V7 (robot): what the tree's rows say as text (speed search, accessibility, a dump) is the row's label, never the agents' how text.
    fun `test the list rows carry no how text`() {
        val p = panel()
        val root = p.tree.model.root as DefaultMutableTreeNode
        val all = root.depthFirstEnumeration().toList().joinToString("\n") { (it as DefaultMutableTreeNode).userObject?.toString().orEmpty() }
        assertFalse(all, "runtime.viewmodel" in all || "part=" in all || "offset" in all)
        assertTrue(all, "CatalogViewModel" in all)
    }

    private fun selectSection(p: RuntimePanel, label: String) {
        val root = p.tree.model.root as DefaultMutableTreeNode
        val section = root.children().asSequence().map { it as DefaultMutableTreeNode }.first { it.userObject.toString().contains(label, ignoreCase = true) }
        p.tree.selectionPath = TreePath(section.path)
    }

    // D-303: read to the end, the summary says "500 items" and no "read".
    fun `test the ViewModels summary follows the pages read`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        p.valueView.pressMore(0); p.valueView.pressMore(0)
        selectSection(p, "ViewModels")
        val text = p.textShown()
        assertTrue(text, "products: 500 items" in text)
        assertFalse(text, "200 read" in text || "400 read" in text)
    }

    // D-302: the status line belongs to what is shown: a section, not the ViewModel chosen before it.
    fun `test the status line follows a section change after a chosen ViewModel`() {
        val p = panel()
        assertTrue(p.statusLine, p.statusLine.contains("CatalogViewModel"))
        selectSection(p, "ViewModels")
        assertFalse(p.statusLine, p.statusLine.contains("CatalogViewModel"))
    }

    // Constitution X: "All properties" offers the same read-on row and statement as the property, whatever was read before.
    fun `test all properties reads a cut list on`() {
        val p = panel()
        p.propsTable.clearSelection()
        p.valueView.select(JsonValueView.Mode.TREE)
        assertEquals(listOf("300 more · Show next 200"), p.valueView.moreRows)
        p.valueView.select(JsonValueView.Mode.FORMATTED)
        assertEquals("products: 200 of 500 · Show next 200", p.valueView.asideLine)
        p.valueView.pressMore(0)
        assertEquals("67c4cd9/products", calls.last { it.first == "runtime.viewmodel" }.second["part"]!!.jsonPrimitive.content)
        assertEquals("products: 400 of 500 · Show next 100", p.valueView.asideLine)
        assertTrue(p.valueView.header, p.valueView.header.startsWith("All properties of CatalogViewModel"))
        p.valueView.select(JsonValueView.Mode.TREE)
        assertEquals(listOf("100 more · Show next 100"), p.valueView.moreRows)
        failNext = "the app did not answer in 10 s"
        p.valueView.pressMore(0)
        assertEquals(listOf("Not read: the app did not answer in 10 s · Try again"), p.valueView.moreRows)
        p.valueView.pressMore(0)
        assertEquals(emptyList<String>(), p.valueView.moreRows)
        assertTrue(p.valueView.shownText.contains("\"id\": 499"))
        p.propsTable.setRowSelectionInterval(0, 0)
        assertTrue(p.valueView.header, p.valueView.header.startsWith("products · 500 items · "))
    }

    fun `test all properties shows the row for what is left after pages read in the property`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        p.valueView.pressMore(0)
        p.propsTable.clearSelection()
        p.valueView.select(JsonValueView.Mode.TREE)
        assertEquals(listOf("100 more · Show next 100"), p.valueView.moreRows)
    }

    private fun clickViewModel(p: RuntimePanel) {
        val root = p.tree.model.root as DefaultMutableTreeNode
        p.tree.selectionPath = TreePath((root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.first { it.userObject.toString().contains("CatalogViewModel") }).path)
    }

    // The pages read stay while the person looks at another section and comes back to the ViewModel.
    fun `test the pages read are kept when the ViewModel is chosen again`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        p.valueView.pressMore(0)
        selectSection(p, "ViewModels")
        clickViewModel(p)
        p.propsTable.clearSelection()
        p.valueView.select(JsonValueView.Mode.TREE)
        assertEquals(listOf("100 more · Show next 100"), p.valueView.moreRows)
        p.propsTable.setRowSelectionInterval(0, 0)
        assertTrue(p.valueView.header, p.valueView.header.startsWith("products · 500 items, 400 read"))
    }

    private fun settle(p: RuntimePanel) {
        repeat(3) { layout(p); com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents() }
    }

    // The row of a running or failed read stays in view when the panel gets shorter (a banner above it), and when it changes.
    fun `test the loading and error row stays in view when the panel shrinks`() {
        for (all in listOf(false, true)) {
            val p = panel()
            if (all) p.propsTable.clearSelection()
            p.valueView.select(JsonValueView.Mode.TREE)
            p.valueView.expandTree()
            p.setSize(420, 590); settle(p)
            p.valueView.showMoreRowAtBottom(); settle(p)
            assertEquals(0, p.valueView.moreRowClippedPx())
            val held = kotlinx.coroutines.CompletableDeferred<Unit>()
            gate = held
            failNext = "the app did not answer in 10 s"
            p.valueView.pressMore(0)
            p.setSize(420, 527); settle(p)
            assertTrue(p.valueView.moreRows.toString(), p.valueView.moreRows.single().startsWith("Reading items"))
            assertEquals("loading, all=$all", 0, p.valueView.moreRowClippedPx())
            held.complete(Unit); gate = null
            settle(p)
            p.setSize(420, 480); settle(p)
            assertTrue(p.valueView.moreRows.toString(), p.valueView.moreRows.single().startsWith("Not read"))
            assertEquals("error, all=$all", 0, p.valueView.moreRowClippedPx())
        }
    }

    private fun assertCurrent(p: RuntimePanel, stale: String) {
        assertTrue("$stale cell", "changed" in p.propsTable.getValueAt(0, 2).toString() || "changed" in p.valueView.shownText)
        assertTrue("$stale viewer: ${p.valueView.shownText.take(80)}", p.valueView.shownText.contains("changed"))
        assertTrue(p.valueView.header, p.valueView.header.startsWith("products · 500 items, 200 read"))
    }

    // A value changed in the app, then Refresh: the current value everywhere, with no page read before kept over it.
    fun `test Refresh shows the app's current values of a cut list`() {
        for (read in listOf(false, true)) {
            changed = ""
            val p = panel()
            if (read) { p.valueView.select(JsonValueView.Mode.TREE); p.valueView.pressMore(0) }
            p.valueView.select(JsonValueView.Mode.FORMATTED)
            changed = ""","v":"changed""""
            p.load()
            assertCurrent(p, "read=$read")
            selectSection(p, "ViewModels")
            // The summary shortens a long value to its counts; what is read of it is the read after the change.
            assertTrue(p.textShown(), "products: 500 items, 200 read" in p.textShown())
            clickViewModel(p)
            p.propsTable.setRowSelectionInterval(0, 0)
            assertCurrent(p, "chosen again, read=$read")
        }
    }

    // Without Refresh: the summary is a read of its own; what it shows, the ViewModel chosen from the list shows too.
    fun `test the summary's newer values are the ViewModel's too`() {
        val p = panel()
        p.valueView.select(JsonValueView.Mode.TREE)
        p.valueView.pressMore(0)
        changed = ""","v":"changed""""
        selectSection(p, "ViewModels")
        assertTrue(p.textShown(), "products: 500 items, 200 read" in p.textShown())
        clickViewModel(p)
        p.propsTable.setRowSelectionInterval(0, 0)
        p.valueView.select(JsonValueView.Mode.FORMATTED)
        assertCurrent(p, "after the summary")
    }
}
