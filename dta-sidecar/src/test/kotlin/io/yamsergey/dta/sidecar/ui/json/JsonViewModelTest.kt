package io.yamsergey.dta.sidecar.ui.json

import io.yamsergey.dta.sidecar.settings.JsonMode
import io.yamsergey.dta.sidecar.settings.SidecarSettings
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** JSON as Formatted, Tree or Graph (feature 081, FR-020): the mode is remembered; a scalar has Formatted only. */
class JsonViewModelTest {
    @TempDir
    lateinit var dir: File

    private val sample = """{"a":1,"b":{"c":[1,2,3]},"d":"x"}"""
    private val measure: (String) -> Int = { it.length * 7 }
    private fun settings() = SidecarSettings(File(dir, "settings.json"))
    private fun model(text: String = sample, s: SidecarSettings = settings()) = JsonViewModel(text, s, measure)

    @Test
    fun `an object opens Formatted and offers Tree and Graph`() {
        val m = model()
        assertEquals(listOf(JsonMode.FORMATTED, JsonMode.TREE, JsonMode.GRAPH), m.modes)
        assertEquals(JsonMode.FORMATTED, m.mode)
        assertTrue(m.formatted.contains("\n  \"a\": 1"), m.formatted)
    }

    @Test
    fun `the chosen mode is remembered in the settings and used by the next body`() {
        val s = settings()
        model(s = s).select(JsonMode.TREE)
        assertEquals(JsonMode.TREE, SidecarSettings(File(dir, "settings.json")).jsonMode, "written to the file")
        assertEquals(JsonMode.TREE, model(text = """[1,2]""", s = SidecarSettings(File(dir, "settings.json"))).mode)
    }

    @Test
    fun `a scalar or text that is not json shows Formatted only whatever was chosen`() {
        val s = settings()
        s.jsonMode = JsonMode.GRAPH
        listOf("\"hello\"", "42", "not json {", "").forEach { text ->
            val m = model(text, s)
            assertEquals(listOf(JsonMode.FORMATTED), m.modes, text)
            assertEquals(JsonMode.FORMATTED, m.mode, text)
            assertNull(m.root, text)
        }
        assertEquals(JsonMode.GRAPH, s.jsonMode, "the choice stays for the next object")
    }

    @Test
    fun `an unavailable mode cannot be selected`() {
        val m = model("42")
        m.select(JsonMode.TREE)
        assertEquals(JsonMode.FORMATTED, m.mode)
    }

    @Test
    fun `the tree opens at the root with counts and one line summaries`() {
        val m = model()
        val rows = m.treeRows()
        assertEquals(listOf("$", "a", "b", "d"), rows.map { it.node.key })
        assertEquals(listOf("{3}", "1", "{1}", "\"x\""), rows.map { it.node.summary })
        assertEquals(listOf(0, 1, 1, 1), rows.map { it.depth })
        assertTrue(rows[0].expanded)
        assertFalse(rows[2].expanded)
    }

    @Test
    fun `a tap expands a node and collapses it again`() {
        val m = model()
        m.toggle("$.b")
        assertEquals(listOf("$", "a", "b", "c", "d"), m.treeRows().map { it.node.key })
        m.toggle("$.b.c")
        assertEquals(listOf("$", "a", "b", "c", "[0]", "[1]", "[2]", "d"), m.treeRows().map { it.node.key })
        m.toggle("$.b")
        assertEquals(listOf("$", "a", "b", "d"), m.treeRows().map { it.node.key })
    }

    @Test
    fun `expand all and collapse all`() {
        val m = model()
        m.expandAll()
        assertEquals(8, m.treeRows().size)
        m.collapseAll()
        assertEquals(listOf("$"), m.treeRows().map { it.node.key })
        assertFalse(m.treeRows()[0].expanded)
    }

    @Test
    fun `copy value gives the whole value and copy path the json path`() {
        val m = model("""{"items":[{"name":"${"n".repeat(300)}"}]}""")
        m.expandAll()
        val name = m.treeRows().first { it.node.key == "name" }.node
        assertEquals("n".repeat(300), m.copyValue(name), "never the cut preview")
        assertEquals("$.items[0].name", m.copyPath(name))
        val items = m.treeRows().first { it.node.key == "items" }.node
        assertEquals("""[{"name":"${"n".repeat(300)}"}]""", m.copyValue(items))
    }

