package io.yamsergey.dta.studio.data

import com.intellij.testFramework.fixtures.BasePlatformTestCase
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
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBUI
import io.yamsergey.dta.studio.ui.monoFont
import javax.swing.JButton
import javax.swing.tree.TreePath

/** Feature 028 US5: the Runtime tab against canned daemon answers; pictures go to build/body-views/. */
class RuntimePanelRenderTest : BasePlatformTestCase() {
    private val out = File("build/body-views").apply { mkdirs() }
    private var otherApp = false
    private var noGraph = false
    private var noFunctions = false
    private val calls = mutableListOf<Pair<String, JsonObject>>()

    private fun answer(op: String, params: JsonObject): JsonObject = Json.parseToJsonElement(
        when (op) {
            "runtime.navigation" -> """{"hosts":[{"id":"c1","kind":"navigation","backStack":[{"route":"catalog"},{"route":"product/{id}","arguments":{"id":"42"}}],
                "graph":{"navigator":"navigation","children":[{"route":"catalog","id":1,"navigator":"composable","start":true},{"route":"product/{id}","id":2,"navigator":"composable","arguments":["id"]}]}}]}"""
            "runtime.viewmodels" -> """{"viewModels":[{"id":"v1","className":"app.CartViewModel","owner":"activity MainActivity","properties":[
                {"path":"state","kind":"stateflow","type":"CartState","value":{"items":2,"coupon":null},"editable":true},
                {"path":"banner","kind":"livedata","type":"String","value":"Welcome","editable":true}],
                "savedState":[{"path":"step","kind":"savedstate","type":"Integer","value":1,"editable":true}]}]}"""
            "runtime.functions" -> if (noFunctions) """{"functions":[],"note":"the app registers no functions: add DtaState.function(\"name\") { … } (dta-state) for actions DTA can run"}""" else """{"functions":[{"id":"cart.clear","source":"dta-state","description":"Empty the cart","invocable":true}]}"""
            "runtime.activities" -> """{"pid":4242,"process":"app","activities":[{"id":"a1","className":"app.MainActivity","state":"resumed","task":7,"focused":true,"fragments":[{"className":"app.ui.CartFragment","tag":"cart","state":"resumed","visible":true}]}]}"""
            "runtime.vm.set", "runtime.saved.set" -> """{"store":"viewmodel v1","change":"set","access":"live"}"""
            "runtime.threads" -> """{"threads":[
                {"id":1,"name":"FinalizerDaemon","state":"waiting","daemon":true,"priority":5,"stack":["java.lang.Object.wait(Native Method)","java.lang.Daemons${'$'}FinalizerDaemon.runInternal(Daemons.java:331)"]},
                {"id":2,"name":"binder:1_1","state":"runnable","daemon":false,"priority":5},
                {"id":3,"name":"dta-sidekick-accept","state":"runnable","daemon":true,"priority":5,"stack":["android.net.LocalServerSocket.accept(LocalServerSocket.java:93)"]},
                {"id":4,"name":"main","state":"runnable","daemon":false,"priority":5,"group":"main","stack":["android.os.MessageQueue.nativePollOnce(Native Method)","android.os.Looper.loop(Looper.java:317)","android.app.ActivityThread.main(ActivityThread.java:8705)"]},
                {"id":5,"name":"sync","state":"blocked","daemon":false,"priority":5,"group":"main","stack":["java.io.FileOutputStream.write(FileOutputStream.java:1)","com.example.shop.Sync.flush(Sync.kt:42)","java.lang.Thread.run(Thread.java:1012)"]}]}"""
            "runtime.di" -> if (noGraph) """{"graphs":[],"note":"no DI graph found: looked for Hilt, Dagger, Metro and Koin"}""" else if (otherApp) """{"graphs":[{"framework":"koin","name":"Koin","bindings":[{"type":"app.BrokerApi","name":"brokerApi","kind":"singleton","id":"0.0"}]}]}""" else """{"graphs":[
                {"framework":"metro","name":"AppGraph 35db0f5","bindings":[
                  {"type":"io.ktor.client.HttpClient","name":"httpClient","runtimeType":"io.ktor.client.HttpClient","created":true,"kind":"singleton","id":"0.0"},
                  {"type":"app.data.WeatherApi","name":"weatherApi","runtimeType":"app.data.WeatherApi","created":true,"kind":"singleton","id":"0.1","dependsOn":["0.0","0.5"]},
                  {"type":"app.db.WeatherDb","name":"database","runtimeType":"app.db.WeatherDbImpl","created":true,"kind":"singleton","id":"0.2","dependsOn":["0.6"]},
                  {"type":"app.data.Settings","name":"settings","runtimeType":"app.data.Settings","created":true,"kind":"singleton","id":"0.3"},
                  {"type":"app.data.ForecastRepository","name":"forecastRepository","runtimeType":"app.data.ForecastRepository","created":true,"kind":"singleton","id":"0.4","dependsOn":["0.1","0.2","0.3"]},
                  {"type":"java.lang.String","name":"baseUrl","kind":"factory","id":"0.5"},
                  {"type":"android.app.Application","name":"appInstance","runtimeType":"app.WeatherApp","created":true,"kind":"instance","id":"0.6"},
                  {"type":"app.data.AlertsClient","name":"alertsClient","kind":"singleton","id":"0.7"}]},
                {"framework":"metro","name":"viewmodel ForecastViewModel 1d2 (constructor)","bindings":[
                  {"type":"java.lang.String","name":"placeId","runtimeType":"java.lang.String","created":true,"kind":"assisted","id":"1.0"},
                  {"type":"app.data.ForecastRepository","name":"repository","runtimeType":"app.data.ForecastRepository","created":true,"kind":"injected","id":"1.1","dependsOn":["0.4"]}]}]}"""
            "runtime.memory" -> """{"javaUsedBytes":12582912,"javaMaxBytes":268435456,"javaFreeBytes":0,"nativeAllocatedBytes":4194304,"nativeHeapBytes":0,"pssKb":81920,"gcCount":7,"gcTimeMs":35}"""
            else -> error(op)
        },
    ).jsonObject.also { calls += op to params }

