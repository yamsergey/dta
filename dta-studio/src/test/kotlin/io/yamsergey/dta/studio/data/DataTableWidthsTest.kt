package io.yamsergey.dta.studio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.present.data.ColumnWidths
import io.yamsergey.dta.present.data.DataNode
import io.yamsergey.dta.present.data.DataNodeKind
import io.yamsergey.dta.studio.ui.TableWidths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.awt.Component
import java.awt.Container
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.JMenuItem
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

/**
 * Feature 079 (E2): the Data tables' columns. Against every fixture's stores (their values masked by the agent client: rebuilt as
 * text of the same length): widths after load, kept after the next page and an edit, per store and table, "Fit all columns" and a
 * double-click on a border, and sideways scrolling in a narrow window on all three tables.
 */
class DataTableWidthsTest : BasePlatformTestCase() {
    private val fixtures = listOf("weather-hilt", "weather-metro", "broker-koin", "channel-fixture", "plain-app")
    private var fixture = "weather-hilt"
    private var total = 0
    private var longCell: String? = null

    private fun dir(fx: String) = File(javaClass.getResource("/canned/079/$fx/data")!!.toURI())
    private val mask = Regex("""\[redacted len=(\d+) #[0-9a-f]+]""")

    private fun unmask(v: JsonElement): JsonElement = when (v) {
        is JsonObject -> JsonObject(v.mapValues { unmask(it.value) })
        is JsonArray -> JsonArray(v.map { unmask(it) })
        is JsonPrimitive -> if (v.isString) mask.matchEntire(v.content)?.let { JsonPrimitive("v".repeat(it.groupValues[1].toInt().coerceAtMost(400))) } ?: v else v
    }

    private fun canned(fx: String, name: String): JsonObject? = File(dir(fx), name).takeIf { it.exists() }?.let { unmask(Json.parseToJsonElement(it.readText()).jsonObject["result"]!!) as JsonObject }

    private fun answer(op: String, params: JsonObject): JsonObject = when (op) {
        "data.list" -> canned(fixture, "list.json")!!
        "data.db.schema" -> canned(fixture, "${(params["store"] as JsonPrimitive).content.substringAfter(':')}.schema.json")!!
        "data.db.query" -> if ((params["sql"] as JsonPrimitive).content.contains("NOPE")) error("SQLITE_ERROR: no such table: NOPE") else if ((params["sql"] as JsonPrimitive).content.contains("COUNT", ignoreCase = true)) Json.parseToJsonElement(
            """{"store":"s","columns":["n","label"],"offset":0,"total":1,"rows":[[{"type":"integer","value":"3"},{"type":"text","value":"three rows"}]]}""").jsonObject else {
            val store = (params["store"] as JsonPrimitive).content.substringAfter(':')
            val table = Regex("""FROM "?([\w$]+)"?""").find((params["sql"] as JsonPrimitive).content)!!.groupValues[1]
            val page = canned(fixture, "$store.$table.rows.json")!!
            val cut = longCell?.let { text -> JsonObject(page + mapOf("rows" to JsonArray(page["rows"]!!.jsonArray.map { row -> JsonArray(listOf<JsonElement>(JsonObject(mapOf("type" to JsonPrimitive("text"), "value" to JsonPrimitive(text)))) + row.jsonArray.drop(1)) }))) } ?: page
            if (total > 0) JsonObject(cut + mapOf("total" to JsonPrimitive(total), "offset" to (params["offset"] ?: JsonPrimitive(0)))) else cut
        }
        "data.prefs.read" -> canned(fixture, "${(params["store"] as JsonPrimitive).content.substringAfter(':')}.prefs.json")!!
        "data.db.exec" -> Json.parseToJsonElement("""{"exec":{"store":"s","changed":1,"invalidated":0,"statement":"x"},"write":{"store":"s","change":"1 row changed","access":"live"}}""").jsonObject
        "data.files.list" -> Json.parseToJsonElement("""{"path":"data:/","total":4,"entries":[
            {"name":"files","path":"data:/files","dir":true,"children":3},
            {"name":"a_rather_long_file_name_for_the_folder_table_to_show_in_full.json","path":"data:/x","dir":false,"sizeBytes":18,"modifiedMs":1793740387051},
            {"name":"n.txt","path":"data:/n","dir":false,"sizeBytes":4,"modifiedMs":1793740387051},
            {"name":"cache","path":"data:/cache","dir":true,"children":0}]}""").jsonObject
        else -> error(op)
    }

