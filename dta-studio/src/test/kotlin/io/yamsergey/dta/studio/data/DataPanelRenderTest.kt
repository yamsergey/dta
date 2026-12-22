package io.yamsergey.dta.studio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.yamsergey.dta.present.data.DataNode
import io.yamsergey.dta.studio.ui.monoFont
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBUI
import javax.swing.JButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.awt.Component
import java.awt.Container
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath

/** Feature 027 US6: the Data tab against canned daemon answers; pictures go to build/body-views/. */
class DataPanelRenderTest : BasePlatformTestCase() {
    private val out = File("build/body-views").apply { mkdirs() }
    private val calls = mutableListOf<Pair<String, JsonObject>>()

    private fun answer(op: String, params: JsonObject): JsonObject = Json.parseToJsonElement(
        when (op) {
            "data.list" -> """{"stores":[
                {"id":"db:notes.db","kind":"database","name":"notes.db","path":"/d/notes.db","sizeBytes":4096,"flavor":"room","access":"live","accessNote":"the app's open database","entries":3},
                {"id":"prefs:settings","kind":"prefs","name":"settings","path":"/p/settings.xml","sizeBytes":276,"flavor":"plain","access":"live","accessNote":"the app's own SharedPreferences","entries":2},
                {"id":"datastore:profile.pb","kind":"datastore","name":"profile.pb","path":"/f/profile.pb","sizeBytes":9,"flavor":"proto","access":"live","accessNote":"written through the app's DataStore"}],
                "roots":[{"name":"data","path":"/data/user/0/app"}]}"""
            "data.db.schema" -> """{"store":"db:notes.db","room":true,"access":"live","accessNote":"the app's open database","objects":[
                {"name":"notes","type":"table","rowCount":2,"columns":[{"name":"id","type":"INTEGER","primaryKey":1},{"name":"title","type":"TEXT","notNull":true},{"name":"done","type":"INTEGER"}]},
                {"name":"room_master_table","type":"table","rowCount":1,"columns":[{"name":"id","type":"INTEGER","primaryKey":1}]}]}"""
            "data.db.query" -> """{"store":"db:notes.db","columns":["_dta_rowid","id","title","done"],"offset":0,"total":2,"rows":[
                [{"type":"integer","value":"1"},{"type":"integer","value":"1"},{"type":"text","value":"Milk"},{"type":"integer","value":"0"}],
                [{"type":"integer","value":"2"},{"type":"integer","value":"2"},{"type":"text","value":"Bread"},{"type":"integer","value":"1"}]]}"""
            "data.db.exec" -> """{"exec":{"store":"db:notes.db","changed":1,"invalidated":1,"statement":"x"},"write":{"store":"db:notes.db","change":"1 row changed","access":"live"}}"""
            "data.prefs.read" -> """{"store":"prefs:settings","access":"live","accessNote":"the app's own SharedPreferences","entries":[
                {"key":"dark","type":"boolean","value":false},{"key":"theme","type":"string","value":"light"}]}"""
            "data.prefs.set" -> """{"store":"prefs:settings","change":"dark = true (boolean)","access":"live"}"""
            "data.proto.read" -> """{"store":"datastore:profile.pb","base64":"CgNBZGEQJA==","sizeBytes":9,"access":"live","accessNote":"flow","decoded":{"name":"Ada","age":36},"type":"fixture.Profile","decodeNote":"decoded as fixture.Profile"}"""
            "data.files.list" -> """{"path":"data:/","total":2,"entries":[{"name":"files","path":"data:/files","dir":true,"children":3},{"name":"note.json","path":"data:/note.json","dir":false,"sizeBytes":18,"modifiedMs":1793740387051}]}"""
            "data.files.read" -> """{"path":"data:/note.json","sizeBytes":18,"text":"{\"hello\": \"world\"}"}"""
            else -> error(op)
        },
    ).jsonObject.also { calls += op to params }