    private fun panel() = RuntimePanel(project, CoroutineScope(Dispatchers.Unconfined), ui = { it.run() }, now = { "10:58:12" }) { op, params -> answer(op, params) }

    private fun layout(c: Component) { c.doLayout(); (c as? Container)?.components?.forEach(::layout) }
    private fun render(c: Component, name: String, w: Int = 1000, h: Int = 420) {
        c.setSize(w, h)
        layout(c)
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try { c.paint(g) } finally { g.dispose() }
        ImageIO.write(image, "png", File(out, "$name.png"))
    }

    private fun select(p: RuntimePanel, label: String) {
        val root = p.tree.model.root as DefaultMutableTreeNode
        val nodes = root.depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }
        // A section by its exact name; anything else (an item) by what its text contains.
        val node = nodes.firstOrNull { "${it.userObject}" == label } ?: nodes.first { "${it.userObject}".contains(label) }
        p.tree.selectionPath = TreePath(node.path)
    }

    // Side by side only where the width holds both the table and the viewer; a narrow low window stacks them, as a tall one does.
    fun `test a narrow low window stacks the table above the viewer`() {
        val p = panel()
        p.load()
        select(p, "CartViewModel")
        p.propsTable.setRowSelectionInterval(0, 0)
        val splitter = generateSequence(p.propsTable.parent) { it.parent }.filterIsInstance<com.intellij.ui.JBSplitter>().first()
        for ((w, h) in listOf(420 to 330, 420 to 230, 420 to 160)) {
            render(p, "runtime-$w-$h", w, h)
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
            layout(p)
            assertTrue("$w x $h: stacked", splitter.orientation)
            assertEquals("$w x $h: the table has the width", splitter.width, splitter.firstComponent.width)
            assertEquals("$w x $h: the viewer has the width", splitter.width, p.valueView.width)
        }
        render(p, "runtime-900-330", 900, 330)
        com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
        layout(p)
        assertFalse("a wide low window keeps them side by side", splitter.orientation)
    }

    fun `test a ViewModel's properties are edited in place as JSON, saved state too`() {
        val p = panel()
        p.load()
        select(p, "CartViewModel")
        assertEquals(3, p.propsTable.rowCount)
        render(p, "runtime-viewmodel")
        p.propsTable.model.setValueAt("{\"items\":0,\"coupon\":\"X\"}", 0, 2)
        assertEquals(listOf("v1", "state", "{\"items\":0,\"coupon\":\"X\"}"), listOf("viewModel", "path", "value").map { (calls.last { it.first == "runtime.vm.set" }.second[it] as JsonPrimitive).content })
        p.propsTable.model.setValueAt("3", 2, 2)
        assertEquals("step", (calls.last { it.first == "runtime.saved.set" }.second["key"] as JsonPrimitive).content)
        p.propsTable.model.setValueAt("not json", 1, 2)
        assertEquals(1, calls.count { it.first == "runtime.vm.set" })
    }

    /** 077 D2: the plugin's own connection gets detailed values by kind; the tab asks for no form or fields, and shows values whole. */
    fun `test the ViewModel listing is asked for without a form and its values are shown whole`() {
        val p = panel()
        p.load()
        select(p, "CartViewModel")
        val asked = calls.filter { it.first == "runtime.viewmodels" }.map { it.second }
        assertTrue(asked.toString(), asked.isNotEmpty() && asked.all { it.isEmpty() })
        assertEquals(3, p.propsTable.rowCount)
    }

    fun `test the navigation host and memory show as text with their actions`() {
        val p = panel()
        p.load()
        select(p, "product/{id}")
        render(p, "runtime-navigation")
        select(p, "MEMORY")
        render(p, "runtime-memory")
    }

    // D-295: the status line next to Refresh describes the section shown; Memory has its own line, so this one is empty there.
    fun `test the status line says nothing of another section while Memory is shown`() {
        val p = panel()
        p.load()
        select(p, "THREADS")
        assertTrue(p.statusLine, p.statusLine.contains("thread"))
        select(p, "MEMORY")
        assertTrue("'${p.statusLine}'", p.statusLine.isBlank())
    }

    fun `test an instance links to its exact ViewModel and navigation host`() {
        val p = panel()
        p.load()
        p.openLinked(io.yamsergey.dta.present.data.MemoryRows.Target.VIEWMODELS, "v1")
        assertTrue((p.tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject.toString().contains("CartViewModel"))
        assertEquals("app.CartViewModel", p.currentViewModelClass)
        p.openLinked(io.yamsergey.dta.present.data.MemoryRows.Target.NAVIGATION, "c1")
        assertTrue((p.tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject.toString().contains("product"))
        p.openLinked(io.yamsergey.dta.present.data.MemoryRows.Target.ACTIVITIES, "a1")
        assertEquals("Activities", (p.tree.lastSelectedPathComponent as DefaultMutableTreeNode).userObject.let { it.toString().lowercase().replaceFirstChar { c -> c.uppercase() } })
    }

    fun `test the selected value is shown formatted below the table and edited there`() {
        val p = panel()
        p.load()
        select(p, "CartViewModel")
        assertEquals("All properties of CartViewModel", p.valueView.header)
        render(p, "runtime-viewmodel-whole")
        assertEquals("{2} items 2 · coupon null", p.propsTable.getValueAt(0, 2))
        assertFalse(p.propsTable.model.isCellEditable(0, 2))
        assertTrue(p.propsTable.model.isCellEditable(1, 2))
        p.propsTable.setRowSelectionInterval(0, 0)
        assertEquals("state · stateflow · CartState · editable", p.valueView.header)
        render(p, "runtime-viewmodel-value")
        p.valueView.select(io.yamsergey.dta.studio.ui.JsonValueView.Mode.GRAPH)
        render(p, "runtime-viewmodel-graph")
        p.valueView.select(io.yamsergey.dta.studio.ui.JsonValueView.Mode.FORMATTED)
        p.valueView.beginEdit()
        assertTrue(p.valueView.isEditing)
        render(p, "runtime-viewmodel-edit")
        p.valueView.submit("{\n  \"items\": 5,\n  \"coupon\": \"X\"\n}")
        assertEquals("{\"items\":5,\"coupon\":\"X\"}", (calls.last { it.first == "runtime.vm.set" }.second["value"] as JsonPrimitive).content)
        assertEquals(0, p.propsTable.selectedRow)
        val before = calls.size
        p.valueView.beginEdit()
        p.valueView.submit("{ items: ")
        assertEquals(before, calls.size)
    }

    fun `test threads are grouped with a health line and the chosen thread's stack beside them`() {
        val p = panel()
        p.load()
        select(p, "THREADS")
        val v = p.threadsView
        assertEquals("Main thread idle (waiting for messages). 1 thread blocked: sync.", v.health.text)
        val shown = (0 until v.tree.rowCount).map { v.tree.getPathForRow(it).lastPathComponent.toString() }
        // App open (main first, then sync), System and DTA closed.
        assertEquals(5, shown.size)
        assertTrue("$shown", shown[0].contains("App") && shown[1].contains("main") && shown[2].contains("sync") && shown[3].contains("System") && shown[4].contains("DTA"))
        v.tree.setSelectionRow(2)
        assertEquals("sync · blocked · priority 5 · group main", v.stackHeader.text)
        assertEquals(3, v.stack.model.size)
        render(p, "runtime-threads")
    }

    fun `test the section is called Dependency injection wherever the user reads it`() {
        val p = panel()
        p.load()
        val root = p.tree.model.root as DefaultMutableTreeNode
        val labels = (0 until root.childCount).map { i ->
            val c = p.tree.cellRenderer.getTreeCellRendererComponent(p.tree, root.getChildAt(i), false, false, false, i, false)
            (c as io.yamsergey.dta.studio.ui.CountedTreeRenderer.Row).leftText
        }
        assertTrue("$labels", "Dependency injection" in labels)
        assertFalse("$labels", "DI" in labels)
        p.openLinked(io.yamsergey.dta.present.data.MemoryRows.Target.DI, null)
        assertTrue(p.navComboText, p.navComboText.startsWith("Dependency injection"))
    }

    fun `test DI is a tree with the chosen binding's links, its neighbours and the whole graph drawn`() {
        val p = panel()
        p.load()
        select(p, "DI")
        val v = p.diView
        assertTrue(v.summary, v.summary.startsWith("2 graphs, 10 bindings"))
        v.select("0.4")
        assertEquals(listOf("WeatherApi", "WeatherDb", "Settings"), (0 until v.dependsOn.size()).map { v.dependsOn[it].title })
        assertEquals(listOf("repository"), (0 until v.usedBy.size()).map { v.usedBy[it].binding.name })
        render(p, "runtime-di-details")
        v.mode(DiView.Mode.NEIGHBOURS)
        render(p, "runtime-di-neighbours")
        v.mode(DiView.Mode.WHOLE)
        render(p, "runtime-di-whole")
    }

    fun `test switching the app clears DI and reads the new app's graph (D-103)`() {
        val p = panel()
        p.load()
        select(p, "DI")
        assertTrue(p.diView.summary, p.diView.summary.startsWith("2 graphs, 10 bindings"))
        otherApp = true
        p.load()
        // The DI section was open: it is read again, for the new app, and nothing of the old graph is left.
        assertEquals("1 graph, 1 binding, 0 created", p.diView.summary)
        assertEquals(listOf("brokerApi"), (0 until p.diView.tree.rowCount).map { p.diView.tree.getPathForRow(it).lastPathComponent.toString() }.filter { it.contains("brokerApi") }.map { "brokerApi" })
        assertFalse((0 until p.diView.tree.rowCount).any { p.diView.tree.getPathForRow(it).lastPathComponent.toString().contains("Forecast") })
    }

    private fun all(c: Component): List<Component> = listOf(c) + ((c as? Container)?.components?.flatMap(::all) ?: emptyList())
    private fun size(p: RuntimePanel, w: Int, h: Int) { p.setSize(w, h); layout(p) }
    // The value viewer's own Copy links are the JSON viewer's (feature 031), not part of this tab's strip; Memory keeps its own controls (075 FR-010).
    private fun links(p: RuntimePanel) = all(p).filter { c -> ((c is JButton && c.parent !is javax.swing.JComboBox<*>) || c is ActionLink) && generateSequence<Component>(c) { it.parent }.none { it === p.valueView || it === p.memoryPanel } }

    fun `test after the read nothing is chosen, the list carries the counts and the content one empty state`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        assertEquals("", p.statusLine)
        assertEquals("Select a section to see what the app holds.", p.sectionState.text)
        assertEquals(listOf("Read again"), p.stripTexts)
        val renderer = p.tree.cellRenderer as io.yamsergey.dta.studio.ui.CountedTreeRenderer
        fun text(label: String) = renderer.getTreeCellRendererComponent(p.tree, (p.tree.model.root as DefaultMutableTreeNode).depthFirstEnumeration().toList().map { it as DefaultMutableTreeNode }.first { "${it.userObject}" == label }, false, false, false, 0, false).let { (it as io.yamsergey.dta.studio.ui.CountedTreeRenderer.Row).text }
        assertTrue(text("NAVIGATION"), text("NAVIGATION").contains("Navigation") && text("NAVIGATION").trimEnd().endsWith("1"))
        assertTrue(text("VIEWMODELS"), text("VIEWMODELS").contains("ViewModels") && text("VIEWMODELS").trimEnd().endsWith("1"))
        assertTrue(text("FUNCTIONS"), text("FUNCTIONS").trimEnd().endsWith("1"))
        assertTrue(text("ACTIVITIES"), text("ACTIVITIES").trimEnd().endsWith("1"))
        assertTrue(text("DI"), text("DI").contains("Dependency injection") && !text("DI").contains("DI "))
        assertEquals("Memory", text("MEMORY").trim())
    }

    fun `test the strip follows the section, no text link or button is left`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        select(p, "VIEWMODELS")
        assertEquals(listOf("Read again"), p.stripTexts)
        select(p, "NAVIGATION")
        assertEquals(listOf("Read again", "Navigate…", "Back"), p.stripTexts)
        select(p, "FUNCTIONS")
        assertEquals(listOf("Read again", "Invoke…"), p.stripTexts)
        select(p, "THREADS")
        assertEquals(listOf("Read again", "Copy all stacks", "Copy the selected stack"), p.stripTexts)
        assertEquals(emptyList<Component>(), links(p))
        select(p, "DI")
        assertEquals(listOf("Look again"), p.stripTexts)
        assertEquals(emptyList<Component>(), links(p))
        select(p, "CartViewModel")
        assertEquals(listOf("Read again"), p.stripTexts)
        assertEquals(emptyList<Component>(), links(p))
    }

    fun `test the statement above the content belongs to the section shown`() {
        val p = panel()
        size(p, 900, 640)
        noGraph = true
        p.load()
        select(p, "DI")
        assertEquals(RuntimePanel.NONE, p.cardShown)
        assertEquals("No dependency graph found: DTA looked for Hilt, Dagger, Metro and Koin.", p.sectionState.text)
        select(p, "FUNCTIONS")
        assertEquals("1 function, 1 can be invoked · read 10:58:12", p.statusLine)
        select(p, "VIEWMODELS")
        assertEquals("1 ViewModel in 1 owner · read 10:58:12", p.statusLine)
        select(p, "NAVIGATION")
        assertEquals("1 navigation host · read 10:58:12", p.statusLine)
    }

    fun `test a section with nothing to show says it once in DTA's words`() {
        val p = panel()
        size(p, 900, 640)
        noFunctions = true
        p.load()
        select(p, "FUNCTIONS")
        assertEquals(RuntimePanel.NONE, p.cardShown)
        assertEquals("The app registers no functions: add DtaState.function(\"name\") { … } (dta-state) for actions DTA can run.", p.sectionState.text)
        assertEquals("", p.statusLine)
    }

    fun `test below 700 px the sections are one combo and the content has the width`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        assertFalse(p.narrow)
        size(p, 420, 760)
        assertTrue(p.narrow)
        assertEquals("Choose a section", p.navComboText)
        select(p, "VIEWMODELS")
        assertEquals("ViewModels · 1", p.navComboText)
        select(p, "CartViewModel")
        size(p, 420, 760)
        assertEquals("ViewModels › CartViewModel", p.navComboText)
        assertTrue("the table takes the width", p.propsTable.parent.parent.width >= JBUI.scale(380))
        render(p, "runtime-narrow", 420, 760)
    }

    fun `test app data is mono`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        select(p, "CartViewModel")
        assertEquals(monoFont().name, p.propsTable.font.name)
    }

    fun `test no DTA is one empty state in place of the tab`() {
        val p = panel()
        p.showUnavailable("No objects to read: this app has no DTA.")
        assertEquals("No objects to read: this app has no DTA.", p.unavailableState.text)
        assertFalse(p.bodyShown)
        p.showUnavailable(null)
        assertTrue(p.bodyShown)
    }

    /** 079 US6: a paused app is the paused empty state with the mascot, not an error, and the tab comes back when it is opened. */
    fun `test a paused app is one empty state with the mascot and the network line`() {
        val p = panel()
        val paused = io.yamsergey.dta.present.context.ContextState(connection = io.yamsergey.dta.present.context.Connection.PAUSED, app = "com.example.shop")
        p.showUnavailable(io.yamsergey.dta.studio.ui.Unavailable.reason(paused, io.yamsergey.dta.studio.ui.Unavailable.OBJECTS, comes = "objects"), io.yamsergey.dta.studio.ui.Unavailable.hint(paused))
        assertEquals("The app is paused by Android in the background. Its objects come back when you open the app.", p.unavailableState.text)
        assertEquals("Network history stays readable meanwhile.", p.unavailableState.hint)
        assertTrue(p.unavailableState.mascotShown)
        assertFalse(p.bodyShown)
        p.showUnavailable("No objects to read: this app has no DTA.", null)
        assertFalse("no mascot for no DTA", p.unavailableState.mascotShown)
        p.showUnavailable(null)
        assertTrue(p.bodyShown)
    }

    fun `test activities are rows with their fragments, mono, under one statement`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        select(p, "ACTIVITIES")
        assertEquals(RuntimePanel.ACTIVITIES_CARD, p.cardShown)
        assertEquals(listOf("MainActivity", "    CartFragment"), (0 until p.activitiesTable.rowCount).map { p.activitiesTable.getValueAt(it, 0) })
        assertEquals(monoFont().name, p.activitiesTable.font.name)
        assertEquals("1 activity in process app (pid 4242) · read 10:58:12", p.statusLine)
    }

    fun `test switching the app leaves no graph and no statement of the old app (DI1)`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        select(p, "DI")
        assertTrue(p.statusLine, p.statusLine.startsWith("2 graphs"))
        // DI open, the new app has no graph: the one empty state, nothing of the old graph, no old statement.
        noGraph = true
        p.load()
        assertEquals(RuntimePanel.NONE, p.cardShown)
        assertEquals(0, p.diView.tree.rowCount)
        assertEquals("", p.statusLine)
        // DI not open: switching still clears it, so it never shows the old graph when opened later.
        noGraph = false
        p.load()
        select(p, "DI")
        select(p, "FUNCTIONS")
        otherApp = true
        p.load()
        assertEquals(0, p.diView.tree.rowCount)
        assertEquals("", p.statusLine)
        assertEquals("Select a section to see what the app holds.", p.sectionState.text)
    }

    // ---- the redesign merged with what came after it (2026-12-17) ----

    fun `test Memory opens its own view and the strip reads it again`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        select(p, "MEMORY")
        assertEquals("memory", p.cardShown)
        assertEquals(listOf("Read again"), p.stripTexts)
        assertEquals("", p.statusLine)
    }

    fun `test a link from a heap instance opens the exact ViewModel, the combo names it`() {
        val p = panel()
        size(p, 420, 640)
        p.load()
        p.openLinked(io.yamsergey.dta.present.data.MemoryRows.Target.VIEWMODELS, "v1")
        assertEquals("app.CartViewModel", p.currentViewModelClass)
        assertTrue(p.navComboText, p.navComboText.contains("CartViewModel"))
    }

    fun `test an app without DTA says so once, and what comes back is not read by the panel itself`() {
        val p = panel()
        size(p, 900, 640)
        p.load()
        p.showUnavailable("No objects to read: this app has no DTA.")
        assertFalse(p.bodyShown)
        val before = calls.size
        p.showUnavailable(null)
        assertTrue(p.bodyShown)
        assertEquals("whoever shows the tab loads it (D-122)", before, calls.size)
        p.load()
        assertTrue((p.tree.model.root as DefaultMutableTreeNode).childCount > 0)
    }
}