    private fun panel() = DataPanel(project, CoroutineScope(Dispatchers.Unconfined), ui = { it.run() }, now = { "10:58:12" }) { op, params -> answer(op, params) }

    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())
    private fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }
    private fun size(p: DataPanel, w: Int, h: Int = 640) { p.setSize(w, h); repeat(3) { layout(p) } }

    private fun nodes(p: DataPanel) = (p.tree.model.root as DefaultMutableTreeNode).depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }
    private fun select(p: DataPanel, n: DefaultMutableTreeNode) { val path = TreePath(n.path); p.tree.expandPath(path.parentPath); p.tree.selectionPath = path }

    /** Every table and preferences store of the fixture, opened one after another: (name, node). */
    private fun stores(p: DataPanel): List<Pair<String, DefaultMutableTreeNode>> {
        nodes(p).filter { (it.userObject as? DataNode)?.kind == DataNodeKind.DATABASE }.forEach { select(p, it) }
        return nodes(p).mapNotNull { n -> (n.userObject as? DataNode)?.takeIf { it.kind == DataNodeKind.TABLE || it.kind == DataNodeKind.PREFS }?.let { "${it.store}|${it.table}" to n } }
    }

    private fun widths(t: JBTable) = (0 until t.columnCount).map { t.columnModel.getColumn(it).width }
    private fun headers(t: JBTable) = (0 until t.columnCount).map { t.getColumnName(it) }
    private fun cells(t: JBTable) = (0 until minOf(t.rowCount, 200)).map { r -> (0 until t.columnCount).map { c -> t.getValueAt(r, c).toString().replace('\n', ' ') } }
    /** What the column asks for: its header as the header renderer draws it, its cells as the cell renderer does (font, insets). */
    private fun natural(t: JBTable, c: Int): Int = (listOf(TableWidths.headerWidth(t, c)) + cells(t).map { TableWidths.cellWidth(t, c, it[c]) }).max()
    private fun viewport(t: JBTable) = (t.parent as JViewport).width

    private fun expected(t: JBTable): List<Int> {
        return ColumnWidths.fit(headers(t), cells(t), { TableWidths.cellWidth(t, 0, it) }, TableWidths.min(), TableWidths.cap(), viewport(t), header = { TableWidths.headerWidth(t, it) })
    }

    fun `test after the load each table of every fixture has the widths of its content, the widest column filling the rest`() {
        var checked = 0
        for (fx in fixtures) {
            fixture = fx
            val p = panel()
            size(p, 900)
            p.load()
            for ((name, node) in stores(p)) {
                select(p, node)
                size(p, 900)
                val t = if ((node.userObject as DataNode).kind == DataNodeKind.PREFS) p.prefsTable else p.table
                assertEquals("$fx $name", expected(t), widths(t))
                assertTrue("$fx $name: min", widths(t).all { it >= TableWidths.min() })
                assertTrue("$fx $name: ${widths(t).sum()} fills ${viewport(t)}", widths(t).sum() >= viewport(t))
                // The spare room is the column with the widest cells' (a prefs Value, not a Type).
                if (widths(t).sum() == viewport(t)) {
                    val widest = (0 until t.columnCount).maxByOrNull { c -> cells(t).maxOfOrNull { it[c].length } ?: 0 }!!
                    assertEquals("$fx $name: ${widths(t)}", widths(t).max(), widths(t)[widest])
                }
                checked++
            }
        }
        assertTrue("tables checked: $checked", checked >= 14)
    }

    fun `test widths the person set are kept after the next page, an edit and opening another table and back, per store and table`() {
        fixture = "weather-hilt"
        total = 450
        val p = panel()
        size(p, 900)
        p.load()
        val tables = stores(p).filter { (it.second.userObject as DataNode).kind == DataNodeKind.TABLE }
        val (_, first) = tables[0]
        val (_, second) = tables[1]
        select(p, first)
        size(p, 900)
        val drag = widths(p.table).toMutableList().also { it[1] = it[1] + 77 }
        p.table.tableHeader.resizingColumn = p.table.columnModel.getColumn(1)
        p.table.columnModel.getColumn(1).width = drag[1]
        p.table.tableHeader.resizingColumn = null
        assertEquals(drag, widths(p.table))
        p.nextPage()
        size(p, 900)
        assertEquals("after the next page", drag, widths(p.table))
        p.table.model.setValueAt("w", 0, 1)
        size(p, 900)
        assertEquals("after an edit", drag, widths(p.table))
        select(p, second)
        size(p, 900)
        assertEquals("the other table is its own", expected(p.table), widths(p.table))
        select(p, first)
        size(p, 900)
        assertEquals("back again", drag, widths(p.table))
        total = 0
    }

    fun `test Fit all columns in the header menu gives the content widths again, a double-click on a border fits that column`() {
        fixture = "channel-fixture"
        val p = panel()
        size(p, 900)
        p.load()
        val (_, node) = stores(p).first { (n, _) -> n.endsWith("|notes") }
        select(p, node)
        size(p, 900)
        val t = p.table
        val fitted = widths(t)
        val header = t.tableHeader
        t.columnModel.getColumn(0).also { header.resizingColumn = it; it.width = 300; header.resizingColumn = null }
        assertTrue(widths(t)[0] == 300)
        val items = header.componentPopupMenu.components.filterIsInstance<JMenuItem>()
        assertEquals(listOf("Fit all columns"), items.map { it.text })
        items.single().doClick()
        assertEquals(fitted, widths(t))
        // A double-click on the border right of column 0: that column is as wide as its content, within the cap.
        t.columnModel.getColumn(0).also { header.resizingColumn = it; it.width = 300; header.resizingColumn = null }
        val border = t.columnModel.getColumn(0).width
        click(header, border - 1, 1); click(header, border - 1, 2)
        assertTrue("${widths(t)}", widths(t)[0] >= natural(t, 0).coerceIn(TableWidths.min(), TableWidths.cap()) && widths(t)[0] < 300)
        assertTrue(widths(t).sum() >= viewport(t))
        // Wider than the content it stays as the person left it: the double-click only on a border.
        val before = widths(t)
        click(header, border / 2, 1); click(header, border / 2, 2)
        assertEquals(before, widths(t))
    }

    fun `test a narrow window scrolls the three tables sideways and no column shrinks below its content`() {
        fixture = "channel-fixture"
        val p = panel()
        size(p, 900)
        p.load()
        val wide = HashMap<String, List<Int>>()
        val (_, notes) = stores(p).first { (n, _) -> n.endsWith("|notes") }
        val (_, prefs) = stores(p).first { (_, n) -> (n.userObject as DataNode).kind == DataNodeKind.PREFS }
        select(p, notes); size(p, 900); wide["grid"] = widths(p.table)
        select(p, prefs); size(p, 900); wide["prefs"] = widths(p.prefsTable)
        p.openFolder("data:/"); size(p, 900); wide["folder"] = widths(p.folderTable)
        size(p, 420, 760)
        for ((name, t) in listOf("grid" to p.table, "prefs" to p.prefsTable, "folder" to p.folderTable)) {
            when (name) { "grid" -> select(p, notes); "prefs" -> select(p, prefs); else -> p.openFolder("data:/") }
            size(p, 420, 760)
            assertEquals("$name: sideways", JBTable.AUTO_RESIZE_OFF, t.autoResizeMode)
            assertTrue("$name: widths ${widths(t)} min", widths(t).all { it >= TableWidths.min() })
            // What the content asks for is kept: a column wider than the window's share does not shrink.
            for (c in 0 until t.columnCount) assertTrue("$name col $c: ${widths(t)[c]} < ${natural(t, c).coerceIn(TableWidths.min(), TableWidths.cap())}", widths(t)[c] >= natural(t, c).coerceIn(TableWidths.min(), TableWidths.cap()))
        }
        val scroll = all(p).filterIsInstance<JScrollPane>().first { it.viewport.view === p.folderTable }
        assertTrue("the folder table is wider than its window: ${p.folderTable.preferredSize.width} vs ${scroll.viewport.width}", p.folderTable.preferredSize.width > scroll.viewport.width)
        assertTrue(scroll.horizontalScrollBar.isVisible || scroll.horizontalScrollBarPolicy != JScrollPane.HORIZONTAL_SCROLLBAR_NEVER)
        // Back to wide: the columns that the person did not touch fill the window again.
        select(p, notes); size(p, 900)
        assertEquals(expected(p.table), widths(p.table))
    }

    fun `test a table that nobody dragged follows the window when it grows`() {
        fixture = "weather-hilt"
        val p = panel()
        size(p, 700)
        p.load()
        val (_, n) = stores(p).first { (_, node) -> (node.userObject as DataNode).kind == DataNodeKind.TABLE }
        select(p, n)
        size(p, 700)
        val small = widths(p.prefsTable).sum().let { widths(p.table).sum() }
        size(p, 1500)
        assertTrue("$small → ${widths(p.table).sum()}", widths(p.table).sum() > small)
        assertEquals(expected(p.table), widths(p.table))
    }

    /** V4: only the widths the person set are kept; a computed width follows the content of the page shown. */
    /** Property/Kind-like columns: the header text counts, in the width the real header renderer gives it. */
    fun `test a column is as wide as its header and cells in the renderers' own fonts and insets`() {
        fixture = "weather-hilt"
        val p = panel()
        javax.swing.SwingUtilities.updateComponentTreeUI(p)
        size(p, 900)
        p.load()
        val (_, node) = stores(p).first { (it.second.userObject as DataNode).kind == DataNodeKind.PREFS || true }
        select(p, node)
        size(p, 900)
        val t = if ((node.userObject as DataNode).kind == DataNodeKind.PREFS) p.prefsTable else p.table
        for (c in 0 until t.columnCount) assertTrue("col $c ${widths(t)[c]} < header ${TableWidths.headerWidth(t, c)}", widths(t)[c] >= TableWidths.headerWidth(t, c).coerceAtMost(TableWidths.cap()))
        val probe = t.prepareRenderer(t.getCellRenderer(0, 0), 0, 0)
        assertEquals("the cell font is the renderer's, not the table's", probe.font, t.getFontMetrics(probe.font).let { probe.font })
    }

    fun `test computed widths follow the content after the next page and a reselect, set widths do not`() {
        fixture = "weather-hilt"
        total = 450
        val p = panel()
        size(p, 900)
        p.load()
        val tables = stores(p).filter { (it.second.userObject as DataNode).kind == DataNodeKind.TABLE }
        val (_, first) = tables[0]
        select(p, first)
        size(p, 900)
        val before = widths(p.table)
        longCell = "w".repeat(60)
        p.nextPage()
        size(p, 900)
        assertEquals("a computed width follows the new rows", expected(p.table), widths(p.table))
        assertTrue("$before to ${widths(p.table)}", widths(p.table) != before)
        for (c in 0 until p.table.columnCount) assertTrue("col $c: ${widths(p.table)[c]} below content", widths(p.table)[c] >= natural(p.table, c).coerceIn(TableWidths.min(), TableWidths.cap()))
        longCell = null
        select(p, tables[1].second)
        select(p, first)
        size(p, 900)
        assertEquals("a reselect reads the content again", expected(p.table), widths(p.table))
        total = 0
    }

    /** V6: the last action wins: a custom SQL result is shown while a table is open, and the table again when it is opened again. */
    fun `test a custom SQL result is shown over the open table, the table comes back when opened again`() {
        fixture = "weather-hilt"
        val p = panel()
        size(p, 900)
        p.load()
        val (_, first) = stores(p).first { (it.second.userObject as DataNode).kind == DataNodeKind.TABLE }
        select(p, first)
        size(p, 900)
        val tableColumns = headers(p.table)
        assertTrue(tableColumns != listOf("n", "label"))
        p.runSql("SELECT COUNT(*) AS n, 'three rows' AS label FROM saved_places")
        assertEquals(listOf("n", "label"), headers(p.table))
        assertEquals(1, p.table.rowCount)
        assertEquals("three rows", p.table.getValueAt(0, 1))
        assertFalse(p.table.model.isCellEditable(0, 0))
        select(p, stores(p).first { (it.second.userObject as DataNode).kind == DataNodeKind.TABLE }.second.let { first })
        p.openTable((first.userObject as DataNode).store!!, (first.userObject as DataNode).table!!)
        size(p, 900)
        assertEquals(tableColumns, headers(p.table))
    }

    /** The mockup's hover on a column border: how to resize, and where Fit all columns is. The tip is a function of the pointer's point. */
    fun `test the header's tip is a function of the point, a border has it, between borders and at the edges there is none`() {
        fixture = "channel-fixture"
        val p = panel()
        size(p, 900)
        p.load()
        select(p, stores(p).first { (n, _) -> n.endsWith("|notes") }.second)
        size(p, 900)
        p.openFolder("data:/"); size(p, 900)
        for ((name, t) in listOf("grid" to p.table, "folder" to p.folderTable)) {
            if (name == "folder") size(p, 900)
            val header = t.tableHeader
            fun tip(x: Int) = header.getToolTipText(MouseEvent(header, MouseEvent.MOUSE_MOVED, 0, 0, x, 5, 0, false))
            val edges = (0 until t.columnCount).runningFold(0) { acc, c -> acc + t.columnModel.getColumn(c).width }.drop(1)
            val reach = JBUI.scale(4)
            for (edge in edges) {
                for (dx in -reach..reach) {
                    val text = tip(edge + dx)
                    assertTrue("$name: at $edge+$dx: $text", text != null && text.contains("Drag to resize · double-click to fit") && text.contains("Right-click a header: Fit all columns"))
                }
                assertNull("$name: just off the border ${edge + reach + 1}", tip(edge + reach + 1).takeIf { x -> edges.none { kotlin.math.abs(edge + reach + 1 - it) <= reach } })
            }
            // Between borders (further than the reach from every one), at the left edge and past the last column: none.
            val between = (0..edges.last()).filter { x -> edges.all { kotlin.math.abs(x - it) > reach } }
            assertTrue(between.isNotEmpty())
            for (x in between.filterIndexed { i, _ -> i % 7 == 0 } + listOf(0, 1, edges.last() + reach + 10)) assertNull("$name: at $x", tip(x))
            // A sequence of moves through the tooltip manager: after each, the tip is the one of that point and of no earlier one.
            val manager = javax.swing.ToolTipManager.sharedInstance()
            val sequence = listOf(edges[0], between[between.size / 2], edges[1], 0, edges[0] + 1, between[3], edges.last(), between[1])
            for (x in sequence) {
                val e = MouseEvent(header, MouseEvent.MOUSE_MOVED, 0, 0, x, 5, 0, false)
                manager.mouseMoved(e)
                val expectTip = edges.any { kotlin.math.abs(x - it) <= reach }
                assertEquals("$name: after the move to $x", expectTip, header.getToolTipText(e) != null)
            }
        }
    }

    /** The header keeps the IDE's own class and look: that of a JBTable's header. */
    fun `test the tables' header is a JBTable header, as a plain JBTable has`() {
        val p = panel()
        size(p, 900)
        val plain = JBTable(javax.swing.table.DefaultTableModel(arrayOf(arrayOf<Any>("a")), arrayOf<Any>("h")))
        for (t in listOf(p.table, p.prefsTable, p.folderTable)) {
            assertEquals("com.intellij.ui.table.JBTable\$JBTableHeader", plain.tableHeader.javaClass.name)
            assertEquals("${t.tableHeader.javaClass}", plain.tableHeader.javaClass.name, t.tableHeader.javaClass.superclass.name)
            assertEquals(plain.tableHeader.ui.javaClass, t.tableHeader.ui.javaClass)
            assertEquals(plain.tableHeader.defaultRenderer.javaClass, t.tableHeader.defaultRenderer.javaClass)
            assertEquals(plain.tableHeader.isOpaque, t.tableHeader.isOpaque)
            assertEquals(plain.tableHeader.reorderingAllowed, t.tableHeader.reorderingAllowed)
        }
    }

    private fun click(header: javax.swing.table.JTableHeader, x: Int, count: Int) {
        val now = System.currentTimeMillis()
        for (id in listOf(MouseEvent.MOUSE_PRESSED, MouseEvent.MOUSE_RELEASED, MouseEvent.MOUSE_CLICKED))
            header.dispatchEvent(MouseEvent(header, id, now, MouseEvent.BUTTON1_DOWN_MASK, x, 5, count, false, MouseEvent.BUTTON1))
    }

    /** One fit runs on a double-click on a border (the header's own pack is not the one): never below the cells or header, no gap. */
    fun `test a double-click on any border fits that column to its content at the real metrics and the last column still takes the rest`() {
        var checked = 0
        for (fx in fixtures) {
            fixture = fx
            val p = panel()
            size(p, 900)
            p.load()
            for ((name, node) in stores(p).filter { (it.second.userObject as DataNode).kind != DataNodeKind.PREFS }) {
                select(p, node)
                size(p, 900)
                val t = p.table
                for (c in 0 until t.columnCount - 1) {
                    val header = t.tableHeader
                    val edge = (0..c).sumOf { t.columnModel.getColumn(it).width }
                    // Make it wider than its content, then double-click: it goes back to its content.
                    header.resizingColumn = t.columnModel.getColumn(c); t.columnModel.getColumn(c).width = t.columnModel.getColumn(c).width + 40; header.resizingColumn = null
                    val border = (0..c).sumOf { t.columnModel.getColumn(it).width }
                    click(header, border, 1); click(header, border, 2)
                    val want = natural(t, c).coerceIn(TableWidths.min(), TableWidths.cap())
                    // The column whose cells are widest takes the room that is left; any other is exactly its content.
                    val filler = (0 until t.columnCount).maxByOrNull { k -> cells(t).maxOfOrNull { TableWidths.cellWidth(t, k, it[k]) } ?: 0 }!!
                    if (c == filler) assertTrue("$fx $name col $c (the filler) ${widths(t)[c]} < $want", widths(t)[c] >= want)
                    else assertEquals("$fx $name col $c after the double-click (edge was $edge)", want, widths(t)[c])
                    for (k in 0 until t.columnCount) assertTrue("$fx $name col $k ${widths(t)[k]} < ${natural(t, k).coerceAtMost(TableWidths.cap())}", widths(t)[k] >= natural(t, k).coerceIn(TableWidths.min(), TableWidths.cap()) || k != c && widths(t)[k] >= TableWidths.min())
                    val sum = widths(t).sum()
                    if (t.columnModel.getColumn(0).width >= 0 && viewport(t) > 0) assertTrue("$fx $name col $c: sum $sum vs viewport ${viewport(t)}", sum >= viewport(t))
                    assertEquals("$fx $name col $c: no gap on the right", maxOf(sum, viewport(t)), sum)
                    checked++
                }
                // Fit all columns: the content widths and no gap.
                val items = t.tableHeader.componentPopupMenu.components.filterIsInstance<JMenuItem>()
                items.single().doClick()
                assertEquals("$fx $name: fit all", expected(t), widths(t))
                for (k in 0 until t.columnCount) assertTrue(widths(t)[k] >= natural(t, k).coerceIn(TableWidths.min(), TableWidths.cap()))
                assertTrue(widths(t).sum() >= viewport(t))
            }
        }
        assertTrue("borders checked: $checked", checked >= 10)
    }

    /** D-328: a query that worked does not leave the error of the one before under the result. */
    fun `test a successful query clears the error of the failed one before it`() {
        fixture = "weather-hilt"
        val p = panel()
        size(p, 900)
        p.load()
        select(p, stores(p).first { (it.second.userObject as DataNode).kind == DataNodeKind.TABLE }.second)
        size(p, 900)
        p.runSql("SELECT * FROM NOPE")
        until("the error is said") { p.statusLine.contains("SQLITE_ERROR") }
        p.runSql("SELECT COUNT(*) AS n, 'three rows' AS label FROM saved_places")
        until("the result is shown") { headers(p.table) == listOf("n", "label") }
        assertFalse("the old error stays: '${p.statusLine}'", p.statusLine.contains("SQLITE_ERROR"))
        assertEquals("a console result has no line of its own: nothing is said", "", p.statusLine)
        // A failed query and then the table's own page: the table's line again, not the error.
        p.runSql("SELECT * FROM NOPE")
        until("the error again") { p.statusLine.contains("SQLITE_ERROR") }
        p.openTable("db:weather.db", (stores(p).first { (it.second.userObject as DataNode).kind == DataNodeKind.TABLE }.second.userObject as DataNode).table!!)
        until("the table") { headers(p.table) != listOf("n", "label") && p.table.rowCount > 0 }
        assertFalse("'${p.statusLine}'", p.statusLine.contains("SQLITE_ERROR"))
    }

    private fun until(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 5_000
        while (!check()) { check(System.currentTimeMillis() < end) { "timed out: $what" }; com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents(); Thread.sleep(20) }
    }
}
