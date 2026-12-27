package io.yamsergey.dta.studio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.JBUI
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
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JLabel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

/**
 * Feature 079 (D2): a ViewModel's state in the Runtime table reads as a summary of its fields with their collection sizes, as wide as
 * the column; the tooltip is the pretty value, cut after 40 lines with the count. Values come from every fixture's ViewModels
 * (their strings masked by the agent client: replaced by short ones here, the structure is real). Pictures go to build/body-views/.
 */
class RuntimeValueCellTest : BasePlatformTestCase() {
    private val out = File("build/body-views").apply { mkdirs() }
    private val fixtures = listOf("weather-hilt", "weather-metro", "broker-koin", "channel-fixture", "plain-app")

    private fun unmask(v: JsonElement): JsonElement = when (v) {
        is JsonObject -> JsonObject(v.mapValues { unmask(it.value) })
        is JsonArray -> JsonArray(v.map { unmask(it) })
        is JsonPrimitive -> if (v.isString && v.content.startsWith("[redacted")) JsonPrimitive("v") else v
    }

    /** The fixture's `runtime viewmodels` answer with values unmasked. */
    private fun viewModelList(fx: String): JsonObject {
        val result = Json.parseToJsonElement(File(javaClass.getResource("/canned/079/$fx/viewmodels/list.json")!!.toURI()).readText()).jsonObject["result"]!!.jsonObject
        return JsonObject(result.mapValues { (k, v) -> if (k == "viewModels") unmask(v) else v })
    }

    private fun answer(fx: String, op: String): JsonObject = if (op == "runtime.viewmodels") viewModelList(fx) else Json.parseToJsonElement(
        when (op) {
            "runtime.navigation" -> """{"hosts":[]}"""
            "runtime.functions" -> """{"functions":[]}"""
            "runtime.activities" -> """{"pid":1,"process":"app","activities":[]}"""
            else -> error(op)
        },
    ).jsonObject

    private fun panel(fx: String) = RuntimePanel(project, CoroutineScope(Dispatchers.Unconfined), ui = { it.run() }, now = { "10:58:12" }) { op, _ -> answer(fx, op) }

