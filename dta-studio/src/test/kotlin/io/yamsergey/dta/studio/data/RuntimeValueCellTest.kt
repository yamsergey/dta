package io.yamsergey.dta.studio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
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
        p.load()
        select(p, "PlacesViewModel")
        p.setSize(900, 600)
        repeat(3) { layout(p) }
        val row = (0 until p.propsTable.rowCount).first { p.propsTable.getValueAt(it, 0).toString().endsWith("state") }
        assertTrue(cell(p, row).text, cell(p, row).text.startsWith("{4} error null · query \"v\" · results [8]"))
    }

    fun `test a wide state is cut to the column and widens with it`() {
        val p = panel("broker-koin")
        p.load()
        select(p, "InstrumentViewModel")
        p.setSize(600, 600)
        repeat(3) { layout(p) }
        val row = (0 until p.propsTable.rowCount).first { p.propsTable.getValueAt(it, 0).toString().endsWith("state") }
        val narrow = cell(p, row).text
        p.setSize(1600, 600)
        repeat(3) { layout(p) }
        val wide = cell(p, row).text
        assertTrue("$narrow / $wide", narrow.endsWith("…") && wide.length > narrow.length)
    }
}