    private fun panel() = DataPanel(project, CoroutineScope(Dispatchers.Unconfined), ui = { it.run() }, now = { "10:58:12" }) { op, params -> answer(op, params) }

    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())
    private fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }
    private fun render(c: Component, name: String, w: Int = 1000, h: Int = 460) {
        c.setSize(w, h)
        layout(c)
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try { c.paint(g) } finally { g.dispose() }
        ImageIO.write(image, "png", File(out, "$name.png"))
    }

    private fun node(p: DataPanel, label: String): DefaultMutableTreeNode {
        val root = p.tree.model.root as DefaultMutableTreeNode
        return root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.first { (it.userObject as? DataNode)?.label == label }
    }

    private fun select(p: DataPanel, n: DefaultMutableTreeNode) {
        val path = TreePath(n.path)
        p.tree.expandPath(path.parentPath)
        p.tree.selectionPath = path
    }

    fun `test the tree lists stores by kind, a table opens as an editable grid`() {
        val p = panel()
        p.load()
        val db = node(p, "notes.db")
        p.tree.expandPath(TreePath(db.path))
        assertEquals(listOf("notes", "room_master_table"), (0 until db.childCount).map { ((db.getChildAt(it) as DefaultMutableTreeNode).userObject as DataNode).label })
        select(p, node(p, "notes"))
        assertEquals(2, p.table.rowCount)
        assertEquals(listOf("id", "title", "done"), (0 until p.table.columnCount).map { p.table.getColumnName(it) })
        render(p, "data-table")
        p.table.model.setValueAt("Oat milk", 0, 1)
        assertEquals("UPDATE \"notes\" SET \"title\" = 'Oat milk' WHERE rowid = 1", (calls.last { it.first == "data.db.exec" }.second["sql"] as JsonPrimitive).content)
        assertTrue(all(p).filterIsInstance<javax.swing.JLabel>().any { it.text?.contains("Room told") == true })
    }

    fun `test preferences edit with their type, a proto message shows as a tree, a file in the viewer`() {
        val p = panel()
        p.load()
        select(p, node(p, "settings"))
        assertEquals(2, p.prefsTable.rowCount)
        render(p, "data-prefs")
        p.prefsTable.model.setValueAt("true", 0, 2)
        val set = calls.last { it.first == "data.prefs.set" }.second
        assertEquals(listOf("dark", "true", "boolean"), listOf("key", "value", "type").map { (set[it] as JsonPrimitive).content })
        p.prefsTable.model.setValueAt("yes", 0, 2)
        assertEquals(1, calls.count { it.first == "data.prefs.set" })

        select(p, node(p, "profile.pb"))
        render(p, "data-proto")
        assertTrue(all(p).any { it is io.yamsergey.dta.studio.network.BodyTree })

        select(p, node(p, "data:/"))
        assertEquals(2, p.folderTable.rowCount)
        p.openFile("data:/note.json")
        render(p, "data-file")
    }

    private fun size(p: DataPanel, w: Int, h: Int) { p.setSize(w, h); layout(p) }

    fun `test the strip carries the actions, no text link or button is left in the body`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        assertEquals(listOf("Read again"), p.stripTexts)
        select(p, node(p, "notes"))
        assertEquals(
            listOf("Read again", "Run the query (Ctrl+Enter)", "Previous page", "Next page", "Add a row", "Delete the selected row…", "Save as CSV…"),
            p.stripTexts,
        )
        assertEquals(emptyList<Component>(), all(p).filter { (it is JButton && it.parent !is javax.swing.JComboBox<*>) || it is ActionLink })
        select(p, node(p, "settings"))
        assertEquals(listOf("Read again", "Add a key…", "Delete the selected key…"), p.stripTexts)
        assertEquals(emptyList<Component>(), all(p).filter { (it is JButton && it.parent !is javax.swing.JComboBox<*>) || it is ActionLink })
        select(p, node(p, "profile.pb"))
        assertEquals(listOf("Read again", "Replace with JSON…"), p.stripTexts)
        assertEquals(emptyList<Component>(), all(p).filter { (it is JButton && it.parent !is javax.swing.JComboBox<*>) || it is ActionLink })
    }

    /** The title of the shown store and table is bold (the mockup), also after a theme or look-and-feel update, which replaces a UI-resource font. */
    fun `test the title line is bold and stays bold when the UI updates`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        select(p, node(p, "notes"))
        assertEquals("notes.db › notes", p.titleLine)
        assertTrue(p.titleFont.isBold)
        javax.swing.SwingUtilities.updateComponentTreeUI(p)
        assertTrue("bold after the UI updated: ${p.titleFont}", p.titleFont.isBold)
        assertFalse(p.titleFont is javax.swing.plaf.UIResource)
    }

    fun `test tree rows have a count, the facts line has the numbers and the read time`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        val renderer = p.tree.cellRenderer as io.yamsergey.dta.studio.ui.CountedTreeRenderer
        fun text(label: String) = renderer.getTreeCellRendererComponent(p.tree, node(p, label), false, false, false, 0, false).let { (it as io.yamsergey.dta.studio.ui.CountedTreeRenderer.Row).text }
        assertTrue(text("Databases"), text("Databases").endsWith("1"))
        assertTrue(text("notes.db"), text("notes.db").contains("4.0 KB"))
        assertTrue(text("settings"), text("settings").contains("2 keys"))
        assertTrue(text("Files"), text("Files").trimEnd().endsWith("Files"))
        assertEquals("", p.titleLine)
        assertEquals("3 stores · read 10:58:12", p.factsLine)
        assertEquals("Select a store to see its contents.", p.emptyState.text)
        select(p, node(p, "notes"))
        assertEquals("notes.db › notes", p.titleLine)
        assertEquals("3 columns · 2 rows · read 10:58:12", p.factsLine)
    }

    fun `test app data is mono and rows are 25 px as the Network table's`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        select(p, node(p, "notes"))
        assertEquals(monoFont().name, p.table.font.name)
        assertEquals(JBUI.scale(25), p.table.rowHeight)
        assertEquals(monoFont().name, p.prefsTable.font.name)
        // The cells themselves are drawn in it (the renderer, not only the table's font: seen in the robot IDE).
        val cell = p.table.prepareRenderer(p.table.getCellRenderer(0, 1), 0, 1)
        assertEquals(monoFont().name, cell.font.name)
    }

    fun `test below 700 px the tree is one combo with the chosen table and the grid has the width`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        select(p, node(p, "notes"))
        assertFalse(p.narrow)
        assertTrue(p.tree.isShowing || p.tree.parent != null)
        size(p, 420, 760)
        assertTrue(p.narrow)
        assertEquals("notes.db › notes", p.navComboText)
        assertNull(p.tree.parent?.parent?.parent?.takeIf { it === p.tree.rootPane })
        assertTrue("the grid takes the width", p.table.parent.parent.width >= JBUI.scale(380))
        render(p, "data-narrow", 420, 760)
        size(p, 900, 640)
        assertFalse(p.narrow)
    }

    fun `test one statement line belongs to what is shown, no DTA is one empty state`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        select(p, node(p, "notes"))
        p.table.model.setValueAt("Oat milk", 0, 1)
        assertTrue(p.statusLine, p.statusLine.contains("Room told"))
        select(p, node(p, "settings"))
        assertTrue(p.statusLine, p.statusLine.startsWith("Double-click a value to edit it."))
        p.showUnavailable("No stores to read: this app has no DTA.")
        assertEquals("No stores to read: this app has no DTA.", p.unavailableState.text)
        assertFalse(p.bodyShown)
        p.showUnavailable(null)
        assertTrue(p.bodyShown)
    }

    fun `test a paused app is one empty state with the mascot and the network line`() {
        val p = panel()
        val paused = io.yamsergey.dta.present.context.ContextState(connection = io.yamsergey.dta.present.context.Connection.PAUSED, app = "com.example.shop")
        p.showUnavailable(io.yamsergey.dta.studio.ui.Unavailable.reason(paused, "stores to read", comes = "data"), io.yamsergey.dta.studio.ui.Unavailable.hint(paused))
        assertEquals("The app is paused by Android in the background. Its data come back when you open the app.", p.unavailableState.text)
        assertEquals("Network history stays readable meanwhile.", p.unavailableState.hint)
        assertTrue(p.unavailableState.mascotShown)
        assertFalse(p.bodyShown)
        p.showUnavailable(null)
        assertTrue(p.bodyShown)
    }

    fun `test a table is saved as csv from the rows the grid shows`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        select(p, node(p, "notes"))
        assertEquals("id,title,done\r\n1,Milk,0\r\n2,Bread,1\r\n", p.gridCsv())
    }

    fun `test a name wider than the tree ends in an ellipsis beside its whole count, the tooltip has it whole`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        val root = p.tree.model.root as DefaultMutableTreeNode
        val node = root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.first { (it.userObject as? DataNode)?.label == "profile.pb" }
        for (i in 0 until 40) p.tree.expandRow(i)
        val scroll = javax.swing.JScrollPane(p.tree)
        scroll.viewport.setSize(130, 600)
        p.tree.setSize(800, 600)
        val row = p.tree.cellRenderer.getTreeCellRendererComponent(p.tree, node, false, false, true, 0, false) as io.yamsergey.dta.studio.ui.CountedTreeRenderer.Row
        assertTrue(row.text, row.leftText.endsWith("…") && row.text.endsWith("9 B"))
        assertTrue("${row.preferredSize.width}", row.preferredSize.width <= 130)
        val at = p.tree.getPathBounds(javax.swing.tree.TreePath(node.path))!!
        assertEquals("profile.pb", p.tree.getToolTipText(java.awt.event.MouseEvent(p.tree, 0, 0, 0, at.x + 4, at.y + 4, 0, false)))
    }

    // D-243 V3: the longest of the app's message types set the content's minimum width, and the splitter left the store list a few pixels.
    fun `test long message types leave the store list its width and the type box whole on one line`() {
        val long = "io.example.schemas.deep.package.of.the.app." + "VeryLongMessageTypeName".repeat(6)
        val p = DataPanel(project, CoroutineScope(Dispatchers.Unconfined), ui = { it.run() }, now = { "10:58:12" }) { op, params ->
            if (op == "network.schema.list") Json.parseToJsonElement("""{"items":[{"types":["$long"]}]}""").jsonObject else answer(op, params)
        }
        for (width in listOf(900, 720, 420)) {
            size(p, width, 640)
            p.load()
            select(p, node(p, "profile.pb"))
            size(p, width, 640); size(p, width, 640)
            if (width >= 700) assertTrue("the store list at $width px: ${p.tree.parent.width} px", p.tree.parent.width >= 150)
            val box = all(p).filterIsInstance<javax.swing.JComboBox<*>>().first { c -> (0 until c.itemCount).any { c.getItemAt(it) == long } }
            val row = box.parent
            assertTrue("the type box at $width px: ${box.bounds} in ${row.size}", box.height > 0 && box.y + box.height <= row.height && box.x + box.width <= row.width && box.width >= 100)
        }
        render(p, "data-proto-long-types", 900, 460)
    }

    fun `test what the status line says of a proto store are whole sentences`() {
        val p = panel()
        p.load()
        select(p, node(p, "profile.pb"))
        assertTrue(all(p).filterIsInstance<javax.swing.JLabel>().mapNotNull { it.text }.toString(), all(p).filterIsInstance<javax.swing.JLabel>().any { it.text?.contains("Decoded as fixture.Profile. Flow.") == true })
    }
}