    @Test
    fun `the graph shows a card per object or array with an arrow from its row`() {
        val m = model("""{"a":{"b":1},"c":[1,2]}""")
        val g = m.graph()
        assertEquals(setOf("$", "$.a", "$.c"), g.cards.map { it.path }.toSet())
        assertEquals(2, g.edges.size)
        assertTrue(g.edges.all { it.from == "$" })
        assertTrue(g.width > 0 && g.height > 0)
        val root = g.card("$")!!
        assertTrue(g.card("$.a")!!.x > root.x + root.width - 1, "left to right")
    }

    @Test
    fun `the graph is laid out with the given text measure`() {
        val narrow = JsonViewModel("""{"key":"v"}""", settings(), { 1 }).graph().card("$")!!.width
        val wide = JsonViewModel("""{"key":"v"}""", settings(), { 1000 }).graph().card("$")!!.width
        assertTrue(wide > narrow)
    }

    @Test
    fun `a tap on a card's row opens or closes the card below it`() {
        val m = model("""{"a":{"b":1},"c":[1,2]}""")
        m.toggleCard("$.a")
        assertNull(m.graph().card("$.a"))
        m.toggleCard("$.a")
        assertNotNull(m.graph().card("$.a"))
    }

    @Test
    fun `a card with many rows says plus N more and shows all on a tap`() {
        val json = (1..25).joinToString(",", "{", "}") { "\"k$it\":$it" }
        val m = model(json)
        val rows = m.graph().card("$")!!.rows
        assertEquals(21, rows.size)
        assertEquals(5, rows.last().more)
        assertEquals("+5 more", rows.last().text)
        m.showAllRows("$")
        assertEquals(25, m.graph().card("$")!!.rows.size)
    }

    @Test
    fun `a card of a cut list ends with what is read and how to read on`() {
        val text = (1..30).joinToString(",", "{\"groups\":[", "]}") { "$it" }
        val more = JsonViewModel.More(listOf("groups"), "30 shown · 20 more", "Show next 20", "id", "groups: 30 of 50 read")
        val m = JsonViewModel(text, settings(), measure, totals = listOf(listOf("groups") to 50), mores = listOf(more))
        m.expandAllCards()
        val card = m.graph().card("$.groups")!!
        assertEquals("[50]", m.graph().card("$")!!.rows.single().text)
        assertEquals("30 shown · 20 more · Show next 20", card.rows.last().text)
        assertEquals("id", m.readsOn(card.rows.last()))
        assertNull(m.readsOn(card.rows.first()))
    }

    @Test
    fun `a read on keeps the picked card`() {
        val old = model("{\"a\":{\"b\":1}}")
        old.expandAllCards()
        old.selectCard("$.a")
        val next = model("{\"a\":{\"b\":1,\"c\":2}}")
        next.adopt(old)
        assertEquals("$.a", next.selectedCard)
    }

    /** The Android view has no JVM harness: its wiring is read from the source. */
    @Test
    fun `the graph view reads on from a cut row and stays where it is`() {
        val dir = "src/main/kotlin/io/yamsergey/dta/sidecar/ui/json"
        val graph = File("$dir/JsonGraphView.kt").readText()
        assertTrue("row.cut -> { model.readsOn(row)?.let(onReadMore); return }" in graph)
        assertTrue("GraphLayout.fitRow(r.text, r.tail, room, widthOf)" in graph, "D-401")
        val view = File("$dir/JsonView.kt").readText()
        assertTrue("JsonGraphView(context, ui, model, onReadMore)" in view)
        assertTrue("it.update(next)" in view)
    }

    @Test
    fun `expanding every card stops at the limit and says so`() {
        val json = (1..250).joinToString(",", "[", "]") { """{"n":$it}""" }
        val m = model(json)
        val truncated = m.expandAllCards()
        assertTrue(truncated)
        assertTrue(m.graph().cards.size <= io.yamsergey.dta.present.network.GraphLayout.MAX_CARDS)
        val small = model("""{"a":{"b":{"c":1}}}""")
        assertFalse(small.expandAllCards())
        assertEquals(3, small.graph().cards.size)
    }