    private fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }

    private fun select(p: RuntimePanel, label: String) {
        val nodes = (p.tree.model.root as DefaultMutableTreeNode).depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }
        p.tree.selectionPath = TreePath(nodes.first { "${it.userObject}".startsWith(label) }.path)
    }

    private fun cell(p: RuntimePanel, row: Int): JLabel {
        val t = p.propsTable
        return t.prepareRenderer(t.getCellRenderer(row, 2), row, 2) as JLabel
    }

    private fun structuredViewModels(fx: String) = viewModelList(fx)["viewModels"]!!.jsonArray.map { it.jsonObject }.filter { vm ->
        vm["properties"]?.jsonArray.orEmpty().any { p -> p.jsonObject["kind"]!!.let { (it as JsonPrimitive).content } != "reference" && p.jsonObject["value"].let { it is JsonObject || it is JsonArray } }
    }

    fun `test the state cell of each fixture's ViewModel shows its fields and collection sizes at 900 px, cut with an ellipsis`() {
        var checked = 0
        for (fx in fixtures) for (vm in structuredViewModels(fx).distinctBy { (it["className"] as JsonPrimitive).content }) {
            val simple = (vm["className"] as JsonPrimitive).content.substringAfterLast('.')
            val p = panel(fx)
            p.load()
            select(p, simple)
            p.setSize(900, 600)
            repeat(3) { layout(p) }
            val image = BufferedImage(900, 600, BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            try { p.paint(g) } finally { g.dispose() }
            ImageIO.write(image, "png", File(out, "runtime-cell-$fx-$simple.png"))
            val props = vm["properties"]!!.jsonArray.map { it.jsonObject }
            for ((i, prop) in props.withIndex()) {
                val kind = (prop["kind"] as JsonPrimitive).content
                val value = prop["value"] ?: continue
                if (kind == "reference") continue
                val label = cell(p, i)
                val where = "$fx/$simple.${(prop["path"] as JsonPrimitive).content}"
                val room = p.propsTable.columnModel.getColumn(2).width - 12
                val fm = label.getFontMetrics(label.font)
                assertTrue("$where: '${label.text}' is wider than its column ($room)", fm.stringWidth(label.text) <= p.propsTable.columnModel.getColumn(2).width)
                val full = io.yamsergey.dta.present.data.ValueSummary.of(value)
                if (label.text != full) {
                    assertTrue("$where: '${label.text}' is cut without …", label.text.endsWith("…"))
                    assertTrue("$where: '${label.text}' is not the start of '$full'", full.startsWith(label.text.dropLast(1).trimEnd()))
                }
                if (value is JsonObject) {
                    assertTrue("$where: ${label.text}", label.text.startsWith("{${value.size}}"))
                    // A collection that the cell reaches reads as its count.
                    value.forEach { (k, v) -> if (v is JsonArray && "$k [" in label.text) assertTrue("$where: $k [${v.size}] in ${label.text}", "$k [${v.size}]" in label.text) }
                    if (value.any { it.value is JsonArray }) checked++
                }
                // The tooltip: the pretty value, its first 40 lines, then how many more are below.
                val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }.encodeToString(JsonElement.serializer(), value).lines()
                val tip = label.toolTipText.removePrefix("<html><pre>").removeSuffix("</pre></html>").replace("&lt;", "<").replace("&amp;", "&").lines()
                if (pretty.size <= 40) assertEquals(where, pretty, tip)
                else {
                    assertEquals(where, pretty.take(40), tip.take(40))
                    assertEquals(where, "… ${pretty.size - 40} more lines — shown below", tip.last())
                }
            }
        }
        assertTrue("states with collections checked: $checked", checked >= 4)
    }

    fun `test the weather search state reads with its results count`() {
        val p = panel("weather-hilt")
        javax.swing.SwingUtilities.updateComponentTreeUI(p)
        p.load()
        select(p, "PlacesViewModel")
        p.setSize(900, 600)
        repeat(3) { layout(p) }
        val row = (0 until p.propsTable.rowCount).first { p.propsTable.getValueAt(it, 0).toString().endsWith("state") }
        assertEquals("columns ${(0 until 3).map { p.propsTable.columnModel.getColumn(it).width }} of ${(p.propsTable.parent as javax.swing.JViewport).width}", "{4} error null · query \"v\" · results [8] · searching \"v\"", cell(p, row).text)
    }

    fun `test a wide state is cut to the column and widens with it`() {
        val p = panel("broker-koin")
        p.load()
        select(p, "InstrumentViewModel")
        // Tall: the table has the panel's width at both.
        p.setSize(600, 900)
        repeat(3) { layout(p) }
        val row = (0 until p.propsTable.rowCount).first { p.propsTable.getValueAt(it, 0).toString().endsWith("state") }
        val narrow = cell(p, row).text
        p.setSize(1600, 900)
        repeat(3) { layout(p) }
        val wide = cell(p, row).text
        assertTrue("$narrow / $wide", narrow.endsWith("…") && wide.length > narrow.length)
    }

    /** The mock's widths, measured as the IDE draws: the real renderers' fonts and insets, after a look-and-feel update that resets fonts. */
    fun `test at 900 px Property and Kind show their words whole and the value column takes the rest in every fixture`() {
        var checked = 0
        for (fx in fixtures) for (vm in structuredViewModels(fx).distinctBy { (it["className"] as JsonPrimitive).content }) {
            val p = panel(fx)
            javax.swing.SwingUtilities.updateComponentTreeUI(p)
            p.load()
            select(p, (vm["className"] as JsonPrimitive).content.substringAfterLast('.'))
            p.setSize(900, 600)
            repeat(3) { layout(p) }
            val t = p.propsTable
            val widths = (0 until t.columnCount).map { t.columnModel.getColumn(it).width }
            for (c in 0..1) {
                val header = TableWidths.headerWidth(t, c)
                assertTrue("$fx header $c '${t.getColumnName(c)}' needs $header, has ${widths[c]}", widths[c] >= header)
                for (r in 0 until t.rowCount) {
                    val need = t.prepareRenderer(t.getCellRenderer(r, c), r, c).preferredSize.width
                    assertTrue("$fx cell $r,$c '${t.getValueAt(r, c)}' needs $need, has ${widths[c]}", widths[c] >= need)
                }
            }
            assertEquals("$fx: ${widths}", widths.max(), widths[2])
            val viewport = (t.parent as javax.swing.JViewport).width
            assertTrue("$fx: $widths fill $viewport", widths.sum() >= viewport)
            // The cell shows the whole summary when the column has the room for it, as the renderer measures it.
            for (r in 0 until t.rowCount) {
                val label = cell(p, r)
                val full = (t.model as javax.swing.table.AbstractTableModel).getValueAt(r, 2).toString()
                val room = widths[2] - label.insets.left - label.insets.right - JBUI.scale(2)
                if (label.getFontMetrics(label.font).stringWidth(full) <= room) assertEquals("$fx row $r", full, label.text)
            }
            checked++
        }
        assertTrue("view models checked: $checked", checked >= 5)
    }

    /** The bottom tool window: the table beside the viewer is narrow. A cell wider than what shows is cut by the window, with no "…". */
    fun `test at 900 by 320 the value column ends where the table's window ends`() {
        var narrow = 0
        for (fx in fixtures) for (vm in structuredViewModels(fx).distinctBy { (it["className"] as JsonPrimitive).content }) {
            val p = panel(fx)
            p.load()
            select(p, (vm["className"] as JsonPrimitive).content.substringAfterLast('.'))
            p.setSize(900, 320)
            repeat(3) { layout(p) }
            val t = p.propsTable
            val viewport = (t.parent as javax.swing.JViewport).width
            val others = t.columnModel.getColumn(0).width + t.columnModel.getColumn(1).width
            if (viewport - others < TableWidths.min()) continue
            if (viewport < 500) narrow++
            val widths = (0 until 3).map { t.columnModel.getColumn(it).width }
            assertEquals("$fx: $widths in $viewport", viewport, widths.sum())
        }
        assertTrue("narrow tables checked: $narrow", narrow >= 3)
    }

    /** The side-by-side split at a low tool window: about 240 px of table. */
    fun `test in a 240 px table Kind and some of Value stay visible and Property gives way`() {
        val names = listOf("savedStateOfRetainedChildNonConfigurations", "mStateSaved")
        val p = RuntimePanel(project, CoroutineScope(Dispatchers.Unconfined), ui = { it.run() }, now = { "10:58:12" }) { op, _ ->
            if (op != "runtime.viewmodels") answer("plain-app", op) else Json.parseToJsonElement(
                """{"viewModels":[{"id":"1","className":"androidx.fragment.app.FragmentManagerViewModel","properties":[${names.joinToString(",") { n ->
                    """{"path":"$n","name":"$n","kind":"field","type":"HashMap","value":{"some":[1,2,3]},"editable":false}"""
                }}]}]}""",
            ).jsonObject
        }
        javax.swing.SwingUtilities.updateComponentTreeUI(p)
        p.load()
        select(p, "FragmentManagerViewModel")
        p.setSize(900, 320)
        repeat(3) { layout(p) }
        val t = p.propsTable
        val viewport = t.parent as javax.swing.JViewport
        val scroll = viewport.parent as javax.swing.JScrollPane
        scroll.setSize(240 + scroll.width - viewport.width, scroll.height)
        repeat(3) { layout(scroll) }
        assertEquals(240, viewport.width)
        val widths = (0 until 3).map { t.columnModel.getColumn(it).width }
        val kind = maxOf(TableWidths.headerWidth(t, 1), t.prepareRenderer(t.getCellRenderer(0, 1), 0, 1).preferredSize.width)
        val property = t.prepareRenderer(t.getCellRenderer(0, 0), 0, 0).preferredSize.width
        assertTrue("the name is long enough to be cut: $property", property > 240 - kind)
        assertTrue("$widths, Kind needs $kind", widths[1] >= kind)
        assertEquals("$widths", 240, widths.sum())
        assertTrue("$widths: some of Value", widths[2] >= TableWidths.min())
    }

    /** D-405: a cut name is read on hover, as a cut value is. */
    fun `test a Property cell's tooltip is its whole name`() {
        val p = panel("weather-hilt")
        javax.swing.SwingUtilities.updateComponentTreeUI(p)
        p.load()
        select(p, "PlacesViewModel")
        val t = p.propsTable
        assertTrue(t.rowCount > 0)
        for (r in 0 until t.rowCount) {
            val cell = t.prepareRenderer(t.getCellRenderer(r, 0), r, 0) as javax.swing.JComponent
            assertEquals(t.getValueAt(r, 0).toString(), cell.toolTipText)
        }
    }

    /**
     * D-406: the tool window made narrower. Laid out as Swing does it: a table already wider than its window keeps its own
     * size, so its layout is not run again and only the window's width says anything changed.
     */
    fun `test a table follows its window when it gets narrower`() {
        val names = listOf("mStateAutomaticallySaved", "mChildNonConfigs")
        val p = RuntimePanel(project, CoroutineScope(Dispatchers.Unconfined), ui = { it.run() }, now = { "10:58:12" }) { op, _ ->
            if (op != "runtime.viewmodels") answer("plain-app", op) else Json.parseToJsonElement(
                """{"viewModels":[{"id":"1","className":"androidx.fragment.app.FragmentManagerViewModel","properties":[${names.joinToString(",") { n ->
                    """{"path":"$n","name":"$n","kind":"field","type":"HashMap","value":{},"editable":false}"""
                }}]}]}""",
            ).jsonObject
        }
        javax.swing.SwingUtilities.updateComponentTreeUI(p)
        p.load()
        select(p, "FragmentManagerViewModel")
        p.setSize(900, 700)
        repeat(3) { layout(p) }
        val t = p.propsTable
        val viewport = t.parent as javax.swing.JViewport
        val wide = viewport.width
        fun around(c: Component) { if (c === viewport) return; c.doLayout(); (c as? Container)?.components?.forEach(::around) }
        for (width in listOf(330, 290)) {
            p.setSize(width, 700)
            repeat(3) { around(p) }
            assertTrue("${viewport.width} < $wide", viewport.width < wide)
            val widths = (0 until 3).map { t.columnModel.getColumn(it).width }
            assertEquals("$width: $widths", viewport.width, widths.sum())
            assertTrue("$width: $widths", widths[2] >= TableWidths.min())
        }
    }

    /** Graph asks for height and the table gets less of it: the chosen row is still on the screen. */
    fun `test the chosen row stays in view when the table gets less height`() {
        val (fx, vm) = fixtures.flatMap { fx -> structuredViewModels(fx).map { fx to it } }.maxBy { it.second["properties"]!!.jsonArray.size }
        val p = panel(fx)
        p.load()
        select(p, (vm["className"] as JsonPrimitive).content.substringAfterLast('.'))
        p.setSize(900, 900)
        repeat(3) { layout(p) }
        val t = p.propsTable
        val last = t.rowCount - 1
        assertTrue("rows: ${t.rowCount}", last >= 2)
        t.setRowSelectionInterval(last, last)
        val viewport = t.parent as javax.swing.JViewport
        // As the split does: the table's window loses its height, down to two rows.
        val scroll = viewport.parent as javax.swing.JScrollPane
        scroll.setSize(scroll.width, scroll.height - viewport.height + t.rowHeight * 2)
        layout(scroll)
        assertTrue("row $last at ${t.getCellRect(last, 0, true)} of ${viewport.viewRect}", viewport.viewRect.contains(t.getCellRect(last, 0, true).let { java.awt.Rectangle(0, it.y, 1, it.height) }))
    }
}