    @Test
    fun `collapsing every card leaves the root card, and expanding all opens them again`() {
        val m = model("""{"a":{"b":{"c":1}},"d":[1,2]}""")
        m.expandAllCards()
        assertEquals(4, m.graph().cards.size)
        m.collapseAllCards()
        assertEquals(listOf("$"), m.graph().cards.map { it.path }, "as in the plugin: the root card stays")
        m.expandAllCards()
        assertEquals(4, m.graph().cards.size)
    }

    @Test
    fun `collapsing drops the selection of a card that is gone`() {
        val m = model("""{"a":{"b":1}}""")
        m.expandAllCards()
        m.selectCard("$.a")
        assertEquals("$.a", m.selectedCard)
        m.collapseAllCards()
        assertNull(m.selectedCard)
    }

    @Test
    fun `fit scales the whole graph into the view and centres it`() {
        val m = model((1..30).joinToString(",", "{", "}") { "\"key$it\":{\"v\":$it}" })
        val g = m.graph()
        val fit = m.fit(viewWidth = 300, viewHeight = 300, margin = 10)
        val expected = minOf((300 - 20f) / g.width, (300 - 20f) / g.height, 1f)
        assertEquals(expected, fit.scale, 0.0001f)
        assertEquals((300 - g.width * expected) / 2f, fit.dx, 0.01f)
        assertEquals((300 - g.height * expected) / 2f, fit.dy, 0.01f)
    }

    @Test
    fun `a small graph is not blown up by fit`() {
        val m = model("""{"a":1}""")
        assertEquals(1f, m.fit(2000, 2000, 10).scale)
    }

    @Test
    fun `a tapped graph card is selected until another is tapped or the blank is tapped`() {
        val m = model()
        assertNull(m.selectedCard)
        m.selectCard("$.b")
        assertEquals("$.b", m.selectedCard)
        m.selectCard("$")
        assertEquals("$", m.selectedCard)
        m.selectCard(null)
        assertNull(m.selectedCard)
    }

    @Test
    fun `the selection of a card that is no longer shown is dropped`() {
        val m = model()
        m.selectCard("not-a-card")
        assertNull(m.selectedCard, "only cards of the current graph can be selected")
        m.selectCard("$.b")
        m.toggleCard("$.b")
        assertNull(m.selectedCard)
    }

    @Test fun `the tree draws an arrow only for what has something under it`() {
        val adapter = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/json/JsonTreeAdapter.kt").readText()
        assertTrue("row.node.opens" in adapter)
        assertTrue("row.node.container" !in adapter)
    }

    @Test fun `what is open in the tree and the graph goes to the model built again`() {
        val first = model()
        first.toggle("$.b")
        first.expandAllCards()
        val again = model()
        again.restore(first.state())
        assertEquals(first.treeRows().map { it.node.path }, again.treeRows().map { it.node.path })
        assertEquals(first.graph().cards.map { it.path }, again.graph().cards.map { it.path })
        first.collapseAllCards()
        again.restore(first.state())
        assertEquals(listOf("$"), again.graph().cards.map { it.path })
    }

    /** The Android views have no JVM harness: what they draw is read from their sources. */
    @Test
    fun `Tree and Formatted join a cut list's line to its action with a dot, next to each other`() {
        val line = java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/json/CutLine.kt").takeIf { it.exists() }?.readText().orEmpty()
        assertTrue("words: String = more.before" in line && "text.text = words" in line && "text.maxWidth" in line, "the line")
        assertTrue("CutLine(" in java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/json/JsonTreeAdapter.kt").readText(), "Tree")
        assertTrue("CutLine(" in java.io.File("src/main/kotlin/io/yamsergey/dta/sidecar/ui/json/JsonView.kt").readText(), "Formatted")
    }

    /** D-400: the next read is built before a mode is tapped and put up after it; the tap's mode was undone by it. */
    @Test
    fun `a mode chosen while the value is read again stays`() {
        val s = settings()
        val shown = model(s = s)
        val next = model(s = s)
        shown.select(JsonMode.TREE)
        next.adoptReread(shown)
        assertEquals(JsonMode.TREE, next.mode)
    }

    @Test
    fun `a mode chosen while more of the value is read stays`() {
        val s = settings()
        val shown = model(s = s)
        val next = model(s = s)
        shown.select(JsonMode.GRAPH)
        next.adopt(shown)
        assertEquals(JsonMode.GRAPH, next.mode)
    }
}
